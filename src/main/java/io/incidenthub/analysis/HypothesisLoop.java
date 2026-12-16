package io.incidenthub.analysis;

import io.incidenthub.ai.Model;
import io.incidenthub.analysis.Evidence.Citation;
import io.incidenthub.analysis.Evidence.Query;
import org.bsc.langgraph4j.CompileConfig;
import org.bsc.langgraph4j.GraphInput;
import org.bsc.langgraph4j.RunnableConfig;
import org.bsc.langgraph4j.StateGraph;
import org.bsc.langgraph4j.checkpoint.MemorySaver;
import org.bsc.langgraph4j.state.AgentState;
import tools.jackson.databind.JsonNode;

import java.io.IOException;
import java.io.Serializable;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.bsc.langgraph4j.StateGraph.END;
import static org.bsc.langgraph4j.StateGraph.START;
import static org.bsc.langgraph4j.action.AsyncEdgeAction.edge_async;
import static org.bsc.langgraph4j.action.AsyncNodeAction.node_async;

/**
 * 가설 생성 → 증거 조회 → 판정 → (근거가 부족하면 다시 조회, 최대 2번) → 결론.
 * 조회는 코드가 하고, 모델은 무엇을 볼지 고르고 판정만 한다. 장애 상태와 복구 대상은 건드리지 않는다.
 */
public final class HypothesisLoop {

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(HypothesisLoop.class);

    private static final int MAX_ROUNDS = 3;

    /** 장애 유형. 먼저 유형을 고르고, 그 유형에서 전문가가 보는 근거로 가설을 세운다. */
    static final List<String> TYPE_LIST = List.of("DB잠금_데드락", "커넥션풀_스레드", "느린쿼리_N+1", "메모리_GC",
            "서버_CPU_디스크", "코드_예외", "캐시_데이터불일치", "외부호출_타임아웃", "배포_설정변경", "기타");
    private static final String TYPES = TYPE_LIST.stream().map(t -> '"' + t + '"').collect(java.util.stream.Collectors.joining(","));

    private static final String QUERY_ITEM = """
            {"type":"object","additionalProperties":false,"required":["tool","arg"],"properties":{\
            "tool":{"type":"string","enum":["search","read","history","logs","recheck","calls","table"]},\
            "arg":{"type":"string"},"line":{"type":"integer"}}}""";
    private static final String PLAN_SCHEMA = """
            {"type":"object","additionalProperties":false,"required":["incident_type","hypotheses"],"properties":{\
            "incident_type":{"type":"string","enum":[%s]},\
            "hypotheses":{"type":"array","minItems":2,"maxItems":3,"items":{"type":"object",\
            "additionalProperties":false,"required":["claim","refute_if","queries"],"properties":{\
            "claim":{"type":"string"},"refute_if":{"type":"string"},\
            "queries":{"type":"array","minItems":1,"maxItems":3,"items":%s}}}}}}""".formatted(TYPES, QUERY_ITEM);
    private static final String JUDGE_SCHEMA = """
            {"type":"object","additionalProperties":false,"required":["verdict","reason","citations","next_queries"],\
            "properties":{"verdict":{"type":"string","enum":["SUPPORTED","REFUTED","INSUFFICIENT"]},\
            "reason":{"type":"string"},\
            "citations":{"type":"array","maxItems":3,"items":{"type":"object","additionalProperties":false,\
            "required":["source","path","line","quote"],"properties":{\
            "source":{"type":"string","enum":[%s]},"path":{"type":"string"},\
            "line":{"type":"integer"},"quote":{"type":"string"}}}},\
            "next_queries":{"type":"array","maxItems":3,"items":%s}}}""";

    /** 인용할 수 있는 출처는 이번 근거에 실제로 있는 것만이다. */
    private static String judgeSchema(Evidence evidence) {
        String sources = evidence.sources().stream().map(s -> '"' + s + '"').collect(java.util.stream.Collectors.joining(","));
        return JUDGE_SCHEMA.formatted(sources, QUERY_ITEM);
    }

    public enum Grade { 확정, 추정, 반박, 미확정 }

    public record Hypothesis(String claim, String refuteIf, ArrayList<Query> queries, String evidence,
                             String verdict, String reason, ArrayList<Citation> citations) implements Serializable {

        boolean open() {
            return verdict.equals("INSUFFICIENT") && !queries.isEmpty();
        }
    }

    public record Finding(Grade grade, String claim, String refuteIf, String reason, List<Citation> citations) {
    }

