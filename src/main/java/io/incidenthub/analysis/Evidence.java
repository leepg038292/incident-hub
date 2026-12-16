package io.incidenthub.analysis;

import io.incidenthub.incident.Masker;

import java.io.IOException;
import java.io.Serializable;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 장애 하나를 조사할 때 읽을 수 있는 것. 모두 조회이고, 모델에 보내기 전에 가린다. */
public final class Evidence {

    public record Query(String tool, String arg, int line) implements Serializable {
    }

    /** 근거로 인용한 곳. source는 code, diff, log, 또는 연결 도구의 출처 이름이다. */
    public record Citation(String source, String path, int line, String quote) implements Serializable {
    }

    private static final Pattern FRAME =
            Pattern.compile("at ([\\w.]+)(?:\\$[\\w$]+)?\\.([\\w$<>]+)\\((\\w+\\.(?:java|kt)):(\\d+)\\)");

    private final CodeRepo code;
    private final Path logFile;
    /** 알림 메시지와 스택트레이스. 로그 인용은 여기에서도 확인한다. */
    private final String incidentLog;
    private final String traceId;
    /** true면 로그를 흐름으로 정리한다. false면 트레이스 ID가 든 마지막 40줄만 준다(비교용). */
    private final boolean logFlow;
    /** 코드가 로그에서 정리한 흐름. 여기서 옮긴 인용도 실재하는 근거다. */
    private String flow = "";

    private static final Pattern TRACE_ID = Pattern.compile("\\b[0-9a-f]{32}\\b");

    /** true면 호출 관계와 테이블 연결을 근거에 넣고 조회할 수 있게 한다. */
    private final boolean codeGraph;
    /** 연결 지도에서 나온 글. 여기서 옮긴 인용도 실재하는 근거다. */
    private final StringBuffer connections = new StringBuffer();

    private Evidence(CodeRepo code, Path logFile, String incidentLog, String traceId, boolean logFlow, boolean codeGraph) {
        this.logFlow = logFlow;
        this.codeGraph = codeGraph;
        this.code = code;
        this.logFile = logFile;
        this.incidentLog = incidentLog;
        this.traceId = traceId;
    }

    public static Evidence of(String repo, String ref, String release, String logFile, String incidentLog,
                              String traceId, boolean logFlow,
                              boolean codeGraph) {
        if (traceId == null && incidentLog != null) {
            // 알림에 로그 줄이 그대로 오면 거기서 트레이스 ID를 찾는다.
            Matcher m = TRACE_ID.matcher(incidentLog);
            traceId = m.find() ? m.group() : null;
        }
        return new Evidence(
                repo == null || repo.isBlank() ? null : CodeRepo.open(repo, ref, release),
                logFile == null || logFile.isBlank() ? null : Path.of(logFile),
                incidentLog == null ? "" : incidentLog,
                traceId == null || traceId.length() < 8 ? null : traceId,
                logFlow, codeGraph);
    }

    boolean codeGraph() {
        return codeGraph;
    }

    boolean hasTraceId() {
        return traceId != null;
    }

    /** 연결 도구가 만든 글(출처 이름 → 글). 넣은 순서대로 보여주고, 여기서 옮긴 인용도 실재하는 근거다. */
    private final Map<String, String> sections = new LinkedHashMap<>();

    /** 연결 도구를 지금 다시 읽는 함수(출처 이름 → 새 글). 읽기만 하는 조회라 장애 상태는 건드리지 않는다. */
    private java.util.function.Function<String, String> recheck;
    /** 다시 읽은 글. 여기서 옮긴 인용은 "지금도 보이는 것"이라 확정의 조건이 된다. */
    private final Map<String, String> rechecked = new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.concurrent.atomic.AtomicInteger rechecks = new java.util.concurrent.atomic.AtomicInteger();
    private static final int MAX_RECHECKS = 4;

    Evidence recheckWith(java.util.function.Function<String, String> recheck) {
        this.recheck = recheck;
        return this;
    }

    /** 이 인용이 다시 읽은 글에서 확인되는가. */
    boolean confirmedNow(Citation citation) {
        String quote = squeeze(citation.quote().strip().replaceFirst("^(\\d+[:>]|[+-])\\s", ""));
        return quote.length() >= 8 && squeeze(rechecked.getOrDefault(citation.source(), "")).contains(quote);
    }

    /** 코드나 변경 내역이 아니라 실제로 관찰한 글인가. 트레이스 ID 없는 로그는 다른 요청의 것일 수 있어 뺀다. */
    boolean observed(Citation citation) {
        return switch (citation.source()) {
            case "code", "diff" -> false;
            case "log" -> traceId != null;
            default -> true;
        };
    }

