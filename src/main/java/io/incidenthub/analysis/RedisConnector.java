package io.incidenthub.analysis;

import io.incidenthub.connector.Connector;
import io.incidenthub.connector.Settings;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import redis.clients.jedis.Jedis;
import redis.clients.jedis.exceptions.JedisException;
import redis.clients.jedis.resps.Slowlog;

import java.net.URI;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Redis의 지금 상태. INFO와 SLOWLOG만 읽고 키의 값은 읽지 않는다.
 * 설정: url (redis://[:비밀번호@]호스트:포트)
 */
@Component
// 빌드에서 라이브러리를 빼면 등록하지 않는다.
@ConditionalOnClass(name = "redis.clients.jedis.Jedis")
@Order(6)
class RedisConnector implements Connector {

    private static final int TIMEOUT_MS = 3000;
    private static final long RECENT_SECONDS = 900;
    /** 키의 숫자와 긴 글자 조각은 사용자 번호나 토큰일 수 있다. */
    private static final Pattern ID_PART = Pattern.compile("\\d+|[A-Za-z0-9_\\-.]{24,}");

    @Override
    public String id() {
        return "redis";
    }

    @Override
    public String category() {
        return "캐시";
    }

    @Override
    public List<String> requiredSettings() {
        return List.of("url");
    }

    @Override
    public String source() {
        return "cache";
    }

    @Override
    public int maxLength() {
        return 2000;
    }

    @Override
    public String onAlert(String service, Settings settings) {
        String header = "[Redis 상태: 알림 직후 한 번 조회]\n";
        try (Jedis redis = new Jedis(URI.create(settings.get("url")), TIMEOUT_MS)) {
            // 주소에 넣지 않고 따로 적을 수 있다. 특수문자가 있는 비밀번호는 이쪽이 편하다.
            if (!settings.get("password").isBlank()) {
                if (settings.get("user").isBlank()) {
                    redis.auth(settings.get("password"));
                } else {
                    redis.auth(settings.get("user"), settings.get("password"));
                }
            }
            return header + describe(parse(redis.info())) + slow(redis.slowlogGet(32), Instant.now());
        } catch (JedisException | IllegalArgumentException e) {
            LoggerFactory.getLogger(RedisConnector.class).warn("Redis를 읽지 못했습니다. {}", e.getMessage());
            return header + "확인 불가 (" + e.getClass().getSimpleName() + ")\n";
        }
    }

    static Map<String, String> parse(String info) {
        Map<String, String> values = new HashMap<>();
        info.lines().forEach(line -> {
            int colon = line.indexOf(':');
            if (colon > 0 && !line.startsWith("#")) {
                values.put(line.substring(0, colon), line.substring(colon + 1).strip());
            }
        });
        return values;
    }

    static String describe(Map<String, String> info) {
        StringBuilder out = new StringBuilder();
        String max = info.getOrDefault("maxmemory", "0");
        line(out, "메모리 사용", info.get("used_memory_human"));
        line(out, "메모리 한도", max.equals("0") ? "설정 없음" : info.get("maxmemory_human"));
        line(out, "한도를 넘었을 때 정책", info.get("maxmemory_policy"));
        line(out, "접속 수", info.get("connected_clients"));
        line(out, "명령을 기다리며 멈춘 접속 수", info.get("blocked_clients"));
        // 아래 셋은 Redis를 켠 뒤로 쌓인 값이다.
        line(out, "켠 뒤로 거절한 접속 수", info.get("rejected_connections"));
        line(out, "켠 뒤로 메모리 때문에 지운 키 수", info.get("evicted_keys"));
        line(out, "켠 뒤로 조회 성공/실패 수", info.containsKey("keyspace_hits")
                ? info.get("keyspace_hits") + "/" + info.get("keyspace_misses") : null);
        line(out, "디스크 저장 마지막 결과", info.get("rdb_last_bgsave_status"));
        line(out, "역할", info.get("role"));
        line(out, "원본 서버와의 연결", info.get("master_link_status"));
        return out.toString();
    }

    private static void line(StringBuilder out, String name, String value) {
        out.append(name).append(": ").append(value == null ? "값 없음" : value).append('\n');
    }

    /** 최근 15분의 느린 명령. 인자는 값일 수 있으므로 명령과 첫 키의 모양만 남긴다. */
    static String slow(List<Slowlog> entries, Instant now) {
        StringBuilder out = new StringBuilder();
        entries.stream().filter(e -> e.getTimeStamp() >= now.getEpochSecond() - RECENT_SECONDS).limit(10)
                .forEach(e -> out.append("느린 명령: ").append(command(e.getArgs()))
                        .append(" (").append(e.getExecutionTime() / 1000).append("ms)\n"));
        return out.isEmpty() ? "최근 15분에 기록된 느린 명령 없음\n" : out.toString();
    }

    static String command(List<String> args) {
        if (args.isEmpty()) {
            return "(알 수 없음)";
        }
        String name = args.getFirst().toUpperCase();
        // 키가 아닌 인자를 받는 명령은 이름만 남긴다.
        if (args.size() < 2 || List.of("AUTH", "HELLO", "CONFIG", "EVAL", "EVALSHA", "ACL").contains(name)) {
            return name;
        }
        String key = ID_PART.matcher(args.get(1)).replaceAll("*");
        return name + " " + (key.length() > 80 ? key.substring(0, 80) : key);
    }
}
