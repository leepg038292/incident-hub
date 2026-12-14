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

    public <T> Optional<T> bind(String key, Bindable<T> type) {
        return Optional.ofNullable(binder.bind(prefix + key, type).orElse(null));
    }
}
