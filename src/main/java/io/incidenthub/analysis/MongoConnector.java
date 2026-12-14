package io.incidenthub.analysis;

import io.incidenthub.connector.Settings;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import com.mongodb.ConnectionString;
import com.mongodb.MongoClientSettings;
import com.mongodb.MongoCredential;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import org.bson.Document;
import java.util.concurrent.TimeUnit;
import java.util.List;

@Component
// 빌드에서 라이브러리를 빼면 등록하지 않는다.
@ConditionalOnClass(name = "com.mongodb.client.MongoClient")
@Order(34)
class MongoConnector extends Probe {

    @Override
    public String id() {
        return "mongodb";
    }

    @Override
    public List<String> requiredSettings() {
        return List.of("url");
    }

    @Override
    public String source() {
        return "db";
    }

    @Override
    public String category() {
        return "DB";
    }

    @Override
    String title() {
        return "MongoDB 상태";
    }

    /** 문서 내용과 조회 조건은 읽지 않는다. 접속 수, 메모리, 오래 도는 작업의 종류만 본다. */
    @Override
    String read(Settings settings) {
        var options = MongoClientSettings.builder().applyConnectionString(new ConnectionString(settings.get("url")))
                .applyToClusterSettings(c -> c.serverSelectionTimeout(3, TimeUnit.SECONDS));
        if (!settings.get("user").isBlank()) {
            options.credential(MongoCredential.createCredential(settings.get("user"), orDefault(settings, "auth-database", "admin"),
                    settings.get("password").toCharArray()));
        }
        try (MongoClient client = MongoClients.create(options.build())) {
            var admin = client.getDatabase("admin");
            Document status = admin.runCommand(new Document("serverStatus", 1));
            StringBuilder out = new StringBuilder()
                    .append("접속: ").append(status.get("connections", Document.class).toJson()).append('\n')
                    .append("메모리: ").append(status.get("mem", Document.class).toJson()).append('\n')
                    .append("잠금 대기열: ").append(status.getEmbedded(List.of("globalLock", "currentQueue"), Document.class).toJson())
                    .append('\n');
            Document running = admin.runCommand(new Document("currentOp", 1).append("secs_running", new Document("$gt", 5)));
            running.getList("inprog", Document.class).stream().limit(5).forEach(op -> out.append("5초 넘게 도는 작업: ")
                    .append(op.getString("op")).append(' ').append(op.getString("ns")).append(' ').append(op.get("secs_running"))
                    .append("초, 잠금 대기=").append(op.get("waitingForLock")).append('\n'));
            return out.toString();
        }
    }
}
