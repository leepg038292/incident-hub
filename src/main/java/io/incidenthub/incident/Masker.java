package io.incidenthub.incident;

import java.util.regex.Pattern;

/** 저장과 Slack 전송 전에 이메일과 토큰처럼 보이는 값을 가린다. */
public final class Masker {

    private static final Pattern EMAIL = Pattern.compile("[\\w.+-]+@[\\w-]+(\\.[\\w-]+)+");
    private static final Pattern BEARER = Pattern.compile("(?i)bearer\\s+[\\w.~+/=-]+");
    private static final Pattern SECRET = Pattern.compile("(?i)(password|secret|token|api[_-]?key)\\s*[=:]\\s*\\S+");
    private static final Pattern JWT = Pattern.compile("eyJ[\\w-]+\\.[\\w-]+\\.[\\w-]+");

    static String mask(String text) {
        return mask(text, 4000);
    }

    public static String mask(String text, int max) {
        if (text == null) {
            return null;
        }
        String out = EMAIL.matcher(text).replaceAll("[email]");
        out = BEARER.matcher(out).replaceAll("Bearer [masked]");
        out = JWT.matcher(out).replaceAll("[masked]");
        out = QUOTED_SECRET.matcher(out).replaceAll("$1\"[masked]\"");
        out = SECRET.matcher(out).replaceAll("$1=[masked]");
        return out.length() > max ? out.substring(0, max) : out;
    }

    /** JSON처럼 이름이 따옴표 안에 있는 값: "password":"…", "accessToken": "…" */
    private static final Pattern QUOTED_SECRET = Pattern.compile(
            "(?i)(\"[\\w-]*(?:password|secret|token|api[_-]?key)\"\\s*:\\s*)\"(?:[^\"\\\\]|\\\\.)*\"");

    private Masker() {
    }
}
