package io.incidenthub.analysis;

import org.slf4j.LoggerFactory;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Spring Actuator의 스레드 덤프를 1초 간격으로 여러 번 읽어 "앱 코드의 어디에 몇 개가 멈춰 있는지"로 묶는다.
 * 대기 중인 빈 스레드는 버린다. 잠금이 있으면 누가 쥐고 있는지 적는다. 알림 뒤에 읽으므로 그 전에 끝난 정지는 못 본다.
 */
public final class ThreadDumps {

    private static final int SAMPLES = 3;
    private static final int GROUPS = 6;

    private record Seen(int max, int samples, String detail) {
    }

    private ThreadDumps() {
    }

    /** url이 비어 있으면 빈 글. "file:"이면 저장해 둔 결과를 읽는다. appPackage로 시작하는 줄만 앱 코드로 본다. */
    public static String describe(String url, String appPackage) {
        return describe(url, appPackage, Http.client());
    }

    static String describe(String url, String appPackage, RestClient http) {
        if (url == null || url.isBlank()) {
            return "";
        }
        String header = "[스레드 덤프: 알림 직후 1초 간격 " + SAMPLES + "번]\n";
        try {
            if (url.startsWith("file:")) {
                return Files.readString(Path.of(url.substring(5)));
            }
            RestClient client = http;
            List<JsonNode> dumps = new ArrayList<>();
            for (int i = 0; i < SAMPLES; i++) {
                if (i > 0) {
                    Thread.sleep(1000);
                }
                dumps.add(client.get().uri(URI.create(url)).header("Accept", "application/json")
                        .retrieve().body(JsonNode.class).path("threads"));
            }
            return header + summarize(dumps, appPackage);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return header + "확인 불가 (중단됨)\n";
        } catch (IOException | RuntimeException e) {
            LoggerFactory.getLogger(ThreadDumps.class).warn("스레드 덤프를 읽지 못했습니다. {}", e.getMessage());
            return header + "확인 불가 (" + e.getClass().getSimpleName() + ")\n";
        }
    }

    static String summarize(List<JsonNode> dumps, String appPackage) {
        Map<String, Seen> groups = new LinkedHashMap<>();
        for (JsonNode threads : dumps) {
            Map<String, JsonNode> byId = new LinkedHashMap<>();
            threads.forEach(t -> byId.put(t.path("threadId").asString(""), t));
            Map<String, List<JsonNode>> same = new LinkedHashMap<>();
            for (JsonNode thread : byId.values()) {
                List<String> app = appFrames(thread, appPackage);
                if (app.isEmpty()) {
                    continue;
                }
                String state = thread.path("threadState").asString("");
                same.computeIfAbsent(state + "\n" + top(thread) + String.join("", app), k -> new ArrayList<>()).add(thread);
            }
            same.forEach((key, list) -> {
                Seen before = groups.get(key);
                JsonNode one = list.getFirst();
                String detail = detail(one, byId, appPackage);
                groups.put(key, before == null ? new Seen(list.size(), 1, detail)
                        : new Seen(Math.max(before.max(), list.size()), before.samples() + 1, before.detail()));
            });
        }
        if (groups.isEmpty()) {
            return "앱 코드를 실행 중인 스레드가 없었음\n";
        }
        StringBuilder out = new StringBuilder();
        groups.values().stream()
                .sorted((a, b) -> a.samples() == b.samples() ? b.max() - a.max() : b.samples() - a.samples())
                .limit(GROUPS)
                .forEach(g -> out.append("■ 스레드 최대 ").append(g.max()).append("개, ").append(dumps.size())
                        .append("번 중 ").append(g.samples()).append("번 관찰: ").append(g.detail()));
        return out.toString();
    }

    private static String detail(JsonNode thread, Map<String, JsonNode> byId, String appPackage) {
        String state = thread.path("threadState").asString("");
        StringBuilder out = new StringBuilder(state).append(", 지금 위치 ").append(top(thread));
        appFrames(thread, appPackage).forEach(f -> out.append("    ").append(f));
        JsonNode owner = byId.get(thread.path("lockOwnerId").asString(""));
        if (state.equals("BLOCKED") && owner != null) {
            out.append("  이 잠금을 쥔 스레드 ").append(owner.path("threadName").asString(""))
                    .append(": ").append(owner.path("threadState").asString("")).append(", 지금 위치 ").append(top(owner));
            appFrames(owner, appPackage).forEach(f -> out.append("    ").append(f));
        }
        return out.toString();
    }

    /** 맨 위 한 줄. 무엇을 하며 멈췄는지(sleep, 소켓 읽기, 연결 대기 등)가 보인다. */
    private static String top(JsonNode thread) {
        JsonNode frame = thread.path("stackTrace").path(0);
        return frame.isMissingNode() ? "(없음)\n"
                : frame.path("className").asString("") + "." + frame.path("methodName").asString("") + "\n";
    }

    /** 스택트레이스와 같은 모양으로 적는다. 그래야 여기 나온 줄의 코드를 찾아 함께 줄 수 있다. */
    private static List<String> appFrames(JsonNode thread, String appPackage) {
        List<String> frames = new ArrayList<>();
        for (JsonNode f : thread.path("stackTrace")) {
            String type = f.path("className").asString("");
            int line = f.path("lineNumber").asInt(0);
            if (appPackage != null && type.startsWith(appPackage) && line > 0 && !type.contains("$$") && frames.size() < 6) {
                frames.add("at " + type + "." + f.path("methodName").asString("") + "("
                        + f.path("fileName").asString("") + ":" + line + ")\n");
            }
        }
        return frames;
    }

    /** 녹화 스크립트가 같은 코드로 덤프를 저장할 때 쓴다. */
    public static void main(String[] args) {
        System.out.print(describe(args[0], args[1]));
    }
}
