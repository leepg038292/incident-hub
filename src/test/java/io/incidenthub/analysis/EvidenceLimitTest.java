package io.incidenthub.analysis;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class EvidenceLimitTest {

    @Test
    void 짧은_글은_남기고_긴_글이_남은_분량을_나눈다() {
        Map<String, String> sections = new LinkedHashMap<>();
        sections.put("db", "a".repeat(5000));
        sections.put("cache", "짧은 글\n");
        sections.put("cloud", "b".repeat(5000));
        String out = Evidence.fit(sections, 1000);
        assertThat(out).contains("(출처: cache)\n짧은 글").contains("a".repeat(490)).contains("b".repeat(490))
                .doesNotContain("a".repeat(600));
        assertThat(out.length()).isLessThan(1200);
    }

    @Test
    void SQL의_주석과_값을_지운다() {
        assertThat(DbState.mask("update t set v='x' where id=7 /* token abc */")).isEqualTo("update t set v=? where id=?");
        assertThat(DbState.mask("select 1 -- user 42")).isEqualTo("select ?");
    }
}