    boolean hasRepository() {
        return code != null;
    }

    /** 이 출처의 근거가 실제로 있는가. 연결 도구 구역은 "확인 불가"뿐이면 없는 것으로 본다. */
    boolean has(String source) {
        return switch (source) {
            case "code", "diff" -> code != null;
            case "log" -> !incidentLog.isBlank() || (logFile != null && Files.isReadable(logFile));
            default -> usable(sections.getOrDefault(source, ""));
        };
    }

    /** 머리글과 "확인 불가" 줄을 뺀 내용이 남는가. */
    static boolean usable(String text) {
        return text.lines().map(String::strip).anyMatch(line -> !line.isEmpty()
                && !(line.startsWith("[") && line.endsWith("]")) && !line.contains("확인 불가"));
    }

    private String recheckSource(String source) {
        String name = source.strip();
        if (recheck == null) {
            return "(다시 읽을 수 없음)";
        }
        if (!sections.containsKey(name)) {
            return "(다시 읽을 수 있는 출처: " + String.join(", ", sections.keySet()) + ")";
        }
        if (rechecks.incrementAndGet() > MAX_RECHECKS) {
            return "(다시 읽는 횟수 한도 " + MAX_RECHECKS + "번)";
        }
        String fresh = recheck.apply(name);
        if (fresh == null || fresh.isBlank()) {
            return "(지금은 읽지 못함)";
        }
        rechecked.put(name, fresh);
        return "(지금 " + java.time.LocalTime.now().withNano(0) + "에 다시 읽음)\n" + fresh;
    }

    Evidence with(Map<String, String> found) {
        found.forEach((source, text) -> sections.merge(source, text, String::concat));
        return this;
    }

    List<String> sources() {
        List<String> all = new ArrayList<>(List.of("code", "diff", "log"));
        all.addAll(sections.keySet());
        return all;
    }

    private String section(String source) {
        return sections.getOrDefault(source, "");
    }

    /** 연결 도구의 글 전체 길이. 도구가 늘어도 코드와 로그 흐름이 잘리지 않게 한다. */
    private static final int SECTIONS_LIMIT = 10000;

    /** 짧은 글은 그대로 두고, 남는 분량을 긴 글들이 똑같이 나눠 갖는다. */
    static String fit(Map<String, String> sections, int limit) {
        List<Map.Entry<String, String>> shortest = new ArrayList<>(sections.entrySet());
        shortest.sort(java.util.Comparator.comparingInt(e -> e.getValue().length()));
        Map<String, Integer> share = new java.util.HashMap<>();
        int left = limit;
        for (int i = 0; i < shortest.size(); i++) {
            int size = Math.min(shortest.get(i).getValue().length(), left / (shortest.size() - i));
            share.put(shortest.get(i).getKey(), size);
            left -= size;
        }
        StringBuilder out = new StringBuilder();
        sections.forEach((source, text) -> {
            out.append("(출처: ").append(source).append(")\n");
            int size = share.get(source);
            out.append(text.length() > size ? text.substring(0, size) + "\n…(길어서 줄임)\n" : text);
        });
        return out.toString();
    }

    /** 모델이 고르기 전에 코드가 모아 주는 것: 스택트레이스에 나온 코드, 그 파일의 최근 변경, 관련 로그 */
    public String initial() {
        StringBuilder out = new StringBuilder();
        out.append(fit(sections, SECTIONS_LIMIT));
        // 스택트레이스가 없는 장애는 덤프의 줄이 코드를 찾는 실마리다.
        String stacks = incidentLog + "\n" + section("thread");
        if (logFlow && logFile != null && Files.isReadable(logFile)) {
            // 코드보다 앞에 둔다. 길이 제한에 걸려도 흐름은 남아야 한다.
            flow = Masker.mask(LogFlow.of(logFile, traceId, incidentLog), 6000);
            out.append(flow);
        }
        if (code != null && codeGraph) {
            List<String> frames = new ArrayList<>();
            Matcher frame = FRAME.matcher(stacks);
            while (frame.find()) {
                String owner = frame.group(1).substring(frame.group(1).lastIndexOf('.') + 1);
                frames.add(owner + "." + frame.group(2));
            }
            String around = cut(code.graph().around(frames), 4000);
            connections.append(around);
            out.append(around);
        }
        if (code != null) {
            Set<String> seen = new LinkedHashSet<>();
            Matcher frame = FRAME.matcher(stacks);
            while (frame.find() && seen.size() < 3) {
                String pkg = frame.group(1).contains(".")
                        ? frame.group(1).substring(0, frame.group(1).lastIndexOf('.')).replace('.', '/') + "/" : "";
                String file = code.resolve(pkg + frame.group(3));
                if (file != null && seen.add(file)) {
                    if (seen.size() == 1) {
                        out.append("[저장소 커밋 ").append(code.ref()).append("]\n");
                    }
                    out.append("[코드] ").append(code.read(file, Integer.parseInt(frame.group(4)), 15));
                }
            }
            for (String file : seen.stream().limit(2).toList()) {
                out.append("[최근 변경] ").append(file).append('\n').append(code.history(file)).append('\n');
            }
        }
        if (traceId != null && !logFlow) {
            out.append("[요청 ").append(traceId).append("의 로그]\n").append(logs(traceId)).append('\n');
        }
        return Masker.mask(out.toString(), 20000);
    }

