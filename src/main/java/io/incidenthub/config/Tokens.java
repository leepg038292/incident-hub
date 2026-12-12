package io.incidenthub.config;

import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

public final class Tokens {

    private Tokens() {
    }

    /** 토큰이 설정되지 않았으면 모두 거절한다. */
    public static void requireBearer(String header, String expected) {
        if (expected == null || expected.isBlank() || header == null
                || !matches(header, "Bearer " + expected)) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
        }
    }

    public static boolean matches(String actual, String expected) {
        return MessageDigest.isEqual(actual.getBytes(StandardCharsets.UTF_8),
                expected.getBytes(StandardCharsets.UTF_8));
    }
}