    public record Result(List<Finding> findings, int rounds, int calls, long inputTokens, long outputTokens, String type,
                         String evidenceStatus) {

        public Result(List<Finding> findings, int rounds, int calls, long inputTokens, long outputTokens, String type) {
            this(findings, rounds, calls, inputTokens, outputTokens, type, "");
        }

        /** 상황판에 붙일 글. 반박된 가설도 남겨서 무엇을 지웠는지 보이게 한다. */
        public String text() {
            StringBuilder out = new StringBuilder();
            if (type != null && !type.isBlank()) {
                out.append("유형: ").append(type).append('\n');
            }
            if (evidenceStatus != null && !evidenceStatus.isBlank()) {
                out.append(evidenceStatus).append('\n');
            }
            if (!findings.isEmpty() && findings.stream().allMatch(f -> f.grade() == Grade.반박)) {
                out.append("가설이 모두 반박됐습니다. 원인 후보를 먼저 확인하세요.\n");
            }
            for (Finding f : findings) {
                out.append('[').append(f.grade()).append("] ").append(cut(f.claim(), 150)).append('\n');
                // 반박도 이유와 근거를 보여야 잘못 지운 것을 사람이 잡을 수 있다.
                out.append("  ").append(cut(f.reason(), 200)).append('\n');
                for (Citation c : f.citations()) {
                    out.append("  근거: ").append(c.source().equals("log") ? "로그" : c.source().equals("metric") ? "지표" : c.source().equals("db") ? "DB 상태" : c.source().equals("thread") ? "스레드 덤프" : c.source().equals("cache") ? "Redis 상태" : c.source().equals("container") ? "컨테이너 상태" : c.path().isBlank() ? c.source() : c.path()
                                    + (c.line() > 0 ? ":" + c.line() : " 변경 내역"))
                            .append(" `").append(cut(c.quote().strip(), 100)).append("`\n");
                }
            }
            return out.append("모델 호출 ").append(calls).append("번").toString();
        }

        private static String cut(String text, int max) {
            String line = text.replaceAll("\\s+", " ").strip();
            return line.length() > max ? line.substring(0, max) + "…" : line;
        }
    }

    static final class State extends AgentState {
        State(Map<String, Object> data) {
            super(data);
        }

        ArrayList<Hypothesis> hypotheses() {
            return this.<ArrayList<Hypothesis>>value("hypotheses").orElseGet(ArrayList::new);
        }

        int round() {
            return this.<Integer>value("round").orElse(0);
        }
    }

    private final Model model;
    private final int maxCalls;
    /** 끄면 코드 연결 도구(calls, table)를 모델에게 알리지 않는다. */
    private boolean codeGraph = true;

    public HypothesisLoop(Model model, int maxCalls) {
        this.model = model;
        this.maxCalls = maxCalls;
    }

    public Result analyze(String incident, Evidence evidence) {
        codeGraph = evidence.codeGraph();
        AtomicInteger calls = new AtomicInteger();
        AtomicLong input = new AtomicLong();
        AtomicLong output = new AtomicLong();
        AtomicReference<String> type = new AtomicReference<>("");
        ExecutorService pool = Executors.newFixedThreadPool(3);
        try {
            String context = "[장애]\n" + incident + "\n\n" + evidence.initial();
            var graph = new StateGraph<>(State::new)
                    .addNode("plan", node_async(state -> {
                        JsonNode body = ask("plan", context, PLAN_SCHEMA, calls, input, output);
                        String chosen = body.path("incident_type").asString("");
                        type.set(TYPE_LIST.contains(chosen) ? chosen : "기타");
                        return Map.of("hypotheses", plan(body));
                    }))
                    .addNode("gather", node_async(state -> Map.of("hypotheses", gather(state.hypotheses(), evidence))))
                    .addNode("judge", node_async(state -> {
                        var futures = state.hypotheses().stream().map(h -> CompletableFuture.supplyAsync(
                                () -> judge(h, context, evidence, calls, input, output), pool)).toList();
                        return Map.of("hypotheses", new ArrayList<>(futures.stream().map(CompletableFuture::join).toList()),
                                "round", state.round() + 1);
                    }))
                    .addEdge(START, "plan")
                    .addEdge("plan", "gather")
                    .addEdge("gather", "judge")
                    .addConditionalEdges("judge", edge_async(state ->
                                    state.round() < MAX_ROUNDS && calls.get() < maxCalls
                                            && state.hypotheses().stream().anyMatch(Hypothesis::open) ? "more" : "done"),
                            Map.of("more", "gather", "done", END))
                    .compile(CompileConfig.builder().checkpointSaver(new MemorySaver()).recursionLimit(20).build());
            var config = RunnableConfig.builder().threadId(UUID.randomUUID().toString()).build();
            State end;
            try {
                end = graph.invoke(GraphInput.args(Map.of()), config).orElseThrow();
            } catch (Exception first) {
                // 모델 호출이 한 번 실패하면 저장된 단계부터 한 번만 이어서 실행한다.
                end = graph.invoke(GraphInput.resume(), config).orElseThrow();
            }
            List<String> gaps = RequiredEvidence.missing(type.get(), evidence::has);
            return new Result(grade(end.hypotheses(), evidence, gaps), end.round(), calls.get(), input.get(), output.get(), type.get(),
                    RequiredEvidence.line(type.get(), evidence::has));
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException(e);
        } finally {
            pool.shutdownNow();
        }
    }