    private static final Pattern LINE_SUFFIX = Pattern.compile("^(\\S+?)[: ](\\d+)(?:-\\d+)?$");

    String run(Query query) {
        // 경로 뒤에 줄 번호를 붙여 보내는 경우가 있다.
        Matcher suffix = LINE_SUFFIX.matcher(query.arg().strip());
        if ((query.tool().equals("read") || query.tool().equals("history")) && suffix.matches()) {
            query = new Query(query.tool(), suffix.group(1), Integer.parseInt(suffix.group(2)));
        }
        String result = switch (query.tool()) {
            case "search" -> code == null ? "(저장소 없음)" : code.search(query.arg());
            case "read" -> code == null ? "(저장소 없음)" : code.read(query.arg(), query.line(), 25);
            case "history" -> code == null ? "(저장소 없음)" : code.history(query.arg());
            case "logs" -> logs(query.arg());
            case "recheck" -> recheckSource(query.arg());
            case "calls" -> connected(code == null ? "(저장소 없음)" : code.graph().calls(query.arg().strip()));
            case "table" -> connected(code == null ? "(저장소 없음)" : code.graph().table(query.arg().strip()));
            default -> "(모르는 도구)";
        };
        return Masker.mask(result, query.tool().equals("recheck") ? 6000 : 3000);
    }

    private String connected(String result) {
        connections.append(result).append('\n');
        return result;
    }

    private static String cut(String text, int max) {
        return text.length() > max ? text.substring(0, max) : text;
    }

    private String logs(String text) {
        if (logFile == null || !Files.isReadable(logFile)) {
            return "(로그 파일 없음)";
        }
        Deque<String> last = new ArrayDeque<>();
        var decoder = StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPLACE);
        try (var reader = new java.io.BufferedReader(new java.io.InputStreamReader(Files.newInputStream(logFile), decoder))) {
            reader.lines().filter(line -> line.contains(text)).forEach(line -> {
                last.add(line.length() > 300 ? line.substring(0, 300) : line);
                if (last.size() > 40) {
                    last.removeFirst();
                }
            });
        } catch (IOException e) {
            return "(로그를 읽지 못함)";
        }
        return last.isEmpty() ? "(결과 없음)" : String.join("\n", last);
    }

    /** 인용한 글이 실제로 그 자리에 있는지 확인한다. 추론이 맞는지는 보지 않는다. */
    boolean exists(Citation citation) {
        // 모델이 diff의 +,- 기호나 조회 결과의 줄 번호를 붙여 옮기는 것은 떼고 비교한다.
        String raw = citation.quote().strip().replaceFirst("^(\\d+[:>]|[+-])\\s", "");
        String quote = squeeze(raw);
        if (quote.length() < 8) {
            return false;
        }
        return switch (citation.source()) {
            case "code" -> {
                if (squeeze(connections.toString()).contains(quote)) {
                    yield true;
                }
                if (code == null) {
                    yield false;
                }
                List<String> lines = code.lines(citation.path());
                int from = Math.max(0, citation.line() - 4);
                int to = Math.min(lines.size(), citation.line() + 3);
                yield from < to && squeeze(String.join(" ", lines.subList(from, to))).contains(quote);
            }
                        case "diff" -> code != null && squeeze(code.history(citation.path()).replaceAll("(?m)^[+-]", " ")).contains(quote);
            case "log" -> squeeze(Masker.mask(incidentLog, 20000)).contains(quote)
                    || squeeze(flow).contains(quote)
                    || squeeze(logs(raw.strip())).contains(quote);
            // 그 밖의 출처는 연결 도구가 만든 글에서 확인한다.
            default -> squeeze(section(citation.source())).contains(quote)
                    || squeeze(rechecked.getOrDefault(citation.source(), "")).contains(quote);
        };
    }

    private static String squeeze(String text) {
        return text == null ? "" : text.replaceAll("\\s+", " ").strip();
    }
}
