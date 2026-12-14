package io.incidenthub.analysis;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/** 외부 명령을 시간 제한을 두고 실행한다. 셸을 거치지 않는다. */
final class Commands {

    private Commands() {
    }

    static List<String> run(Duration limit, List<String> command) throws IOException, InterruptedException {
        // 출력이 길어도 멈추지 않도록 파일로 받는다. 표준 에러로 나오는 로그도 함께 받는다.
        Path output = Files.createTempFile("command", ".out");
        try {
            Process process = new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(output.toFile()).start();
            try {
                if (!process.waitFor(limit.toMillis(), TimeUnit.MILLISECONDS)) {
                    throw new IOException("시간 초과");
                }
            } finally {
                process.destroyForcibly();
            }
            List<String> lines = new ArrayList<>(new String(Files.readAllBytes(output), StandardCharsets.UTF_8).lines().toList());
            if (process.exitValue() != 0) {
                throw new IOException(lines.isEmpty() ? "종료코드 " + process.exitValue() : lines.getFirst());
            }
            return lines;
        } finally {
            Files.deleteIfExists(output);
        }
    }
}