    private JsonNode ask(String step, String text, String schema, AtomicInteger calls, AtomicLong input, AtomicLong output) {
        if (calls.incrementAndGet() > maxCalls) {
            calls.decrementAndGet();
            throw new IllegalStateException("호출 상한 " + maxCalls + "번에 도달");
        }
        String system = prompt(step);
        if (!codeGraph) {
            system = system.lines().filter(line -> !line.contains("calls:") && !line.contains("table:")
                    && !line.contains("[코드 연결]")).collect(java.util.stream.Collectors.joining("\n"));
            schema = schema.replace(",\"calls\",\"table\"", "");
        }
        var reply = model.ask(system, text, schema);
        input.addAndGet(reply.inputTokens());
        output.addAndGet(reply.outputTokens());
        return reply.body();
    }

    private static ArrayList<Hypothesis> plan(JsonNode body) {
        ArrayList<Hypothesis> out = new ArrayList<>();
        body.path("hypotheses").forEach(h -> {
            if (out.size() < 3) {
                out.add(new Hypothesis(h.path("claim").asString(""), h.path("refute_if").asString(""),
                        queries(h.path("queries")), "", "INSUFFICIENT", "", new ArrayList<>()));
            }
        });
        if (out.isEmpty()) {
            throw new IllegalStateException("가설이 없음");
        }
        return out;
    }

    private static ArrayList<Query> queries(JsonNode array) {
        ArrayList<Query> out = new ArrayList<>();
        array.forEach(q -> {
            if (out.size() < 3) {
                out.add(new Query(q.path("tool").asString(""), q.path("arg").asString(""), q.path("line").asInt(0)));
            }
        });
        return out;
    }

    private static ArrayList<Hypothesis> gather(List<Hypothesis> hypotheses, Evidence evidence) {
        ArrayList<Hypothesis> out = new ArrayList<>();
        for (Hypothesis h : hypotheses) {
            if (!h.open()) {
                out.add(h);
                continue;
            }
            StringBuilder found = new StringBuilder(h.evidence());
            for (Query q : h.queries()) {
                log.info("조회 {} {}:{}", q.tool(), q.arg(), q.line());
                found.append("\n[").append(q.tool()).append(' ').append(q.arg())
                        .append(q.line() > 0 ? ":" + q.line() : "").append("]\n").append(evidence.run(q)).append('\n');
            }
            String all = found.length() > 14000 ? found.substring(found.length() - 14000) : found.toString();
            out.add(new Hypothesis(h.claim(), h.refuteIf(), h.queries(), all, h.verdict(), h.reason(), h.citations()));
        }
        return out;
    }

    private Hypothesis judge(Hypothesis h, String context, Evidence evidence, AtomicInteger calls, AtomicLong input, AtomicLong output) {
        if (!h.open() || calls.get() >= maxCalls) {
            return h;
        }
        JsonNode body = ask("judge", context + "\n\n[가설]\n" + h.claim() + "\n[반박 조건]\n" + h.refuteIf()
                + "\n\n[이 가설을 위해 조회한 것]\n" + h.evidence(), judgeSchema(evidence), calls, input, output);
        ArrayList<Citation> citations = new ArrayList<>();
        body.path("citations").forEach(c -> citations.add(new Citation(c.path("source").asString(""),
                c.path("path").asString(""), c.path("line").asInt(0), c.path("quote").asString(""))));
        return new Hypothesis(h.claim(), h.refuteIf(), queries(body.path("next_queries")), h.evidence(),
                body.path("verdict").asString("INSUFFICIENT"), body.path("reason").asString(""), citations);
    }

