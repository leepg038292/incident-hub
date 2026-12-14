package io.incidenthub.analysis;

import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.web.client.RestClient;

import java.time.Duration;
import java.util.Base64;
import java.nio.charset.StandardCharsets;

/** 조사용 조회는 대상이 멈춰 있을 때 불린다. 응답이 없는 곳을 끝없이 기다리지 않는다. */
final class Http {

    private Http() {
    }

    /** token이 있으면 Bearer, 없고 user가 있으면 Basic. 둘 다 없으면 인증 없이. */
    static RestClient authorized(String user, String password, String token) {
        String value = !token.isBlank() ? "Bearer " + token
                : user.isBlank() ? null
                : "Basic " + Base64.getEncoder().encodeToString((user + ":" + password).getBytes(StandardCharsets.UTF_8));
        RestClient client = client();
        return value == null ? client : client.mutate().defaultHeader("Authorization", value).build();
    }

    /** 설정에 token 또는 user·password가 있으면 붙인다. */
    static RestClient authorized(io.incidenthub.connector.Settings settings) {
        return authorized(settings.get("user"), settings.get("password"), settings.get("token"));
    }

    static RestClient client() {
        var factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(Duration.ofSeconds(3));
        factory.setReadTimeout(Duration.ofSeconds(3));
        return RestClient.builder().requestFactory(factory).build();
    }
}
