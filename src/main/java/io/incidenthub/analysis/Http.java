package io.incidenthub.analysis;

import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.web.client.RestClient;

import java.time.Duration;

/** 조사용 조회는 대상이 멈춰 있을 때 불린다. 응답이 없는 곳을 끝없이 기다리지 않는다. */
final class Http {

    private Http() {
    }

    static RestClient client() {
        var factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(Duration.ofSeconds(3));
        factory.setReadTimeout(Duration.ofSeconds(3));
        return RestClient.builder().requestFactory(factory).build();
    }
}