    /**
     * 등급은 모델이 아니라 코드가 정한다. 인용이 하나라도 실재하지 않으면 미확정이다.
     * 반박도 실재하는 인용이 있어야 한다. "조회에 안 나왔다"만으로는 지우지 않고 미확정으로 둔다.
     * 확정은 지지된 가설이 하나뿐이고 나머지가 모두 반박됐을 때만 붙인다.
     */
    private static List<Finding> grade(List<Hypothesis> hypotheses, Evidence evidence, List<String> gaps) {
        long supported = hypotheses.stream().filter(h -> h.verdict().equals("SUPPORTED")).count();
        long refuted = hypotheses.stream().filter(h -> h.verdict().equals("REFUTED") && backed(h, evidence)).count();
        return hypotheses.stream().map(h -> {
            Grade grade = Grade.미확정;
            String reason = h.reason();
            if (h.verdict().equals("REFUTED")) {
                if (backed(h, evidence)) {
                    grade = Grade.반박;
                } else {
                    reason = "반박할 근거를 대지 못함: " + reason;
                }
            } else if (h.verdict().equals("SUPPORTED")) {
                if (!backed(h, evidence)) {
                    h.citations().stream().filter(c -> !evidence.exists(c)).forEach(c -> log.info("확인 못 한 인용 {}", c));
                    reason = "인용한 근거를 확인하지 못함";
                } else {
                    boolean onlyLog = h.citations().stream().allMatch(c -> c.source().equals("log"));
                    boolean alone = supported == 1 && refuted == hypotheses.size() - 1 && !(onlyLog && !evidence.hasTraceId());
                    // 확정은 가설이 맞다면 지금도 보여야 할 것을 다시 읽어 확인한 뒤에만 붙인다. 인용이 있다는 것만으로는 부족하다.
                    boolean seenNow = h.citations().stream().anyMatch(evidence::confirmedNow);
                    // 스레드 덤프나 DB 상태가 원인 자체를 직접 보여주면 코드 설명이 없어도 된다. 지표나 로그는 증상일 뿐이라 코드나 변경 내역이 필요하다.
                    boolean explained = !evidence.hasRepository() || h.citations().stream()
                            .anyMatch(c -> !evidence.observed(c)
                                    || (c.source().equals("thread") || c.source().equals("db")) && evidence.confirmedNow(c) && linked(c, h.claim()));
                    grade = alone && seenNow && explained ? Grade.확정 : Grade.추정;
                    if (grade == Grade.확정 && !gaps.isEmpty()) {
                        grade = Grade.추정;
                        reason = "필수 근거 결측(" + String.join(", ", gaps) + ")이라 추정으로 둠: " + reason;
                    }
                    if (alone && !(seenNow && explained)) {
                        reason = (seenNow ? "코드나 변경 내역의 설명이 없어 추정으로 둠: " : "지금 다시 읽어 확인하지 못해 추정으로 둠: ") + reason;
                    }
                }
            }
            List<Citation> citations = grade == Grade.미확정 ? List.of() : h.citations();
            return new Finding(grade, h.claim(), h.refuteIf(), reason, citations);
        }).sorted((a, b) -> Integer.compare(order(a.grade()), order(b.grade()))).toList();
    }

    private static final java.util.Set<String> GENERIC = java.util.Set.of("select", "update", "insert", "delete", "from", "where",
            "blocked", "waiting", "runnable", "thread", "state", "lock", "locks", "transaction", "query", "java", "lang", "sleep");

    /** 인용이 가설과 같은 대상(클래스, 메서드, 테이블 이름 등)을 말하는가. 아무 DB 상태나 스레드 덤프가 있다고 원인을 직접 보였다고 보지 않는다. */
    static boolean linked(Citation citation, String claim) {
        java.util.Set<String> claimWords = words(claim);
        return words(citation.quote()).stream().anyMatch(claimWords::contains);
    }

    private static java.util.Set<String> words(String text) {
        java.util.Set<String> out = new java.util.HashSet<>();
        var m = java.util.regex.Pattern.compile("[A-Za-z_][A-Za-z0-9_]{4,}").matcher(text);
        while (m.find()) {
            String w = m.group().toLowerCase();
            if (!GENERIC.contains(w)) {
                out.add(w);
            }
        }
        return out;
    }

    private static boolean backed(Hypothesis h, Evidence evidence) {
        return !h.citations().isEmpty() && h.citations().stream().allMatch(evidence::exists);
    }

    private static int order(Grade grade) {
        return switch (grade) {
            case 확정 -> 0;
            case 추정 -> 1;
            case 미확정 -> 2;
            case 반박 -> 3;
        };
    }

    private static String prompt(String step) {
        try (var in = HypothesisLoop.class.getResourceAsStream("/analysis/" + step + "-prompt.txt")) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
