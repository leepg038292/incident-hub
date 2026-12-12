package io.incidenthub.analysis;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 로그 파일을 읽어 장애의 흐름을 정리한다: 이 요청에 일어난 일, 같은 대상을 다룬 다른 요청, 앞뒤 10분의 에러.
 * 고르고 세는 것은 코드가 하고 모델은 읽기만 한다. 서비스마다 다른 낱말은 쓰지 않는다.
 */
final class LogFlow {

    private static final long WINDOW_SECONDS = 600;
    private static final int MAX_STEPS = 30;
    private static final int MAX_RELATED = 15;
    private static final int MAX_ERRORS = 10;

    /** 시각으로 시작하는 줄이 한 건의 시작이다. 뒤따르는 줄(스택트레이스)은 같은 건이다. */
    private static final Pattern HEAD = Pattern.compile(
            "^-?(?:(\\d{4}-\\d\\d-\\d\\d)[T ])?(\\d\\d:\\d\\d:\\d\\d(?:\\.\\d+)?)(?:Z|[+-]\\d\\d:?\\d\\d)?"
                    + "\\s+-?\\s*(TRACE|DEBUG|INFO|WARN|ERROR)\\b(.*)$");
    private static final Pattern ANSI = Pattern.compile("\u001B\\[[;\\d]*m");
    private static final Pattern BRACKETS = Pattern.compile("^(?:\\s*\\d+\\s+---)?(?:\\s*\\[[^\\]]*\\])+\\s*");
    private static final Pattern EXCEPTION = Pattern.compile("^(?:Caused by: )?[\\w.$]+(?:Exception|Error)\\b.*");
    private static final Pattern ENTITY = Pattern.compile("\\b([a-zA-Z]+Id)\\s*[=:]\\s*(\\d+)\\b");

    private static final class Entry {
        long at;
        String time;
        String level;
        String message;
        String cause = "";
        boolean mine;

        boolean failed() {
            return level.equals("ERROR") || level.equals("WARN");
        }

        String key() {
            return level + " " + message.replaceAll("\\d+", "#") + " " + cause.replaceAll("\\d+", "#");
        }

        String text() {
            return level + " " + cut(message, 220) + (cause.isEmpty() ? "" : " | " + cut(cause, 220));
        }
    }

    private static final class Group {
        final Entry first;
        Entry last;
        int count;

        Group(Entry first) {
            this.first = first;
        }

        String line() {
            return first.time + " " + first.text() + (count > 1 ? " (×" + count + ", 마지막 " + last.time + ")" : "");
        }
    }

    private LogFlow() {
    }

    static String of(Path file, String traceId, String incidentLog) {
        List<Entry> entries;
        try {
            entries = read(file, traceId, entities(incidentLog));
        } catch (IOException e) {
            return "";
        }
        List<Entry> mine = entries.stream().filter(e -> e.mine).toList();
        long firstError = mine.stream().filter(Entry::failed).mapToLong(e -> e.at).findFirst()
                .orElse(entries.stream().filter(Entry::failed).mapToLong(e -> e.at).reduce((a, b) -> b).orElse(-1));
        if (firstError < 0) {
            return "";
        }
        long lastMine = mine.isEmpty() ? firstError : mine.getLast().at;
        long from = firstError - WINDOW_SECONDS;
        long to = lastMine + WINDOW_SECONDS;
        StringBuilder out = new StringBuilder();

        if (!mine.isEmpty()) {
            // 요청의 첫 기록은 어떤 요청이었는지 보여주므로 낮은 등급이라도 남긴다.
            List<Entry> steps = new ArrayList<>();
            steps.add(mine.getFirst());
            mine.stream().skip(1).filter(e -> !e.level.equals("DEBUG") && !e.level.equals("TRACE")).forEach(steps::add);
            List<Group> groups = new ArrayList<>(group(steps).values());
            if (groups.size() > MAX_STEPS) {
                List<Group> kept = new ArrayList<>(groups.subList(0, 5));
                kept.addAll(groups.subList(groups.size() - (MAX_STEPS - 5), groups.size()));
                groups = kept;
            }
            out.append("[이 요청의 흐름 ").append(traceId).append(" — 시간순, 같은 내용은 묶음]\n");
            groups.forEach(g -> out.append(g.line()).append('\n'));
        }

        Set<String> ids = entities(incidentLog);
        List<Entry> related = entries.stream()
                .filter(e -> !e.mine && !e.level.equals("DEBUG") && !e.level.equals("TRACE")
                        && e.at >= from && e.at <= lastMine && mentions(e.message, ids))
                .toList();
        if (!related.isEmpty()) {
            out.append("[같은 대상(").append(String.join(", ", ids))
                    .append(")을 다룬 다른 요청의 기록 — 첫 실패 10분 전부터]\n");
            group(related).values().stream().limit(MAX_RELATED).forEach(g -> out.append(g.line()).append('\n'));
        }

        Map<String, Group> all = group(entries.stream().filter(Entry::failed).toList());
        Map<String, Group> near = group(entries.stream().filter(e -> e.failed() && e.at >= from && e.at <= to).toList());
        if (!near.isEmpty()) {
            out.append("[첫 실패 앞뒤 10분의 경고와 에러 — 종류별 건수, 로그에서 처음 나온 시각]\n");
            near.entrySet().stream()
                    .sorted(Comparator.comparingInt((Map.Entry<String, Group> e) -> e.getValue().count).reversed())
                    .limit(MAX_ERRORS)
                    .forEach(e -> out.append(e.getValue().count).append("건, 처음 ")
                            .append(all.get(e.getKey()).first.time).append(": ")
                            .append(e.getValue().first.text()).append('\n'));
        }
        return out.toString();
    }

