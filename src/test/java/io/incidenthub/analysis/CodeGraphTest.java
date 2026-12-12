package io.incidenthub.analysis;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class CodeGraphTest {

    @Test
    void 호출과_이벤트와_스케줄을_잇고_지울_때_남는_테이블을_보여준다() {
        Map<String, String> sources = new LinkedHashMap<>();
        sources.put("Job.java", "@Entity @Table(name=\"jobs\") class Job {}");
        sources.put("Group.java", "@Entity @Table(name=\"groups\") class Group {}");
        sources.put("JobRepository.java", "interface JobRepository extends JpaRepository<Job, Long> {}");
        sources.put("GroupRepository.java", "interface GroupRepository extends JpaRepository<Group, Long> {}");
        sources.put("Worker.java", "interface Worker { void run(Long id); }");
        sources.put("WorkerImpl.java", """
                class WorkerImpl implements Worker {
                    private JobRepository jobs;
                    private GroupRepository groups;
                    public void run(Long id) { jobs.findById(id); groups.findById(id); }
                }""");
        sources.put("Sweep.java", """
                class Sweep {
                    private Worker worker;
                    @Scheduled void sweep() { worker.run(1L); }
                }""");
        sources.put("Listener.java", """
                class Listener {
                    private Worker worker;
                    @EventListener void on(Done done) { worker.run(1L); }
                }""");
        sources.put("Api.java", """
                class Api {
                    private ApplicationEventPublisher events;
                    private GroupRepository groups;
                    @PostMapping void done() { events.publishEvent(new Done()); }
                    @DeleteMapping void remove(Long id) { groups.deleteById(id); }
                }""");
        CodeGraph graph = CodeGraph.of(sources);

        String around = graph.around(List.of("WorkerImpl.run"));

        assertThat(around).contains("WorkerImpl.run ← Sweep.sweep [스케줄]");
        assertThat(around).contains("Listener.on [이벤트] ← Api.done [HTTP]");
        assertThat(around).contains("[지우는 곳] Api.remove [HTTP] 는 groups 를 지움. 이 경로의 테이블 중 지우지 않는 것: jobs");
        assertThat(graph.table("jobs")).contains("읽기: WorkerImpl.run");
    }
}
