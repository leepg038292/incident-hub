package io.incidenthub.analysis;

import io.incidenthub.connector.Connector;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

import java.util.List;

/** 대상 서비스의 저장소. 글을 미리 만들지 않고 Evidence가 필요한 코드를 골라 읽는다. 설정: repo, ref */
@Component
@Order(4)
class GitConnector implements Connector {

    @Override
    public String id() {
        return "git";
    }

    @Override
    public String category() {
        return "코드";
    }

    @Override
    public List<String> requiredSettings() {
        return List.of("repo");
    }
}