    private static Map<String, Group> group(List<Entry> entries) {
        Map<String, Group> groups = new LinkedHashMap<>();
        for (Entry e : entries) {
            Group group = groups.computeIfAbsent(e.key(), key -> new Group(e));
            group.last = e;
            group.count++;
        }
        return groups;
    }

    /** 알림에 나온 대상 번호. 예: crewId=4, outboxId=16 */
    private static Set<String> entities(String text) {
        Set<String> ids = new LinkedHashSet<>();
        Matcher m = ENTITY.matcher(text);
        while (m.find() && ids.size() < 4) {
            ids.add(m.group(1) + "=" + m.group(2));
        }
        return ids;
    }

    private static boolean mentions(String message, Set<String> ids) {
        Matcher m = ENTITY.matcher(message);
        while (m.find()) {
            if (ids.contains(m.group(1) + "=" + m.group(2))) {
                return true;
            }
        }
        return false;
    }

    /** 흐름에 쓸 수 있는 건만 남긴다: 이 요청의 것, 경고와 에러, 같은 대상을 말하는 것. */
    private static List<Entry> read(Path file, String traceId, Set<String> ids) throws IOException {
        List<Entry> kept = new ArrayList<>();
        var decoder = StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPLACE);
        try (var reader = new BufferedReader(new InputStreamReader(Files.newInputStream(file), decoder))) {
            Entry current = null;
            long day = 0;
            long previous = 0;
            String line;
            while ((line = reader.readLine()) != null) {
                line = ANSI.matcher(line).replaceAll("");
                Matcher head = HEAD.matcher(line);
                if (!head.matches()) {
                    String next = line.strip();
                    if (current != null && EXCEPTION.matcher(next).matches()
                            && (current.cause.isEmpty() || next.startsWith("Caused by"))) {
                        current.cause = next;
                    }
                    continue;
                }
                keep(kept, current, ids);
                long seconds = LocalTime.parse(head.group(2)).toSecondOfDay();
                if (head.group(1) != null) {
                    day = LocalDate.parse(head.group(1)).toEpochDay();
                } else if (seconds + 43200 < previous) {
                    day++; // 날짜가 없는 로그가 자정을 넘긴 경우
                }
                previous = seconds;
                current = new Entry();
                current.at = day * 86400 + seconds;
                current.time = head.group(2);
                current.level = head.group(3);
                current.mine = traceId != null && line.contains(traceId);
                current.message = BRACKETS.matcher(head.group(4)).replaceFirst("").replaceAll("\\s+", " ").strip();
            }
            keep(kept, current, ids);
        }
        return kept;
    }

    private static void keep(List<Entry> kept, Entry entry, Set<String> ids) {
        if (entry != null && (entry.mine || entry.failed()
                || (entry.level.equals("INFO") && mentions(entry.message, ids)))) {
            kept.add(entry);
            if (kept.size() > 5000) {
                kept.removeFirst();
            }
        }
    }

    private static String cut(String text, int max) {
        return text.length() > max ? text.substring(0, max) + "…" : text;
    }
}
