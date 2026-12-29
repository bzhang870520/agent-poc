package io.agentpoc;

import com.jayway.jsonpath.JsonPath;
import io.agentpoc.domain.Contracts.*;
import io.agentpoc.graph.GraphService;
import io.agentpoc.worker.*;
import io.agentpoc.worker.WorkerGateway.*;
import io.agentpoc.worker.CheckpointContract.*;
import io.agentpoc.worker.WorkspaceContract.*;
import io.agentpoc.lifecycle.LifecycleSweepService;
import io.agentpoc.task.TaskLifecycleService.Cancel;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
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

    private ConfigurableApplicationContext start(EmbeddedPostgres pg){
        return SpringApplication.run(ControlPlaneApplication.class,
            "--server.port=0","--spring.datasource.url="+pg.getJdbcUrl("postgres","postgres"),
            "--spring.datasource.username=postgres","--spring.datasource.password=",
            "--poc.caller-token="+CALLER,"--poc.other-token=fixture-other","--poc.denied-token=fixture-denied",
            "--poc.worker-token="+W1,"--poc.worker-harness-token="+W3,"--poc.worker-dsh-token=fixture-dsh",
            "--poc.worker-gateway.required=true","--poc.openai.enabled=false");
    }
    private String admit(ConfigurableApplicationContext ctx,String key)throws Exception{
        var p=call(ctx,"POST","/v1/plans:propose",CALLER,Map.of("goalId","goal.prepared","inputArtifactRef","artifact://sample@v1"));
        assertThat(p.status()).isEqualTo(201);
        var g=call(ctx,"POST","/v1/task-graphs:admit-plan",CALLER,Map.of("planId",p.field("$.planId"),"submissionKey",key));
        assertThat(g.status()).isEqualTo(201);return g.field("$.graph.rootTaskId");
    }
    private Registration register(ConfigurableApplicationContext ctx,String key)throws Exception{
        return read(ctx,call(ctx,"POST",BASE,W3,new Register(key,WorkerGateway.HARNESS,WorkerGateway.HARNESS_VERSION)),Registration.class);
    }
    private ManagedLease acquire(ConfigurableApplicationContext ctx,Registration r)throws Exception{
        return read(ctx,call(ctx,"POST",BASE+"/"+r.registrationId()+"/leases:acquire",W3,new Claim("native-first",WorkerGateway.LOCAL_GRAPH)),ManagedLease.class);
    }
    private String checkpointPath(ManagedLease l){return BASE+"/"+l.binding().registrationId()+"/leases/"+l.lease().attemptId()+"/checkpoint";}
    private Publish publish(ManagedLease l,AgentScopeCheckpointRuntime.Evidence e){
        return new Publish(l.lease().leaseEpoch(),l.binding().workspaceRevision(),CheckpointContract.FORMAT,e.contentDigest(),e.contentBase64());
    }
    private ManagedLease reclaim(ConfigurableApplicationContext ctx,Registration r,ManagedLease old,String token)throws Exception{
        return read(ctx,call(ctx,"POST",BASE+"/"+r.registrationId()+"/leases:reclaim",token,
            new Reclaim("native-reclaim",old.lease().attemptId(),old.lease().leaseEpoch())),ManagedLease.class);
    }
    private void expire(ConfigurableApplicationContext ctx,Registration r,ManagedLease l){
        var db=ctx.getBean(JdbcTemplate.class);
        db.update("UPDATE cp_attempt SET expires_at=clock_timestamp()-interval '1 second' WHERE attempt_id=?",l.lease().attemptId());
        db.update("UPDATE cp_worker_registration SET expires_at=clock_timestamp()-interval '1 second' WHERE registration_id=?",r.registrationId());
    }
    @Test void restoresActualNativeCompletedTurnAcrossTwoJvmsAndControlPlaneRestart()throws Exception{
        try(var pg=EmbeddedPostgres.builder().setServerConfig("unix_socket_directories","").start()){
            String root;ManagedLease original;Descriptor descriptor;Publish request;AgentScopeCheckpointRuntime.Evidence before;
            try(var ctx=start(pg)){
                root=admit(ctx,"native-restart");var reg=register(ctx,"native-a");original=acquire(ctx,reg);
                before=new AgentScopeCheckpointRuntime(ctx.getBean(ObjectMapper.class)).checkpoint(original);
                assertThat(before.modelCalls()).isEqualTo(2);assertThat(before.toolCalls()).isEqualTo(1);
                request=publish(original,before);
                String path=checkpointPath(original);
                assertThat(call(ctx,"POST",path,W3,new Publish(1,1,"foreign-format",before.contentDigest(),before.contentBase64())).status()).isEqualTo(400);
                assertThat(call(ctx,"POST",path,W3,new Publish(1,1,CheckpointContract.FORMAT,"0".repeat(64),before.contentBase64())).status()).isEqualTo(400);
                assertThat(call(ctx,"POST",path,W1,request).status()).isEqualTo(404);
                descriptor=read(ctx,call(ctx,"POST",path,W3,request),Descriptor.class);
                assertThat(read(ctx,call(ctx,"POST",path,W3,request),Descriptor.class)).isEqualTo(descriptor);
                byte[] different="different".getBytes(java.nio.charset.StandardCharsets.UTF_8);
                assertThat(call(ctx,"POST",path,W3,new Publish(1,1,CheckpointContract.FORMAT,CheckpointContract.digest(different),
                    java.util.Base64.getEncoder().encodeToString(different))).status()).isEqualTo(409);
                assertThat(ctx.getBean(JdbcTemplate.class).queryForObject("SELECT count(*) FROM cp_session_checkpoint",Long.class)).isEqualTo(1);
                expire(ctx,reg,original);
            }
            // First JVM and CP application have exited; only PostgreSQL retains native bytes.
            try(var ctx=start(pg)){
                var reg=register(ctx,"native-b");var replacement=reclaim(ctx,reg,original,W3);
                assertThat(replacement.binding().recoveryMode()).isEqualTo(CheckpointContract.RESUME);
                assertThat(replacement.binding().resumeCheckpoint()).isEqualTo(descriptor);
                assertThat(replacement.binding().sessionId()).isEqualTo(original.binding().sessionId());
                assertThat(replacement.binding().workspaceId()).isEqualTo(original.binding().workspaceId());
                assertThat(replacement.lease().controlTaskId()).isEqualTo(original.lease().controlTaskId());
                assertThat(replacement.lease().leaseEpoch()).isEqualTo(2);
                assertThat(call(ctx,"POST",checkpointPath(original),W3,request).status()).isEqualTo(409);
                String path=checkpointPath(replacement)+"?leaseEpoch=2";
                assertThat(call(ctx,"GET",path,W1,null).status()).isEqualTo(404);
                var dbBefore=ctx.getBean(JdbcTemplate.class);
                // Integrity failure must stop native loading, not silently rebuild or execute.
                byte[] persisted=dbBefore.queryForObject("SELECT content FROM cp_session_checkpoint WHERE checkpoint_id=?",byte[].class,descriptor.checkpointId());
                dbBefore.update("UPDATE cp_session_checkpoint SET content=? WHERE checkpoint_id=?",new byte[]{1},descriptor.checkpointId());
                assertThat(call(ctx,"GET",path,W3,null).status()).isEqualTo(409);
                dbBefore.update("UPDATE cp_session_checkpoint SET content=? WHERE checkpoint_id=?",persisted,descriptor.checkpointId());
                var payload=read(ctx,call(ctx,"GET",path,W3,null),Payload.class);
                assertThat(payload.descriptor()).isEqualTo(descriptor);
                var runtime=new AgentScopeCheckpointRuntime(ctx.getBean(ObjectMapper.class));
                assertThatThrownBy(()->new AgentScopeHarnessRuntime().runWithEvidence(replacement)).isInstanceOf(java.io.IOException.class);
                assertThatThrownBy(()->runtime.resume(replacement,new Payload(descriptor,"YQ=="))).isInstanceOf(java.io.IOException.class);
                var after=runtime.resume(replacement,payload);
                assertThat(after.processId()).isNotEqualTo(before.processId());
                assertThat(after.historicalMarker()).isEqualTo(before.historicalMarker());
                assertThat(after.result()).isEqualTo(before.result());
                assertThat(after.modelCalls()).isEqualTo(1);assertThat(after.toolCalls()).isZero();
                var done=new Completion("native-final",2,1,after.result(),null);
                String completion=BASE+"/"+reg.registrationId()+"/leases/"+replacement.lease().attemptId()+"/events";
                assertThat(call(ctx,"POST",completion,W3,done).status()).isEqualTo(200);
                assertThat(call(ctx,"POST",completion,W3,done).field("$.replayed")).isEqualTo("true");
                assertThat(call(ctx,"GET",path,W3,null).status()).isEqualTo(409);
                assertThat(call(ctx,"GET","/v1/tasks/"+root,CALLER,null).field("$.status")).isEqualTo("COMPLETED");
                var db=ctx.getBean(JdbcTemplate.class);
                assertThat(db.queryForObject("SELECT count(*) FROM cp_session_checkpoint",Long.class)).isEqualTo(1);
                assertThat(db.queryForObject("SELECT count(*) FROM cp_attempt",Long.class)).isEqualTo(2);
                assertThat(db.queryForObject("SELECT count(*) FROM cp_runtime_session",Long.class)).isEqualTo(1);
                assertThat(db.queryForObject("SELECT count(*) FROM cp_workspace",Long.class)).isEqualTo(1);
                assertThat(db.queryForObject("SELECT count(*) FROM cp_inbox",Long.class)).isEqualTo(1);
                var trace=call(ctx,"GET","/v1/tasks/"+original.lease().controlTaskId()+"/trace",CALLER,null);
                assertThat(trace.status()).withFailMessage(trace.body()).isEqualTo(200);
                assertThat(trace.field("$.sections.checkpoints[0].checkpoint_id")).isEqualTo(descriptor.checkpointId());
                assertThat(trace.body()).contains(descriptor.checkpointId(),"RESUME_COMPATIBLE_CHECKPOINT",
                    replacement.lease().attemptId(),original.lease().attemptId())
                    .doesNotContain(before.historicalMarker(),before.contentBase64(),"content_digest","input_digest");
                System.out.println("M12 native restart: distinct JVMs plus CP restart; historical marker recovered from model input; first tool calls=1, resumed=0; one logical result.");
            }
            // Schema initialization must also tolerate already persisted RESUME bindings.
            try(var ctx=start(pg)){
                assertThat(call(ctx,"GET","/v1/tasks/"+root,CALLER,null).field("$.status")).isEqualTo("COMPLETED");
                assertThat(ctx.getBean(JdbcTemplate.class).queryForObject("SELECT count(*) FROM cp_worker_execution_binding WHERE recovery_mode='RESUME_COMPATIBLE_CHECKPOINT'",Long.class)).isEqualTo(1);
            }
        }
    }
    @Test void changedWorkspaceRevisionRebuildsAndCannotLoadOldNativeState()throws Exception{
        try(var pg=EmbeddedPostgres.builder().setServerConfig("unix_socket_directories","").start();var ctx=start(pg)){
            admit(ctx,"native-workspace-change");var reg=register(ctx,"native-a");var original=acquire(ctx,reg);
            var before=new AgentScopeCheckpointRuntime(ctx.getBean(ObjectMapper.class)).checkpoint(original);
            read(ctx,call(ctx,"POST",checkpointPath(original),W3,publish(original,before)),Descriptor.class);
            // Actual M13 internal artifact promotion, not a synthetic SQL revision bump.
            var task=call(ctx,"POST","/v1/tasks",CALLER,new CreateTask("cap.validate-artifact","1.0.0","artifact://sample@v1","workspace-change-writer"));
            assertThat(task.status()).isEqualTo(201);
            var writer=read(ctx,call(ctx,"POST",BASE,W1,new Register("workspace-writer",WorkerGateway.DIRECT,WorkerGateway.VERSION)),Registration.class);
            var writerLease=read(ctx,call(ctx,"POST",BASE+"/"+writer.registrationId()+"/leases:acquire",W1,new Claim("workspace-write")),ManagedLease.class);
            assertThat(writerLease.binding().workspaceId()).isEqualTo(original.binding().workspaceId());
            var grant=read(ctx,call(ctx,"POST","/v1/workspaces/"+writerLease.binding().workspaceId()+"/write-grants",CALLER,
                new GrantRequest(writerLease.lease().attemptId(),1,1,"outputs/context.txt")),Grant.class);
            String route=BASE+"/"+writer.registrationId()+"/leases/"+writerLease.lease().attemptId()+"/workspace";
            try(var layer=new WorkspaceFileLayer(writerLease)){
                var staged=layer.stage(grant,"new resource version".getBytes(java.nio.charset.StandardCharsets.UTF_8));
                read(ctx,call(ctx,"POST",route+"/stage",W1,staged),Stage.class);
                assertThat(read(ctx,call(ctx,"POST",route+"/promote",W1,new Promote(1,grant.grantId(),1,staged.contentDigest())),Promotion.class).artifact().revision()).isEqualTo(2);
            }
            assertThat(call(ctx,"POST",checkpointPath(original),W3,publish(original,before)).status()).isEqualTo(409);
            expire(ctx,reg,original);
            var replacement=reclaim(ctx,register(ctx,"native-b"),original,W3);
            assertThat(replacement.binding().recoveryMode()).isEqualTo("REBUILD_FROM_IMMUTABLE_INPUT");
            assertThat(replacement.binding().resumeCheckpoint()).isNull();
            assertThat(replacement.binding().workspaceRevision()).isEqualTo(2);
            assertThat(call(ctx,"GET",checkpointPath(replacement)+"?leaseEpoch=2",W3,null).status()).isEqualTo(409);
            var fresh=new AgentScopeHarnessRuntime().runWithEvidence(replacement);
            assertThat(fresh.result()).isEqualTo(before.result());assertThat(fresh.toolCalls()).isEqualTo(1);
        }
    }

    @Test void gcConservativelyRetainsStageOfSessionWithActualNativeCheckpoint()throws Exception{
        try(var pg=EmbeddedPostgres.builder().setServerConfig("unix_socket_directories","").start();var ctx=start(pg)){
            String root=admit(ctx,"native-gc");var r=register(ctx,"native-gc");var l=acquire(ctx,r);
            var e=new AgentScopeCheckpointRuntime(ctx.getBean(ObjectMapper.class)).checkpoint(l);
            var checkpoint=read(ctx,call(ctx,"POST",checkpointPath(l),W3,publish(l,e)),Descriptor.class);
            var g=read(ctx,call(ctx,"POST","/v1/workspaces/"+l.binding().workspaceId()+"/write-grants",CALLER,
                new GrantRequest(l.lease().attemptId(),1,l.binding().workspaceRevision(),"outputs/checkpoint-stage.txt")),Grant.class);
            try(var layer=new WorkspaceFileLayer(l)){
                var staged=layer.stage(g,"native session evidence candidate".getBytes(java.nio.charset.StandardCharsets.UTF_8));
                String route=BASE+"/"+r.registrationId()+"/leases/"+l.lease().attemptId()+"/workspace/stage";
                read(ctx,call(ctx,"POST",route,W3,staged),Stage.class);
            }
            var db=ctx.getBean(JdbcTemplate.class);long rev=db.queryForObject("SELECT revision FROM cp_task WHERE control_task_id=?",Long.class,root);
            assertThat(call(ctx,"POST","/v1/tasks/"+root+":cancel",CALLER,new Cancel("native-gc-cancel",rev)).status()).isEqualTo(200);
            db.update("UPDATE cp_workspace_stage SET created_at=clock_timestamp()-interval '2 days' WHERE grant_id=?",g.grantId());
            db.update("UPDATE cp_task_event SET accepted_at=clock_timestamp()-interval '2 days' WHERE control_task_id=? AND task_revision=(SELECT revision FROM cp_task WHERE control_task_id=?)",
                l.lease().controlTaskId(),l.lease().controlTaskId());
            assertThat(ctx.getBean(LifecycleSweepService.class).sweepOnce().reclaimedStages()).isZero();
            assertThat(db.queryForObject("SELECT count(*) FROM cp_workspace_stage WHERE grant_id=?",Long.class,g.grantId())).isEqualTo(1);
            assertThat(db.queryForObject("SELECT content_digest FROM cp_session_checkpoint WHERE checkpoint_id=?",String.class,checkpoint.checkpointId())).isEqualTo(checkpoint.contentDigest());
            assertThat(db.queryForObject("SELECT count(*) FROM cp_workspace_stage_gc",Long.class)).isZero();
        }
    }
}
