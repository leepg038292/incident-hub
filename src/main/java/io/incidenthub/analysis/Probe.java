package io.incidenthub.analysis;

import io.incidenthub.connector.Connector;
import io.incidenthub.connector.Settings;
import org.slf4j.LoggerFactory;

/** 알림 직후 한 번 읽어 글로 만드는 도구의 공통 부분. 실패하면 정상이 아니라 "확인 불가"다. */
abstract class Probe implements Connector {

    /** 근거 글의 제목 */
    abstract String title();

    abstract String read(Settings settings) throws Exception;

    @Override
    public String onAlert(String service, Settings settings) {
        String header = "[" + title() + ": 알림 직후 한 번 조회]\n";
        try {
            return header + read(settings);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return header + "확인 불가 (중단됨)\n";
        } catch (Exception e) {
            LoggerFactory.getLogger(getClass()).warn("{}를 읽지 못했습니다. {}", id(), e.getMessage());
            return header + "확인 불가 (" + e.getClass().getSimpleName() + ")\n";
        }
    }

    static String cut(String text, int max) {
        String line = text.replaceAll("\\s+", " ").strip();
        return line.length() > max ? line.substring(0, max) + "…" : line;
    }

    static String orDefault(Settings settings, String key, String fallback) {
        String value = settings.get(key);
        return value.isBlank() ? fallback : value;
    }
}
