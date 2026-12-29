package io.agentpoc;

import io.agentpoc.domain.Contracts.*;
import io.agentpoc.graph.GraphService;
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.JsonNode;
import java.io.IOException;
import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.util.Map;
import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(webEnvironment=SpringBootTest.WebEnvironment.RANDOM_PORT)
class EmbabelPlannerIntegrationTest {
    private static final EmbeddedPostgres PG=start();
    private static EmbeddedPostgres start(){try{return EmbeddedPostgres.builder().setServerConfig("unix_socket_directories","").start();}catch(IOException e){throw new ExceptionInInitializerError(e);}}
    @DynamicPropertySource static void configure(DynamicPropertyRegistry r){
        r.add("spring.datasource.url",()->PG.getJdbcUrl("postgres","postgres"));r.add("spring.datasource.username",()->"postgres");
        r.add("spring.datasource.password",()->"");r.add("poc.caller-token",()->"embabel-caller");r.add("poc.other-token",()->"embabel-other");
        r.add("poc.worker-token",()->"embabel-worker");r.add("poc.worker-gateway.required",()->false);r.add("poc.denied-token",()->"embabel-denied");r.add("poc.openai.enabled",()->false);
    }
    @AfterAll static void close()throws IOException{PG.close();}
    @Autowired ObjectMapper json;@Autowired JdbcTemplate db;@LocalServerPort int port;
    private final HttpClient http=HttpClient.newHttpClient();
    record Result(int code,JsonNode body){}
    private Result call(String method,String path,String token,Object body)throws Exception{
        var b=HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+port+path)).timeout(Duration.ofSeconds(20)).header("Authorization","Bearer "+token);
        if(body!=null)b.header("Content-Type","application/json");
        var r=http.send(b.method(method,body==null?HttpRequest.BodyPublishers.noBody():HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body))).build(),HttpResponse.BodyHandlers.ofString());
        return new Result(r.statusCode(),r.body().isBlank()?null:json.readTree(r.body()));
    }
    @Test void actualEmbabelProposalGoesThroughSameDurableGraphAndWorker()throws Exception{
        var p=call("POST","/v1/plans:propose","embabel-caller",Map.of("goalId","goal.prepared","inputArtifactRef","artifact://sample@v1","plannerKind","EMBABEL_GOAP"));
        assertThat(p.code()).withFailMessage(p.body().toString()).isEqualTo(201);
        assertThat(p.body().path("plannerKind").asText()).isEqualTo("EMBABEL_GOAP");
        assertThat(p.body().path("proposal").path("totalCost").asInt()).isEqualTo(1);
        assertThat(db.queryForObject("SELECT count(*) FROM cp_task",Long.class)).isZero();
        String plan=p.body().path("planId").asText();
        var a=call("POST","/v1/task-graphs:admit-plan","embabel-caller",Map.of("planId",plan,"submissionKey","embabel-graph"));
        assertThat(a.code()).withFailMessage(a.body().toString()).isEqualTo(201);
        String root=a.body().path("graph").path("rootTaskId").asText();
        var lease=call("POST","/v1/worker-leases:acquire?profile=graph-v1","embabel-worker",null);
        assertThat(lease.code()).isEqualTo(200);
        Lease l=json.treeToValue(lease.body(),Lease.class);
        assertThat(l.capabilityId()).isEqualTo(GraphService.PREPARE);
        var done=call("POST","/v1/executions/"+l.attemptId()+"/events","embabel-worker",
            new Completion("embabel-proof",l.leaseEpoch(),1,GraphService.expected(l.capabilityId(),l.inputArtifactRef(),l.graphWork()),null));
        assertThat(done.code()).isEqualTo(200);
        assertThat(call("GET","/v1/tasks/"+root,"embabel-caller",null).body().path("status").asText()).isEqualTo("COMPLETED");
        assertThat(db.queryForObject("SELECT count(*) FROM cp_inbox",Long.class)).isEqualTo(1);
        assertThat(db.queryForObject("SELECT planner_kind FROM cp_plan_proposal",String.class)).isEqualTo("EMBABEL_GOAP");
    }
}
