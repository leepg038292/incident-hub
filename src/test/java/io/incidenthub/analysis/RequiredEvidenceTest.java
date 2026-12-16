package io.incidenthub.analysis;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class RequiredEvidenceTest {

    @Test
    void 필수_묶음이_다_있으면_결측이_없다() {
        assertThat(RequiredEvidence.missing("DB잠금_데드락", Set.of("db", "code")::contains)).isEmpty();
        assertThat(RequiredEvidence.line("DB잠금_데드락", Set.of("db", "code", "log")::contains))
                .isEqualTo("근거 현황: 있음 [db, code], 결측 []");
    }

    @Test
    void 없는_출처는_결측으로_나온다() {
        assertThat(RequiredEvidence.missing("커넥션풀_스레드", Set.of("metric")::contains)).containsExactly("thread");
        assertThat(RequiredEvidence.missing("커넥션풀_스레드", Set.<String>of()::contains)).containsExactly("thread", "metric");
    }

    @Test
    void 대안_묶음은_그중_하나만_있으면_된다() {
        assertThat(RequiredEvidence.missing("외부호출_타임아웃", Set.of("code", "thread")::contains)).isEmpty();
        assertThat(RequiredEvidence.missing("외부호출_타임아웃", Set.of("code")::contains)).containsExactly("log/thread");
    }

    @Test
    void 유형을_모르면_확정할_수_없다() {
        assertThat(RequiredEvidence.missing("기타", s -> true)).containsExactly(RequiredEvidence.UNKNOWN_TYPE);
        assertThat(RequiredEvidence.missing("없는 유형", s -> true)).containsExactly(RequiredEvidence.UNKNOWN_TYPE);
        assertThat(RequiredEvidence.line("기타", s -> true)).contains("알 수 없음");
    }

    @Test
    void 확인_불가뿐인_구역은_없는_것으로_본다() {
        assertThat(Evidence.usable("[DB 상태: 알림 직후 한 번 조회]\n확인 불가 (SQLException)\n")).isFalse();
        assertThat(Evidence.usable("")).isFalse();
        assertThat(Evidence.usable("[DB 상태: 알림 직후 한 번 조회]\n열린 트랜잭션 0개\n")).isTrue();
        // 한 부분만 못 읽었으면 나머지는 쓸 수 있는 근거다.
        assertThat(Evidence.usable("열린 트랜잭션 0개\n데드락 기록: 확인 불가\n")).isTrue();
    }

    @Test
    void 증거의_출처_유무를_구역_내용으로_판단한다() {
        Evidence evidence = Evidence.of(null, null, null, null, "알림 본문", null, false, false)
                .with(Map.of("db", "[DB 상태]\n확인 불가 (연결 실패)\n", "metric", "CPU 평소 대비 3배\n"));
        assertThat(evidence.has("db")).isFalse();
        assertThat(evidence.has("metric")).isTrue();
        assertThat(evidence.has("thread")).isFalse();
        assertThat(evidence.has("code")).isFalse();
        assertThat(evidence.has("log")).isTrue();
        assertThat(List.of(evidence.has("diff"))).containsExactly(false);
    }
}
