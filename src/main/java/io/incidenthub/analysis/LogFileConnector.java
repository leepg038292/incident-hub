package io.incidenthub.analysis;

import io.incidenthub.connector.Connector;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

import java.util.List;

/** 대상 서비스의 로그 파일. Evidence가 흐름을 정리하고 검색한다. 설정: path */
@Component
@Order(5)
class LogFileConnector implements Connector {

    @Override
    public String id() {
        return "logfile";
    }

    @Override
    public String category() {
        return "로그";
    }

    @Override
    public List<String> requiredSettings() {
        return List.of("path");
    }
}
