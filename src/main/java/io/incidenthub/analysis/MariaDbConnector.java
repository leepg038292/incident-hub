package io.incidenthub.analysis;

import io.incidenthub.connector.Connector;
import io.incidenthub.connector.Settings;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.List;

/** 알림 직후의 잠금 상태와, 평소에 주기적으로 본 잠금 대기 */
@Component
// 빌드에서 라이브러리를 빼면 등록하지 않는다.
@ConditionalOnClass(name = "org.mariadb.jdbc.Driver")
@Order(2)
class MariaDbConnector implements Connector {

    private final DbHistory history = new DbHistory();
    private final QueryRate rate = new QueryRate();

    @Override
    public String id() {
        return "mariadb";
    }

    @Override
    public String category() {
        return "DB";
    }

    @Override
    public List<String> requiredSettings() {
        // 계정은 주소에 적을 수도 있고, 저장해 둔 결과(file:)를 읽을 때는 없다.
        return List.of("url");
    }

    @Override
    public String source() {
        return "db";
    }

    @Override
    public int maxLength() {
        return 3400;
    }

    @Override
    public String onAlert(String service, Settings settings) {
        return DbState.describe(settings.get("url"), settings.get("user"), settings.get("password"))
                + history.describe(service, Instant.now())
                + rate.describe(service, Instant.now());
    }

    @Override
    public void tick(String service, Settings settings) {
        String url = settings.get("url");
        // 저장해 둔 결과를 읽는 경우에는 주기적으로 볼 DB가 없다.
        if (!url.startsWith("file:")) {
            history.observe(service, url, settings.get("user"), settings.get("password"));
            rate.observe(service, url, settings.get("user"), settings.get("password"));
        }
    }
}
