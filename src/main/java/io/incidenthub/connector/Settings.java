package io.incidenthub.connector;

import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;

import java.util.Optional;

/** 한 서비스의 한 연결 도구에 적은 설정. 도구마다 필요한 모양이 달라 이름으로 꺼낸다. */
public final class Settings {

    private final Binder binder;
    private final String prefix;

    Settings(Binder binder, String service, String connector) {
        this.binder = binder;
        this.prefix = "hub.services." + service + ".connectors." + connector + ".";
    }

    /** 없으면 빈 글 */
    public String get(String key) {
        return bind(key, Bindable.of(String.class)).orElse("");
    }

    /** 값이 채워져 있는지. http의 urls나 command의 commands처럼 묶음으로 적는 설정도 있다. */
    public boolean has(String key) {
        return !get(key).isBlank()
                || !bind(key, Bindable.mapOf(String.class, Object.class)).map(java.util.Map::isEmpty).orElse(true);
    }

    /** 서비스와 상관없는 hub.&lt;key&gt; 값. 서비스에 적지 않았을 때의 기본값에 쓴다. */
    public <T> Optional<T> global(String key, Bindable<T> type) {
        return Optional.ofNullable(binder.bind("hub." + key, type).orElse(null));
    }

    public <T> Optional<T> bind(String key, Bindable<T> type) {
        return Optional.ofNullable(binder.bind(prefix + key, type).orElse(null));
    }
}
