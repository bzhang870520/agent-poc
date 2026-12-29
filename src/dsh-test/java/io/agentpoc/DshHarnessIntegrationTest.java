package io.agentpoc;

import com.jayway.jsonpath.JsonPath;
import io.agentpoc.domain.Contracts.Completion;
import io.agentpoc.graph.GraphService;
import io.agentpoc.worker.AgentScopeCheckpointRuntime;
import io.agentpoc.worker.CheckpointContract;
import io.agentpoc.worker.CheckpointContract.*;
import io.agentpoc.worker.DshHarnessRuntime;
import io.agentpoc.worker.WorkerGateway;
import io.agentpoc.worker.WorkerGateway.*;
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.http.*;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import static org.assertj.core.api.Assertions.assertThat;

class DshHarnessIntegrationTest {
    static final String JAVA_WORKER="fixture-java-harness", DSH_WORKER="fixture-dsh-harness", CALLER="fixture-agent",
        BASE="/v1/worker-gateway/registrations";
    private final HttpClient http=HttpClient.newHttpClient();
    record Resp(int status,String body){String field(String path){return JsonPath.read(body,path).toString();}}
    private Resp call(ConfigurableApplicationContext ctx,String method,String path,String token,Object body)throws Exception{
        String port=ctx.getEnvironment().getRequiredProperty("local.server.port");
        var request=HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+port+path)).timeout(Duration.ofSeconds(30))
            .header("Authorization","Bearer "+token).header("Content-Type","application/json")
            .method(method,body==null?HttpRequest.BodyPublishers.noBody():HttpRequest.BodyPublishers.ofString(ctx.getBean(ObjectMapper.class).writeValueAsString(body)));
        var response=http.send(request.build(),HttpResponse.BodyHandlers.ofString());return new Resp(response.statusCode(),response.body());
    }
    private <T>T read(ConfigurableApplicationContext ctx,Resp r,Class<T> type)throws Exception{
        assertThat(r.status()).withFailMessage(r.body()).isEqualTo(200);return ctx.getBean(ObjectMapper.class).readValue(r.body(),type);
    }
    @Test void actualAgentScopeAndDshRebuildSameGraphTaskWithSameTypedToolResult()throws Exception{
        String node=System.getProperty("poc.dsh.node");
        assertThat(node).withFailMessage("Set -Dpoc.dsh.node to the verified Node executable and npm ci --ignore-scripts in dsh-worker").isNotBlank();
        Path workerDir=Path.of(System.getProperty("poc.dsh.workerDir","dsh-worker"));
        try(var pg=EmbeddedPostgres.builder().setServerConfig("unix_socket_directories","").start();
            var ctx=SpringApplication.run(ControlPlaneApplication.class,
                "--server.port=0","--spring.datasource.url="+pg.getJdbcUrl("postgres","postgres"),
                "--spring.datasource.username=postgres","--spring.datasource.password=",
                "--poc.caller-token="+CALLER,"--poc.other-token=fixture-other","--poc.denied-token=fixture-denied",
                "--poc.worker-token=fixture-direct","--poc.worker-harness-token="+JAVA_WORKER,"--poc.worker-dsh-token="+DSH_WORKER,
                "--poc.worker-gateway.required=true","--poc.openai.enabled=false")){
            var proposal=call(ctx,"POST","/v1/plans:propose",CALLER,Map.of("goalId","goal.prepared","inputArtifactRef","artifact://sample@v1"));
            assertThat(proposal.status()).isEqualTo(201);
            var graph=call(ctx,"POST","/v1/task-graphs:admit-plan",CALLER,Map.of("planId",proposal.field("$.planId"),"submissionKey","m11-cross-runtime"));
            assertThat(graph.status()).isEqualTo(201);String root=graph.field("$.graph.rootTaskId");
            var javaReg=read(ctx,call(ctx,"POST",BASE,JAVA_WORKER,new Register("java-harness",WorkerGateway.HARNESS,WorkerGateway.HARNESS_VERSION)),Registration.class);
            var dshReg=read(ctx,call(ctx,"POST",BASE,DSH_WORKER,new Register("dsh-harness",WorkerGateway.DSH,WorkerGateway.DSH_VERSION)),Registration.class);
            assertThat(dshReg.supportedProfiles()).containsExactly(WorkerGateway.LOCAL_GRAPH);
            assertThat(call(ctx,"POST",BASE+"/"+dshReg.registrationId()+"/leases:acquire",DSH_WORKER,new Claim("remote-denied",WorkerGateway.REMOTE_GRAPH)).status()).isEqualTo(403);
            var original=read(ctx,call(ctx,"POST",BASE+"/"+javaReg.registrationId()+"/leases:acquire",JAVA_WORKER,new Claim("first",WorkerGateway.LOCAL_GRAPH)),ManagedLease.class);
            assertThat(original.lease().capabilityId()).isEqualTo(GraphService.PREPARE);
            var j=new AgentScopeCheckpointRuntime(ctx.getBean(ObjectMapper.class)).checkpoint(original);
            String oldCheckpoint=BASE+"/"+javaReg.registrationId()+"/leases/"+original.lease().attemptId()+"/checkpoint";
            var publication=new Publish(original.lease().leaseEpoch(),original.binding().workspaceRevision(),
                CheckpointContract.FORMAT,j.contentDigest(),j.contentBase64());
            var checkpoint=read(ctx,call(ctx,"POST",oldCheckpoint,JAVA_WORKER,publication),Descriptor.class);
            assertThat(checkpoint.runtimeKind()).isEqualTo(WorkerGateway.HARNESS);
            assertThat(j.modelCalls()).isEqualTo(2);assertThat(j.toolCalls()).isEqualTo(1);
            Completion prior=new Completion("runtime-"+original.lease().attemptId(),original.lease().leaseEpoch(),1,j.result(),null);
            JdbcTemplate db=ctx.getBean(JdbcTemplate.class);
            db.update("UPDATE cp_attempt SET expires_at=clock_timestamp()-interval '1 second' WHERE attempt_id=?",original.lease().attemptId());
            var replacement=read(ctx,call(ctx,"POST",BASE+"/"+dshReg.registrationId()+"/leases:reclaim",DSH_WORKER,
                new Reclaim("cross-runtime-rebuild",original.lease().attemptId(),original.lease().leaseEpoch())),ManagedLease.class);
            assertThat(replacement.binding().runtimeKind()).isEqualTo(WorkerGateway.DSH);
            assertThat(replacement.binding().recoveryMode()).isEqualTo("REBUILD_FROM_IMMUTABLE_INPUT");
            assertThat(replacement.binding().resumeCheckpoint()).isNull();
            // Original registration is still live, but its execution lease has been fenced.
            assertThat(call(ctx,"POST",oldCheckpoint,JAVA_WORKER,publication).status()).isEqualTo(409);
            assertThat(call(ctx,"GET",BASE+"/"+dshReg.registrationId()+"/leases/"+replacement.lease().attemptId()+"/checkpoint?leaseEpoch=2",DSH_WORKER,null).status()).isEqualTo(409);
            assertThat(replacement.binding().sessionId()).isEqualTo(original.binding().sessionId());
            assertThat(replacement.binding().workspaceId()).isEqualTo(original.binding().workspaceId());
            assertThat(replacement.lease().controlTaskId()).isEqualTo(original.lease().controlTaskId());
            assertThat(replacement.lease().graphWork()).isEqualTo(original.lease().graphWork());
            assertThat(replacement.lease().leaseEpoch()).isEqualTo(2);
            var dsh=new DshHarnessRuntime(ctx.getBean(ObjectMapper.class),Path.of(node),workerDir);
            var d=dsh.runWithEvidence(replacement);
            assertThat(d.modelCalls()).isEqualTo(j.modelCalls());assertThat(d.toolCalls()).isEqualTo(j.toolCalls());
            assertThat(d.sessionToolCalls()).isEqualTo(1);assertThat(d.sessionToolResults()).isEqualTo(1);
            assertThat(d.sessionId()).isEqualTo(original.binding().sessionId());assertThat(d.result()).isEqualTo(j.result());
            assertThat(d.turnEndReason()).isEqualTo("completed");
            var done=new Completion("runtime-"+replacement.lease().attemptId(),replacement.lease().leaseEpoch(),1,d.result(),null);
            assertThat(call(ctx,"POST",BASE+"/"+javaReg.registrationId()+"/leases/"+original.lease().attemptId()+"/events",JAVA_WORKER,prior).status()).isEqualTo(409);
            var end=call(ctx,"POST",BASE+"/"+dshReg.registrationId()+"/leases/"+replacement.lease().attemptId()+"/events",DSH_WORKER,done);
            assertThat(end.status()).isEqualTo(200);assertThat(end.field("$.taskRevision")).isEqualTo("4");
            assertThat(call(ctx,"POST",BASE+"/"+dshReg.registrationId()+"/leases/"+replacement.lease().attemptId()+"/events",DSH_WORKER,done).field("$.replayed")).isEqualTo("true");
            assertThat(call(ctx,"GET","/v1/tasks/"+root,CALLER,null).field("$.status")).isEqualTo("COMPLETED");
            assertThat(db.queryForObject("SELECT count(*) FROM cp_attempt",Long.class)).isEqualTo(2);
            assertThat(db.queryForObject("SELECT count(*) FROM cp_runtime_session",Long.class)).isEqualTo(1);
            assertThat(db.queryForObject("SELECT count(*) FROM cp_workspace",Long.class)).isEqualTo(1);
            assertThat(db.queryForObject("SELECT context_format FROM cp_runtime_session",String.class)).isEqualTo("fixture-input-v1");
            assertThat(db.queryForObject("SELECT count(*) FROM cp_inbox",Long.class)).isEqualTo(1);
            assertThat(db.queryForObject("SELECT contents FROM cp_artifact WHERE control_task_id=?",String.class,root)).isEqualTo("prepared:artifact://sample@v1");
            System.out.println("M12 cross-format comparison (AgentScope native checkpoint not imported by DSH): AgentScope scriptedModelCalls="+j.modelCalls()+", toolCalls="+j.toolCalls()+
                "; DSH scriptedModelCalls="+d.modelCalls()+", toolCalls="+d.toolCalls()+", eventCount="+d.sessionEventCount()+
                "; same immutable result and logical session/workspace; no real model calls.");
        }
    }
}
