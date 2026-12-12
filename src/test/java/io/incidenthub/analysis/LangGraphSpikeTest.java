package io.incidenthub.analysis;

import org.bsc.langgraph4j.CompileConfig;
import org.bsc.langgraph4j.GraphInput;
import org.bsc.langgraph4j.RunnableConfig;
import org.bsc.langgraph4j.StateGraph;
import org.bsc.langgraph4j.checkpoint.MemorySaver;
import org.bsc.langgraph4j.state.AgentState;
import org.bsc.langgraph4j.state.Channel;
import org.bsc.langgraph4j.state.Channels;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.bsc.langgraph4j.StateGraph.END;
import static org.bsc.langgraph4j.StateGraph.START;
import static org.bsc.langgraph4j.action.AsyncEdgeAction.edge_async;
import static org.bsc.langgraph4j.action.AsyncNodeAction.node_async;

/** 3단계에 쓸 기능 확인: 갈라졌다 합치기, 되돌아가기, 저장 후 이어 실행, 반복 제한. */
class LangGraphSpikeTest {

    static final class State extends AgentState {
        static final Map<String, Channel<?>> SCHEMA = Map.of("trail", Channels.appenderWithDuplicate(ArrayList::new));

        State(Map<String, Object> data) {
            super(data);
        }

        List<String> trail() {
            return this.<List<String>>value("trail").orElse(List.of());
        }
    }

    @Test
    void 갈라졌다_합친_뒤_부족하면_되돌아가고_실패한_곳부터_이어_실행한다() throws Exception {
        AtomicBoolean failOnce = new AtomicBoolean(true);
        var graph = new StateGraph<>(State.SCHEMA, State::new)
                .addNode("plan", node_async(s -> Map.of("trail", "plan")))
                .addNode("left", node_async(s -> Map.of("trail", "left")))
                .addNode("right", node_async(s -> Map.of("trail", "right")))
                .addNode("judge", node_async(s -> {
                    if (failOnce.getAndSet(false)) {
                        throw new IllegalStateException("모델 호출 실패");
                    }
                    return Map.of("trail", "judge");
                }))
                .addNode("again", node_async(s -> Map.of("trail", "again")))
                .addEdge(START, "plan")
                .addEdge("plan", "left")
                .addEdge("plan", "right")
                .addEdge("left", "judge")
                .addEdge("right", "judge")
                .addConditionalEdges("judge",
                        edge_async(s -> s.trail().contains("again") ? "done" : "more"),
                        Map.of("more", "again", "done", END))
                .addEdge("again", "judge")
                .compile(CompileConfig.builder().checkpointSaver(new MemorySaver()).build());
        var config = RunnableConfig.builder().threadId("t1").build();

        assertThatThrownBy(() -> graph.invoke(GraphInput.args(Map.of()), config)).hasStackTraceContaining("모델 호출 실패");
        var state = graph.invoke(GraphInput.resume(), config).orElseThrow();

        assertThat(state.trail()).containsExactlyInAnyOrder("plan", "left", "right", "judge", "again", "judge");
        assertThat(state.trail().stream().filter("plan"::equals)).hasSize(1);
    }

    @Test
    void 끝나지_않는_반복은_제한에서_멈춘다() throws Exception {
        List<String> ran = new ArrayList<>();
        var graph = new StateGraph<>(State.SCHEMA, State::new)
                .addNode("loop", node_async(s -> {
                    ran.add("loop");
                    return Map.of();
                }))
                .addEdge(START, "loop")
                .addEdge("loop", "loop")
                .compile(CompileConfig.builder().recursionLimit(5).build());

        try {
            graph.invoke(Map.of());
        } catch (Exception e) {
            System.out.println("LIMIT: " + e);
        }
        System.out.println("RAN " + ran.size());
        assertThat(ran).hasSizeLessThanOrEqualTo(5);
    }
}
