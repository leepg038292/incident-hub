package io.incidenthub.ai;

import tools.jackson.databind.JsonNode;

/** 모델 1회 호출. 도구는 주지 않고, 정해진 JSON 모양으로만 답을 받는다. */
public interface Model {

    /** 실패하면 예외를 던진다. */
    Reply ask(String system, String input, String schema);

    record Reply(JsonNode body, long inputTokens, long outputTokens) {
    }
}
