package io.incidenthub.connector;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

/**
 * 장애를 조사할 때 읽는 곳 하나. 새 도구는 이 인터페이스를 구현한 빈 하나로 더한다.
 * 서비스 설정의 hub.services.&lt;서비스&gt;.connectors.&lt;id&gt; 아래 값을 읽고, 주소가 채워진 서비스에서만 켜진다.
 * 모두 읽기만 한다. 돌려주는 글이 곧 근거이므로 못 읽은 것은 "확인 불가"라고 적는다.
 */
public interface Connector {

    String id();

    /** 켜지는 데 필요한 설정. 첫 번째가 주소이고, 비어 있으면 그 서비스에서는 꺼진 것이다. */
    List<String> requiredSettings();

    /** 모델이 이 글을 인용할 때의 출처 이름(db, thread, metric). 근거 글을 만들지 않으면 null. */
    default String source() {
        return null;
    }

    /** 목록을 보여줄 때 묶는 이름 */
    default String category() {
        return "기타";
    }

    /** onAlert, onAnalysis를 이 시간까지만 기다린다. */
    default Duration timeout() {
        return Duration.ofSeconds(10);
    }

    /** 근거 글을 저장할 때 남기는 길이 */
    default int maxLength() {
        return 4000;
    }

    /** 알림이 온 직후에 모은다. 금방 사라지는 상태가 여기에 속한다. */
    default String onAlert(String service, Settings settings) {
        return "";
    }

    /** 분석할 때 모은다. 지난 시간의 값이 남아 있는 것이 여기에 속한다. */
    default String onAnalysis(String service, Settings settings, Instant alertAt) {
        return "";
    }

    /** 평소에 5초마다 불린다. 알림 전에 지나간 상태를 남길 때 쓴다. */
    default void tick(String service, Settings settings) {
    }
}
