package io.agentpoc;

import com.jayway.jsonpath.JsonPath;
import io.agentpoc.domain.Contracts.*;
import io.agentpoc.graph.GraphService;
import io.agentpoc.worker.*;
import io.agentpoc.worker.WorkerGateway.*;
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.util.Map;
import static org.assertj.core.api.Assertions.assertThat;

class AgentScopeHarnessIntegrationTest {
    static final String W1="fixture-local", W3="fixture-harness", CALLER="fixture-agent", BASE="/v1/worker-gateway/registrations";
    private final HttpClient http=HttpClient.newHttpClient();
    record Resp(int status,String body){String field(String path){return JsonPath.read(body,path).toString();}}
    private Resp call(ConfigurableApplicationContext ctx,String method,String path,String token,Object body)throws Exception{
        String port=ctx.getEnvironment().getRequiredProperty("local.server.port");
        var req=HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+port+path)).timeout(Duration.ofSeconds(30)).header("Authorization","Bearer "+token)
            .header("Content-Type","application/json").method(method,body==null?HttpRequest.BodyPublishers.noBody():
                HttpRequest.BodyPublishers.ofString(ctx.getBean(ObjectMapper.class).writeValueAsString(body)));
        var response=http.send(req.build(),HttpResponse.BodyHandlers.ofString());return new Resp(response.statusCode(),response.body());
    }
    private <T>T read(ConfigurableApplicationContext ctx,Resp r,Class<T> type)throws Exception{
        assertThat(r.status()).withFailMessage(r.body()).isEqualTo(200);return ctx.getBean(ObjectMapper.class).readValue(r.body(),type);
    }
    @Test void actualAgentScopeHarnessRebuildsSameManagedGraphNodeAndCompletesRoot()throws Exception{
        try(var pg=EmbeddedPostgres.builder().setServerConfig("unix_socket_directories","").start();
            var ctx=SpringApplication.run(ControlPlaneApplication.class,
                "--server.port=0","--spring.datasource.url="+pg.getJdbcUrl("postgres","postgres"),
                "--spring.datasource.username=postgres","--spring.datasource.password=",
                "--poc.caller-token="+CALLER,"--poc.other-token=fixture-other","--poc.denied-token=fixture-denied",
                "--poc.worker-token="+W1,"--poc.worker-harness-token="+W3,"--poc.worker-gateway.required=true","--poc.openai.enabled=false")){
            var proposal=call(ctx,"POST","/v1/plans:propose",CALLER,Map.of("goalId","goal.prepared","inputArtifactRef","artifact://sample@v1"));
            assertThat(proposal.status()).isEqualTo(201);
            var graph=call(ctx,"POST","/v1/task-graphs:admit-plan",CALLER,Map.of("planId",proposal.field("$.planId"),"submissionKey","harness-rebind"));
            assertThat(graph.status()).isEqualTo(201);String root=graph.field("$.graph.rootTaskId");
            var direct=read(ctx,call(ctx,"POST",BASE,W1,new Register("tool",WorkerGateway.DIRECT,WorkerGateway.VERSION)),Registration.class);
            var harness=read(ctx,call(ctx,"POST",BASE,W3,new Register("harness",WorkerGateway.HARNESS,WorkerGateway.HARNESS_VERSION)),Registration.class);
            var old=read(ctx,call(ctx,"POST",BASE+"/"+direct.registrationId()+"/leases:acquire",W1,new Claim("first",WorkerGateway.LOCAL_GRAPH)),ManagedLease.class);
            assertThat(old.lease().capabilityId()).isEqualTo(GraphService.PREPARE);
            Completion previous=new InProcessToolRuntime().execute(old);
            var db=ctx.getBean(JdbcTemplate.class);
            db.update("UPDATE cp_attempt SET expires_at=clock_timestamp()-interval '1 second' WHERE attempt_id=?",old.lease().attemptId());
            var replacement=read(ctx,call(ctx,"POST",BASE+"/"+harness.registrationId()+"/leases:reclaim",W3,
                new Reclaim("rebuild",old.lease().attemptId(),old.lease().leaseEpoch())),ManagedLease.class);
            assertThat(replacement.binding().sessionId()).isEqualTo(old.binding().sessionId());
            assertThat(replacement.binding().workspaceId()).isEqualTo(old.binding().workspaceId());
            assertThat(replacement.lease().controlTaskId()).isEqualTo(old.lease().controlTaskId());
            assertThat(replacement.lease().leaseEpoch()).isEqualTo(2);
            AgentScopeHarnessRuntime runtime=new AgentScopeHarnessRuntime();
            var evidence=runtime.runWithEvidence(replacement);
            assertThat(evidence.modelCalls()).isEqualTo(2);assertThat(evidence.toolCalls()).isEqualTo(1);
            assertThat(evidence.sessionId()).isEqualTo(replacement.binding().sessionId());
            assertThat(evidence.result()).isEqualTo(previous.result());
            var done=new Completion("runtime-"+replacement.lease().attemptId(),replacement.lease().leaseEpoch(),1,evidence.result(),null);
            assertThat(call(ctx,"POST",BASE+"/"+direct.registrationId()+"/leases/"+old.lease().attemptId()+"/events",W1,previous).status()).isEqualTo(409);
            assertThat(call(ctx,"POST",BASE+"/"+harness.registrationId()+"/leases/"+replacement.lease().attemptId()+"/events",W3,done).status()).isEqualTo(200);
            assertThat(call(ctx,"GET","/v1/tasks/"+root,CALLER,null).field("$.status")).isEqualTo("COMPLETED");
            assertThat(db.queryForObject("SELECT count(*) FROM cp_attempt",Long.class)).isEqualTo(2);
            assertThat(db.queryForObject("SELECT count(*) FROM cp_runtime_session",Long.class)).isEqualTo(1);
            assertThat(db.queryForObject("SELECT count(*) FROM cp_workspace",Long.class)).isEqualTo(1);
            assertThat(db.queryForObject("SELECT count(*) FROM cp_inbox",Long.class)).isEqualTo(1);
        }
    }
}
