package io.incidenthub.analysis;

import io.incidenthub.connector.Settings;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;
import java.util.List;

@Component
@Order(31)
class GitHubConnector extends Probe {

    @Override
    public String id() {
        return "github";
    }

    @Override
    public List<String> requiredSettings() {
        return List.of("repo");
    }

    @Override
    public String source() {
        return "deploy";
    }

    @Override
    public String category() {
        return "배포·변경";
    }

    @Override
    String title() {
        return "GitHub 배포와 커밋";
    }

    @Override
    String read(Settings settings) {
        String base = orDefault(settings, "url", "https://api.github.com") + "/repos/" + settings.get("repo");
        var client = Http.authorized("", "", settings.get("token"));
        StringBuilder out = new StringBuilder("최근 커밋:\n");
        JsonMapper.shared().readTree(client.get().uri(base + "/commits?per_page=10").retrieve().body(String.class)).forEach(c -> out
                .append(c.path("commit").path("committer").path("date").asString("")).append(' ')
                .append(cut(c.path("sha").asString(""), 8)).append(' ')
                .append(cut(c.path("commit").path("message").asString("").split("\n")[0], 100)).append('\n'));
        out.append("최근 배포 기록(Deployments):\n");
        var deployments = JsonMapper.shared().readTree(client.get().uri(base + "/deployments?per_page=5").retrieve().body(String.class));
        deployments.forEach(d -> out.append(d.path("created_at").asString("")).append(' ').append(d.path("environment").asString(""))
                .append(' ').append(d.path("sha").asString("")).append('\n'));
        if (deployments.isEmpty()) {
            out.append("없음\n");
        }
        out.append("최근 워크플로 실행:\n");
        JsonMapper.shared().readTree(client.get().uri(base + "/actions/runs?per_page=5").retrieve().body(String.class))
                .path("workflow_runs").forEach(r -> out.append(r.path("created_at").asString("")).append(' ')
                        .append(r.path("name").asString("")).append(' ').append(r.path("conclusion").asString("진행 중")).append('\n'));
        return out.toString();
    }
}
