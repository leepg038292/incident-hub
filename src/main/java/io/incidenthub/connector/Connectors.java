package io.incidenthub.connector;

import io.incidenthub.config.HubProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

import jakarta.annotation.PreDestroy;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Function;

/** 등록된 연결 도구 가운데 서비스마다 켜진 것을 골라 동시에 돌린다. 하나가 느리거나 실패해도 나머지는 남는다. */
@Component
public class Connectors {

    public enum State { 켜짐, 꺼짐, 설정_부족, 끔 }

    private static final Logger log = LoggerFactory.getLogger(Connectors.class);

    private final List<Connector> connectors;
    private final Binder binder;
    private final HubProperties properties;
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();

    public Connectors(List<Connector> connectors, Environment environment, HubProperties properties) {
        this.connectors = connectors;
        this.binder = Binder.get(environment);
        this.properties = properties;
        services().forEach(this::report);
        services().forEach(this::reportLeftOut);
    }

    /** 설정에 적힌 서비스 이름. 대상 API 없이 connectors만 적은 서비스도 센다. */
    public List<String> services() {
        var names = new java.util.LinkedHashSet<>(properties.services().keySet());
        names.addAll(binder.bind("hub.services", Bindable.mapOf(String.class, Object.class)).orElse(Map.of()).keySet());
        return List.copyOf(names);
    }

    /** 빌드에서 뺄 수 있는 도구와 그 주소 설정 */
    private static final Map<String, String> OPTIONAL = Map.of("redis", "url", "kafka", "bootstrap-servers",
            "mongodb", "url", "mariadb", "url", "postgres", "url", "mysql", "url");

    /** 설정은 채웠는데 빌드에서 빠진 도구. 조용히 넘어가면 켜진 줄 알게 된다. */
    List<String> leftOut(String service) {
        return OPTIONAL.entrySet().stream()
                .filter(e -> connectors.stream().noneMatch(c -> c.id().equals(e.getKey())))
                .filter(e -> !new Settings(binder, service, e.getKey()).get(e.getValue()).isBlank())
                .map(Map.Entry::getKey).sorted().toList();
    }

    private void reportLeftOut(String service) {
        leftOut(service).forEach(id -> log.warn(
                "설정은 있지만 빌드에서 빠진 연결 도구입니다. service={} connector={} (-Pwithout 없이 다시 빌드하세요)", service, id));
    }

    private void report(String service) {
        Map<State, List<String>> states = new LinkedHashMap<>();
        for (Connector c : connectors) {
            State state = state(service, c);
            states.computeIfAbsent(state, s -> new ArrayList<>()).add(c.category() + "/" + c.id());
            if (state == State.설정_부족) {
                log.warn("연결 도구 설정이 빠져 있습니다. service={} connector={} 빠진 값={}", service, c.id(), missing(service, c));
            }
        }
        log.info("연결 도구 service={} {}", service, states);
    }

    private Settings settings(String service, Connector c) {
        return new Settings(binder, service, c.id());
    }

    private List<String> missing(String service, Connector c) {
        Settings settings = settings(service, c);
        return c.requiredSettings().stream().filter(key -> !settings.has(key)).toList();
    }

    State state(String service, Connector c) {
        Settings settings = settings(service, c);
        if (settings.get("enabled").equalsIgnoreCase("false")
                || listed("hub.services." + service + ".disabled", c.id()) || listed("hub.disabled", c.id())) {
            return State.끔;
        }
        List<String> missing = missing(service, c);
        if (missing.isEmpty()) {
            return State.켜짐;
        }
        return missing.contains(c.requiredSettings().getFirst()) ? State.꺼짐 : State.설정_부족;
    }

    /** 쉼표로 적은 목록(환경 변수 하나로 여러 도구를 끈다) */
    private boolean listed(String property, String id) {
        return binder.bind(property, Bindable.listOf(String.class)).orElse(List.of()).stream()
                .anyMatch(name -> name.strip().equalsIgnoreCase(id));
    }

    /** 켜져 있을 때만 설정을 준다. 글이 아니라 도구를 직접 만드는 곳(git, 로그 파일)에서 쓴다. */
    public Optional<Settings> active(String service, String id) {
        return connectors.stream().filter(c -> c.id().equals(id) && state(service, c) == State.켜짐)
                .findFirst().map(c -> settings(service, c));
    }

    /** 출처 이름 → 글. 순서는 도구의 순서를 따른다. */
    public Map<String, String> onAlert(String service) {
        return collect(service, c -> c.onAlert(service, settings(service, c)));
    }

    public Map<String, String> onAnalysis(String service, Instant alertAt) {
        return collect(service, c -> c.onAnalysis(service, settings(service, c), alertAt));
    }

    private Map<String, String> collect(String service, Function<Connector, String> read) {
        long start = System.nanoTime();
        Map<Connector, Future<String>> running = new LinkedHashMap<>();
        connectors.stream().filter(c -> c.source() != null && state(service, c) == State.켜짐)
                .forEach(c -> running.put(c, executor.submit(() -> read.apply(c))));
        Map<String, String> found = new LinkedHashMap<>();
        running.forEach((c, future) -> {
            String text;
            try {
                long left = c.timeout().toNanos() - (System.nanoTime() - start);
                text = future.get(Math.max(0, left), TimeUnit.NANOSECONDS);
            } catch (TimeoutException e) {
                future.cancel(true);
                text = failed(service, c, "시간 초과");
            } catch (ExecutionException e) {
                text = failed(service, c, e.getCause().getClass().getSimpleName());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                text = failed(service, c, "중단됨");
            }
            if (text != null && !text.isEmpty()) {
                // 같은 출처를 쓰는 도구가 둘이면 이어 붙인다.
                found.merge(c.source(), text, String::concat);
            }
        });
        return found;
    }

    private String failed(String service, Connector c, String why) {
        log.warn("연결 도구를 읽지 못했습니다. service={} connector={} {}", service, c.id(), why);
        return "[" + c.id() + "] 확인 불가 (" + why + ")\n";
    }

    /** 근거 글을 만드는 도구들의 출처 이름. AI가 인용할 수 있는 이름의 목록이 된다. */
    public List<String> sources() {
        return connectors.stream().map(Connector::source).filter(s -> s != null).distinct().toList();
    }

    public int maxLength(String source) {
        return connectors.stream().filter(c -> source.equals(c.source())).mapToInt(Connector::maxLength).sum();
    }

    public void tick() {
        services().forEach(service -> connectors.stream()
                .filter(c -> state(service, c) == State.켜짐)
                .forEach(c -> {
                    try {
                        c.tick(service, settings(service, c));
                    } catch (RuntimeException e) {
                        log.debug("연결 도구 tick 실패. service={} connector={} {}", service, c.id(), e.getMessage());
                    }
                }));
    }

    @PreDestroy
    void stop() {
        executor.shutdownNow();
    }
}
