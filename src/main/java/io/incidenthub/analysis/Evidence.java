package io.incidenthub.analysis;

import io.incidenthub.incident.Masker;

import java.io.IOException;
import java.io.Serializable;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 장애 하나를 조사할 때 읽을 수 있는 것. 모두 조회이고, 모델에 보내기 전에 가린다. */
public final class Evidence {

    public record Query(String tool, String arg, int line) implements Serializable {
    }

    /** 근거로 인용한 곳. source는 code, diff, log 중 하나다. */
    public record Citation(String source, String path, int line, String quote) implements Serializable {
    }

    private static final Pattern FRAME =
            Pattern.compile("at ([\\w.]+)(?:\\$[\\w$]+)?\\.[\\w$<>]+\\((\\w+\\.(?:java|kt)):(\\d+)\\)");

    private final CodeRepo code;
    private final Path logFile;
    /** 알림 메시지와 스택트레이스. 로그 인용은 여기에서도 확인한다. */
    private final String incidentLog;
    private final String traceId;

    private Evidence(CodeRepo code, Path logFile, String incidentLog, String traceId) {
        this.code = code;
        this.logFile = logFile;
        this.incidentLog = incidentLog;
        this.traceId = traceId;
    }

    public static Evidence of(String repo, String ref, String release, String logFile, String incidentLog, String traceId) {
        return new Evidence(
                repo == null || repo.isBlank() ? null : CodeRepo.open(repo, ref, release),
                logFile == null || logFile.isBlank() ? null : Path.of(logFile),
                incidentLog == null ? "" : incidentLog,
                traceId == null || traceId.length() < 8 ? null : traceId);
    }

    boolean hasTraceId() {
        return traceId != null;
    }

    /** 모델이 고르기 전에 코드가 모아 주는 것: 스택트레이스에 나온 코드, 그 파일의 최근 변경, 관련 로그 */
    public String initial() {
        StringBuilder out = new StringBuilder();
        if (code != null) {
            out.append("[저장소 커밋 ").append(code.ref()).append("]\n");
            Set<String> seen = new LinkedHashSet<>();
            Matcher frame = FRAME.matcher(incidentLog);
            while (frame.find() && seen.size() < 3) {
                String pkg = frame.group(1).contains(".")
                        ? frame.group(1).substring(0, frame.group(1).lastIndexOf('.')).replace('.', '/') + "/" : "";
                String file = code.resolve(pkg + frame.group(2));
                if (file != null && seen.add(file)) {
                    out.append("[코드] ").append(code.read(file, Integer.parseInt(frame.group(3)), 15));
                }
            }
            for (String file : seen.stream().limit(2).toList()) {
                out.append("[최근 변경] ").append(file).append('\n').append(code.history(file)).append('\n');
            }
        }
        if (traceId != null) {
            out.append("[요청 ").append(traceId).append("의 로그]\n").append(logs(traceId)).append('\n');
        }
        return Masker.mask(out.toString(), 14000);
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
            default -> "(모르는 도구)";
        };
        return Masker.mask(result, 3000);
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
                    || squeeze(logs(raw.strip())).contains(quote);
            default -> false;
        };
    }

    private static String squeeze(String text) {
        return text == null ? "" : text.replaceAll("\\s+", " ").strip();
    }
}
