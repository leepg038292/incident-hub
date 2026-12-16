package io.incidenthub.verify;

import io.incidenthub.connector.Connector;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 재현 검증을 돌릴 격리 환경 설정. 글을 읽어 오지 않고 설정만 둔다(source 없음).
 * 설정: image, test(필수). prepare, db-image, db-env, cache-mount, timeout-seconds, memory,
 * extra-sources(모델에게 항상 줄 소스 경로, 쉼표로 구분: 엔티티 폴더 등), hint(테스트 작성 방법 안내), repeat(같은 가설을 돌릴 횟수, 기본 3)
 */
@Component
@Order(90)
class ReproConnector implements Connector {

    @Override
    public String id() {
        return "repro";
    }

    @Override
    public String category() {
        return "재현 검증";
    }

    @Override
    public List<String> requiredSettings() {
        return List.of("image", "test");
    }
}
