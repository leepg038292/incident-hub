package io.incidenthub.ai;

import java.util.List;

/** 오류 로그를 한 번 읽고 요약과 원인 후보를 만든다. 모델을 바꿀 때는 구현만 바꾼다. */
public interface Summarizer {

    /** 실패하면 예외를 던진다. */
    Summary summarize(String log);

    record Summary(String summary, List<String> causes) {
    }
}
