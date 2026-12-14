package io.incidenthub.analysis;

import io.incidenthub.connector.Settings;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import javax.net.ssl.HttpsURLConnection;
import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.time.Instant;
import java.util.List;

@Component
@Order(21)
class HealthCheckConnector extends Probe {

    @Override
    public String id() {
        return "healthcheck";
    }

    @Override
    public List<String> requiredSettings() {
        return List.of("targets");
    }

    @Override
    public String source() {
        return "network";
    }

    @Override
    public String category() {
        return "네트워크";
    }

    @Override
    String title() {
        return "연결 확인";
    }

    @Override
    public Duration timeout() {
        return Duration.ofSeconds(20);
    }

    @Override
    String read(Settings settings) {
        StringBuilder out = new StringBuilder();
        for (String target : settings.get("targets").split(",")) {
            out.append(check(target.strip())).append('\n');
        }
        return out.toString();
    }

    /** tcp://호스트:포트 는 접속만, http(s) 는 응답 코드와 시간을, https 는 인증서 만료일까지 본다. */
    static String check(String target) {
        long start = System.nanoTime();
        try {
            URI uri = URI.create(target);
            String name = uri.getScheme() + "://" + uri.getHost() + (uri.getPort() < 0 ? "" : ":" + uri.getPort())
                    + (uri.getPath() == null ? "" : uri.getPath());
            if (uri.getScheme().equals("tcp")) {
                try (Socket socket = new Socket()) {
                    socket.connect(new InetSocketAddress(uri.getHost(), uri.getPort()), 3000);
                }
                return name + ": 접속됨 (" + ms(start) + ")";
            }
            HttpURLConnection http = (HttpURLConnection) uri.toURL().openConnection();
            http.setConnectTimeout(3000);
            http.setReadTimeout(3000);
            try {
                String result = name + ": HTTP " + http.getResponseCode() + " (" + ms(start) + ")";
                if (http instanceof HttpsURLConnection secure
                        && secure.getServerCertificates()[0] instanceof X509Certificate certificate) {
                    long days = Duration.between(Instant.now(), certificate.getNotAfter().toInstant()).toDays();
                    result += ", 인증서 만료까지 " + days + "일";
                }
                return result;
            } finally {
                http.disconnect();
            }
        } catch (IOException | RuntimeException e) {
            // 주소에 든 비밀번호가 예외 글에 섞일 수 있어 종류만 남긴다.
            return target.replaceAll("//[^/@]*@", "//") + ": 실패 (" + e.getClass().getSimpleName() + ", " + ms(start) + ")";
        }
    }

    private static String ms(long start) {
        return (System.nanoTime() - start) / 1_000_000 + "ms";
    }
}
