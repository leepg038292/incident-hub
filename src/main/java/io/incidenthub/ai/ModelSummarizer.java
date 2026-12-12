package io.incidenthub.ai;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/** 모델 1회 호출로 만드는 요약과 원인 후보. */
@Component
@ConditionalOnProperty(name = "hub.ai.provider", havingValue = "claude-cli")
class ModelSummarizer implements Summarizer {

    private static final String SCHEMA = """
            {"type":"object","additionalProperties":false,"required":["summary","causes"],\
            "properties":{"summary":{"type":"string"},\
            "causes":{"type":"array","items":{"type":"string"},"minItems":1,"maxItems":3}}}""";

    private final Model model;
    private final String prompt;

    ModelSummarizer(Model model) throws IOException {
        this.model = model;
        this.prompt = new ClassPathResource("ai/summary-prompt.txt").getContentAsString(StandardCharsets.UTF_8);
    }

    @Override
    public Summary summarize(String log) {
        var reply = model.ask(prompt, log, SCHEMA);
        String summary = reply.body().path("summary").asString("");
        if (summary.isBlank()) {
            throw new IllegalStateException("요약이 비어 있음");
        }
        List<String> causes = new ArrayList<>();
        reply.body().path("causes").forEach(cause -> causes.add(cause.asString("")));
        return new Summary(summary, causes);
    }
}
