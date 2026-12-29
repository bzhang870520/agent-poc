package io.agentpoc;

import com.jayway.jsonpath.JsonPath;
import io.agentpoc.domain.Contracts.*;
import io.agentpoc.worker.WorkerGateway;
import io.agentpoc.worker.WorkerGateway.*;
import io.agentpoc.worker.WorkspaceContract;
import io.agentpoc.worker.WorkspaceContract.*;
import io.agentpoc.worker.WorkspaceDelegationContract.*;
import io.agentpoc.task.TaskLifecycleService.*;
import io.agentpoc.lifecycle.LifecycleSweepService;
import io.agentpoc.worker.WorkspaceFileLayer;
import io.agentpoc.worker.JavaSubprocessRuntime;
import io.agentpoc.worker.InProcessToolRuntime;
import org.junit.jupiter.api.Timeout;
import io.agentpoc.a2a.A2ADispatchService.*;
import io.agentpoc.a2a.A2AWorkerClient;
import io.agentpoc.a2a.A2AWorkerClient.RegisteredPeer;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.List;
import io.agentpoc.graph.GraphService;
import tools.jackson.databind.ObjectMapper;
import java.util.Map;
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;

/** Restart the Spring service while retaining the same separate PostgreSQL test database. */
class PersistedReplayRestartTest {
    private static final String CALLER = "restart-fixture-caller";
    private static final String WORKER = "restart-fixture-worker";
    private final HttpClient http = HttpClient.newHttpClient();

    private ConfigurableApplicationContext start(EmbeddedPostgres pg) {return start(pg,false);}
    private ConfigurableApplicationContext start(EmbeddedPostgres pg,boolean managed) {
        return SpringApplication.run(ControlPlaneApplication.class,
            "--server.port=0", "--server.address=127.0.0.1",
            "--spring.main.banner-mode=off",
            "--spring.datasource.url=" + pg.getJdbcUrl("postgres","postgres"),
            "--spring.datasource.username=postgres", "--spring.datasource.password=",
            "--poc.caller-token=" + CALLER,
            "--poc.other-token=restart-fixture-other",
            "--poc.worker-gateway.required="+managed, "--poc.worker-token=" + WORKER, "--poc.denied-token=restart-fixture-denied",
            "--poc.employee-token=restart-fixture-employee","--poc.approver-token=restart-fixture-approver",
            "--poc.worker-b-token=restart-fixture-worker-b", "--poc.worker-remote-token=restart-fixture-remote",
            "--poc.openai.enabled=false");
    }

    record Response(int code, String body) {
        String field(String path){ return JsonPath.read(body,path).toString(); }
    }
    private Response request(ConfigurableApplicationContext ctx, String method, String path,
                             String token, String body) throws Exception {
        int port = ctx.getEnvironment().getRequiredProperty("local.server.port", Integer.class);
        var builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
            .timeout(Duration.ofSeconds(15)).header("Authorization","Bearer " + token);
        if(path.startsWith("/message:")||path.startsWith("/tasks/"))builder.header("A2A-Version","1.0");
        if (body != null) builder.header("Content-Type","application/json");
        var resp = http.send(builder.method(method, body == null ? HttpRequest.BodyPublishers.noBody()
            : HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
        return new Response(resp.statusCode(), resp.body());
    }

    @Test void exactCompletionReplaySurvivesServiceRestartWithExpiredLease() throws Exception {
        try (EmbeddedPostgres pg = EmbeddedPostgres.builder().setServerConfig("unix_socket_directories","").start()) {
            String taskId, attemptId;
            String completion = """
                {"eventId":"restart-event","leaseEpoch":1,"producerSequence":1,"result":"validated:artifact://input-01@v1"}
                """;
            try (ConfigurableApplicationContext first = start(pg)) {
                var submit = request(first,"POST","/v1/tasks",CALLER,"""
                    {"requestedCapabilityId":"cap.validate-artifact","capabilityVersion":"1.0.0","inputArtifactRef":"artifact://input-01@v1","submissionKey":"restart-01"}
                    """);
                assertThat(submit.code()).isEqualTo(201);
                taskId = submit.field("$.task.controlTaskId");
                Response lease = request(first,"POST","/v1/worker-leases:acquire",WORKER,null);
                assertThat(lease.code()).isEqualTo(200);
                attemptId = lease.field("$.attemptId");
                // Ignore the worker response body to model committed completion with a lost response.
                assertThat(request(first,"POST","/v1/executions/" + attemptId + "/events",WORKER,completion).code()).isEqualTo(200);
                var db = first.getBean(JdbcTemplate.class);
                assertThat(db.queryForObject("SELECT count(*) FROM cp_runtime_event",Long.class)).isEqualTo(1);
                db.update("UPDATE cp_attempt SET expires_at=clock_timestamp()-interval '1 second' WHERE attempt_id=?",attemptId);
            }
            // New application context/server and connection pool, same dedicated retained DB.
            try (ConfigurableApplicationContext restarted = start(pg)) {
                Response replay = request(restarted,"POST","/v1/executions/" + attemptId + "/events",WORKER,completion);
                assertThat(replay.code()).isEqualTo(200);
                assertThat(replay.field("$.controlTaskId")).isEqualTo(taskId);
                assertThat(replay.field("$.taskRevision")).isEqualTo("3");
                assertThat(replay.field("$.replayed")).isEqualTo("true");
                assertThat(request(restarted,"POST","/v1/executions/"+attemptId+"/events",WORKER,
                    completion.replace("restart-event","new-expired-event")).code()).isEqualTo(409);
                var db = restarted.getBean(JdbcTemplate.class);
                assertThat(db.queryForObject("SELECT count(*) FROM cp_task",Long.class)).isEqualTo(1);
                assertThat(db.queryForObject("SELECT count(*) FROM cp_attempt",Long.class)).isEqualTo(1);
                assertThat(db.queryForObject("SELECT count(*) FROM cp_task_event",Long.class)).isEqualTo(3);
                assertThat(db.queryForObject("SELECT count(*) FROM cp_runtime_event",Long.class)).isEqualTo(1);
                assertThat(db.queryForObject("SELECT count(*) FROM cp_artifact",Long.class)).isEqualTo(1);
                assertThat(db.queryForObject("SELECT count(*) FROM cp_inbox",Long.class)).isEqualTo(1);
                assertThat(request(restarted,"GET","/v1/tasks/"+taskId,CALLER,null).field("$.status")).isEqualTo("COMPLETED");
            }
        }
    }

    private Lease claim(ConfigurableApplicationContext ctx)throws Exception{
        Response r=request(ctx,"POST","/v1/worker-leases:acquire?profile=graph-v1",WORKER,null);
        assertThat(r.code()).isEqualTo(200);
        return ctx.getBean(ObjectMapper.class).readValue(r.body(),Lease.class);
    }
    private Response complete(ConfigurableApplicationContext ctx, Lease l,Completion c)throws Exception{
        return request(ctx,"POST","/v1/executions/"+l.attemptId()+"/events",WORKER,ctx.getBean(ObjectMapper.class).writeValueAsString(c));
    }
    private Completion fixtureResult(ConfigurableApplicationContext ctx,Lease l)throws Exception{
        // Isolate restart persistence from transport: actual A2A wire paths tested separately.
        if(GraphService.remote(l.capabilityId())){
            String path="/v1/executions/"+l.attemptId()+"/a2a";
            var json=ctx.getBean(ObjectMapper.class);
            var permit=post(ctx,path+":begin",WORKER,new Begin(l.leaseEpoch(),GraphService.peer(l.capabilityId()),
                "http://127.0.0.1:9999",GraphService.skill(l.capabilityId()),"1.0.0","a".repeat(64)));
            assertThat(permit.code()).isEqualTo(200);
            var result=GraphService.expected(l.capabilityId(),l.inputArtifactRef(),l.graphWork());
            String raw=json.writeValueAsString(Map.of("task",Map.of("id","remote-"+l.attemptId(),"contextId","fixture-context",
                "status",Map.of("state","TASK_STATE_COMPLETED"),"artifacts",List.of(Map.of("artifactId","fixture-artifact","parts",List.of(Map.of("text",result)))))));
            var observed=post(ctx,path+":observe",WORKER,new Observe(l.leaseEpoch(),1,"SEND",raw));
            assertThat(observed.code()).isEqualTo(200);
            return json.readValue(observed.body(),Dispatch.class).completion(l.leaseEpoch());
        }
        return new Completion("event-"+l.attemptId(),l.leaseEpoch(),1,GraphService.expected(l.capabilityId(),l.inputArtifactRef(),l.graphWork()),null);
    }
    @Test void graphJoinAndA2aReceiptSurviveControlPlaneRestart()throws Exception{
        try(var pg=EmbeddedPostgres.builder().setServerConfig("unix_socket_directories","").start()){
            String graph,root;
            Lease one,two;
            Completion firstReceipt,secondReceipt;
            try(var first=start(pg)){
                var submit=request(first,"POST","/v1/task-graphs",CALLER,first.getBean(ObjectMapper.class).writeValueAsString(
                    Map.of("submissionKey","restart-graph","inputArtifactRef","artifact://sample@v1")));
                assertThat(submit.code()).isEqualTo(201);
                graph=submit.field("$.graph.graphId");root=submit.field("$.graph.rootTaskId");
                var p=claim(first);assertThat(complete(first,p,fixtureResult(first,p)).code()).isEqualTo(200);
                one=claim(first);two=claim(first);
                firstReceipt=fixtureResult(first,one);secondReceipt=fixtureResult(first,two);
                assertThat(complete(first,one,firstReceipt).code()).isEqualTo(200);
                assertThat(request(first,"POST","/v1/worker-leases:acquire?profile=graph-v1",WORKER,null).code()).isEqualTo(204);
                assertThat(first.getBean(JdbcTemplate.class).queryForObject("SELECT count(*) FROM cp_a2a_interaction",Long.class)).isEqualTo(1);
            }
            try(var restarted=start(pg)){
                assertThat(request(restarted,"GET","/v1/task-graphs/"+graph,CALLER,null).field("$.status")).isEqualTo("RUNNING");
                assertThat(complete(restarted,one,firstReceipt).field("$.replayed")).isEqualTo("true");
                assertThat(complete(restarted,two,secondReceipt).code()).isEqualTo(200);
                var join=claim(restarted);
                assertThat(join.capabilityId()).isEqualTo(GraphService.COMBINE);
                assertThat(join.graphWork().inputs()).hasSize(2);
                assertThat(request(restarted,"POST","/v1/worker-leases:acquire?profile=graph-v1",WORKER,null).code()).isEqualTo(204);
                assertThat(complete(restarted,join,fixtureResult(restarted,join)).code()).isEqualTo(200);
                var db=restarted.getBean(JdbcTemplate.class);
                assertThat(db.queryForObject("SELECT count(*) FROM cp_task",Long.class)).isEqualTo(5);
                assertThat(db.queryForObject("SELECT count(*) FROM cp_a2a_interaction",Long.class)).isEqualTo(2);
                assertThat(db.queryForObject("SELECT count(*) FROM cp_inbox",Long.class)).isEqualTo(1);
                assertThat(request(restarted,"GET","/v1/tasks/"+root,CALLER,null).field("$.status")).isEqualTo("COMPLETED");
            }
        }
    }

    @Test void realRemoteTaskSurvivesControlPlaneRestartAndExpiredLease()throws Exception{
        var peer=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        String endpoint="http://127.0.0.1:"+peer.getAddress().getPort();
        var registration=new RegisteredPeer(GraphService.peer(GraphService.ANALYZE),URI.create(endpoint),GraphService.ANALYZE,
            "1.0.0",GraphService.skill(GraphService.ANALYZE),"1.0.0");
        var sends=new AtomicInteger();var gets=new AtomicInteger();var complete=new AtomicBoolean();
        var messageId=new AtomicReference<String>();var json=new ObjectMapper();
        peer.createContext("/.well-known/agent-card.json",x->respond(x,json,Map.of("version","1.0.0",
            "supportedInterfaces",List.of(Map.of("url",endpoint,"protocolBinding","HTTP+JSON","protocolVersion","1.0")),
            "skills",List.of(Map.of("id",registration.skillId(),"inputModes",List.of("text/plain"),"outputModes",List.of("text/plain"))))));
        peer.createContext("/message:send",x->{sends.incrementAndGet();
            messageId.set(json.readTree(x.getRequestBody().readAllBytes()).path("message").path("messageId").asText());
            respond(x,json,Map.of("task",Map.of("id","restart-peer-task","contextId","restart-peer-context",
                "status",Map.of("state","TASK_STATE_WORKING"))));});
        peer.createContext("/tasks/restart-peer-task",x->{gets.incrementAndGet();
            respond(x,json,Map.of("id","restart-peer-task","contextId","restart-peer-context",
                "status",Map.of("state",complete.get()?"TASK_STATE_COMPLETED":"TASK_STATE_WORKING"),
                "artifacts",List.of(Map.of("artifactId","restart-peer-artifact","parts",List.of(Map.of("text","analyzed:prepared:artifact://sample@v1"))))));});
        peer.start();
        try(var pg=EmbeddedPostgres.builder().setServerConfig("unix_socket_directories","").start()){
            Lease remote;String root;
            try(var first=start(pg)){
                var proposal=post(first,"/v1/plans:propose",CALLER,Map.of("goalId","goal.analysis","inputArtifactRef","artifact://sample@v1"));
                var admission=post(first,"/v1/task-graphs:admit-plan",CALLER,Map.of("planId",proposal.field("$.planId"),"submissionKey","m7-restart"));
                root=admission.field("$.graph.rootTaskId");
                var prep=claim(first);assertThat(complete(first,prep,fixtureResult(first,prep)).code()).isEqualTo(200);
                remote=claim(first);assertThat(remote.capabilityId()).isEqualTo(GraphService.ANALYZE);
                var client=new A2AWorkerClient(first.getBean(ObjectMapper.class),
                    URI.create("http://127.0.0.1:"+first.getEnvironment().getRequiredProperty("local.server.port")),WORKER);
                assertThat(client.advance(remote,registration)).isEmpty();
                assertThat(sends).hasValue(1);assertThat(gets).hasValue(1);
                var db=first.getBean(JdbcTemplate.class);
                assertThat(db.queryForObject("SELECT state FROM cp_a2a_dispatch",String.class)).isEqualTo("KNOWN");
                db.update("UPDATE cp_attempt SET expires_at=clock_timestamp()-interval '1 second' WHERE attempt_id=?",remote.attemptId());
                var replan=post(first,"/v1/task-graphs/"+admission.field("$.graph.graphId")+":propose-replan",CALLER,Map.of("expectedGraphRevision",1));
                assertThat(replan.code()).isEqualTo(201);
                var blocked=post(first,"/v1/task-graphs/"+admission.field("$.graph.graphId")+":apply-replan",CALLER,
                    Map.of("expectedGraphRevision",1,"planId",replan.field("$.plan.planId"),"patchKey","m7-inflight"));
                assertThat(blocked.code()).isEqualTo(409);
            }
            complete.set(true);
            try(var restarted=start(pg)){
                var client=new A2AWorkerClient(restarted.getBean(ObjectMapper.class),
                    URI.create("http://127.0.0.1:"+restarted.getEnvironment().getRequiredProperty("local.server.port")),WORKER);
                var lease=client.recover(remote);
                assertThat(lease.controlTaskId()).isEqualTo(remote.controlTaskId());assertThat(lease.leaseEpoch()).isEqualTo(2);
                var result=client.execute(lease,registration);
                assertThat(result.a2aReceipt().messageId()).isEqualTo(messageId.get());
                assertThat(result.a2aReceipt().remoteTaskId()).isEqualTo("restart-peer-task");
                assertThat(sends).hasValue(1);assertThat(gets).hasValue(2);
                assertThat(complete(restarted,lease,result).code()).isEqualTo(200);
                assertThat(complete(restarted,lease,result).field("$.replayed")).isEqualTo("true");
                assertThat(request(restarted,"GET","/v1/tasks/"+root,CALLER,null).field("$.status")).isEqualTo("COMPLETED");
                var db=restarted.getBean(JdbcTemplate.class);
                assertThat(db.queryForObject("SELECT count(*) FROM cp_a2a_dispatch",Long.class)).isEqualTo(1);
                assertThat(db.queryForObject("SELECT count(*) FROM cp_a2a_interaction",Long.class)).isEqualTo(1);
                assertThat(db.queryForObject("SELECT count(*) FROM cp_inbox",Long.class)).isEqualTo(1);
            }
        }finally{peer.stop(0);}
    }
    private static void respond(com.sun.net.httpserver.HttpExchange x,ObjectMapper json,Object body)throws java.io.IOException{
        var bytes=json.writeValueAsBytes(body);x.getResponseHeaders().set("Content-Type","application/json");
        x.sendResponseHeaders(200,bytes.length);try(var out=x.getResponseBody()){out.write(bytes);}
    }

    @Test void inboundMessageMappingAndOfflineDeliverySurviveTwoControlPlaneRestarts()throws Exception{
        try(var pg=EmbeddedPostgres.builder().setServerConfig("unix_socket_directories","").start()){
            String protocolTask,context,delivery,control;
            Lease lease;
            String message=new ObjectMapper().writeValueAsString(Map.of("message",Map.of("messageId","m8-restart","role","ROLE_USER",
                "parts",List.of(Map.of("text","artifact://sample@v1"))),"configuration",Map.of("returnImmediately",true)));
            try(var first=start(pg)){
                var accepted=request(first,"POST","/message:send",CALLER,message);
                assertThat(accepted.code()).isEqualTo(200);protocolTask=accepted.field("$.task.id");context=accepted.field("$.task.contextId");
                var acquired=request(first,"POST","/v1/worker-leases:acquire",WORKER,null);
                lease=first.getBean(ObjectMapper.class).readValue(acquired.body(),Lease.class);control=lease.controlTaskId();
                assertThat(protocolTask).isNotEqualTo(control);
                assertThat(request(first,"GET","/tasks/"+protocolTask,CALLER,null).field("$.status.state")).isEqualTo("TASK_STATE_WORKING");
            }
            try(var restarted=start(pg)){
                var replay=request(restarted,"POST","/message:send",CALLER,message);
                assertThat(replay.field("$.task.id")).isEqualTo(protocolTask);
                assertThat(replay.field("$.task.contextId")).isEqualTo(context);
                assertThat(replay.field("$.task.status.state")).isEqualTo("TASK_STATE_WORKING");
                assertThat(complete(restarted,lease,new Completion("m8-restart-done",lease.leaseEpoch(),1,"validated:artifact://sample@v1",null)).code()).isEqualTo(200);
                var d=request(restarted,"GET","/v1/agent-messages/inbox",CALLER,null);
                delivery=d.field("$[0].deliveryId");
                assertThat(d.field("$[0].a2aTaskId")).isEqualTo(protocolTask);
                assertThat(d.field("$[0].acknowledged")).isEqualTo("false");
            }
            try(var restarted=start(pg)){
                var task=request(restarted,"GET","/tasks/"+protocolTask,CALLER,null);
                assertThat(task.field("$.status.state")).isEqualTo("TASK_STATE_COMPLETED");
                assertThat(task.field("$.artifacts[0].parts[0].text")).isEqualTo("validated:artifact://sample@v1");
                assertThat(request(restarted,"GET","/v1/agent-messages/inbox",CALLER,null).field("$[0].deliveryId")).isEqualTo(delivery);
                assertThat(request(restarted,"POST","/v1/agent-messages/inbox/"+delivery+":ack",CALLER,null).field("$.acknowledged")).isEqualTo("true");
                assertThat(request(restarted,"GET","/v1/agent-messages/inbox",CALLER,null).body()).isEqualTo("[]");
                assertThat(request(restarted,"POST","/message:send",CALLER,message).field("$.task.id")).isEqualTo(protocolTask);
                var db=restarted.getBean(JdbcTemplate.class);
                assertThat(db.queryForObject("SELECT count(*) FROM cp_task",Long.class)).isEqualTo(1);
                assertThat(db.queryForObject("SELECT count(*) FROM cp_attempt",Long.class)).isEqualTo(1);
                assertThat(db.queryForObject("SELECT count(*) FROM cp_agent_message",Long.class)).isEqualTo(1);
                assertThat(db.queryForObject("SELECT count(*) FROM cp_inbox",Long.class)).isEqualTo(1);
                assertThat(db.queryForObject("SELECT acknowledged FROM cp_inbox",Boolean.class)).isTrue();
            }
        }
    }

    @Test void managedWorkerSessionWorkspaceAndReceiptSurviveControlPlaneRestart()throws Exception{
        final String base="/v1/worker-gateway/registrations",workerB="restart-fixture-worker-b";
        try(var pg=EmbeddedPostgres.builder().setServerConfig("unix_socket_directories","").start()){
            Registration a;
            ManagedLease original;
            String control;
            try(var first=start(pg,true)){
                var json=first.getBean(ObjectMapper.class);
                var registered=post(first,base,WORKER,new Register("m9-first",WorkerGateway.DIRECT,WorkerGateway.VERSION));
                assertThat(registered.code()).isEqualTo(200);a=json.readValue(registered.body(),Registration.class);
                var submitted=post(first,"/v1/tasks",CALLER,new CreateTask("cap.validate-artifact","1.0.0","artifact://sample@v1","m9-restart"));
                control=submitted.field("$.task.controlTaskId");
                var response=post(first,base+"/"+a.registrationId()+"/leases:acquire",WORKER,new Claim("m9-initial"));
                assertThat(response.code()).isEqualTo(200);original=json.readValue(response.body(),ManagedLease.class);
                assertThat(original.lease().controlTaskId()).isEqualTo(control);
                first.getBean(JdbcTemplate.class).update("UPDATE cp_worker_registration SET expires_at=clock_timestamp()-interval '1 second' WHERE registration_id=?",a.registrationId());
            }
            Registration b;ManagedLease recovered;Completion finished;
            try(var restarted=start(pg,true)){
                var json=restarted.getBean(ObjectMapper.class);
                assertThat(post(restarted,base+"/"+a.registrationId()+":heartbeat",WORKER,new Heartbeat(1)).code()).isEqualTo(409);
                var registered=post(restarted,base,workerB,new Register("m9-second",WorkerGateway.PROCESS,WorkerGateway.VERSION));
                assertThat(registered.code()).isEqualTo(200);b=json.readValue(registered.body(),Registration.class);
                var rebound=post(restarted,base+"/"+b.registrationId()+"/leases:reclaim",workerB,
                    new Reclaim("m9-recover",original.lease().attemptId(),original.lease().leaseEpoch()));
                assertThat(rebound.code()).isEqualTo(200);recovered=json.readValue(rebound.body(),ManagedLease.class);
                assertThat(recovered.binding().sessionId()).isEqualTo(original.binding().sessionId());
                assertThat(recovered.binding().workspaceId()).isEqualTo(original.binding().workspaceId());
                assertThat(recovered.lease().controlTaskId()).isEqualTo(control);assertThat(recovered.lease().leaseEpoch()).isEqualTo(2);
                finished=new JavaSubprocessRuntime().execute(recovered);
                assertThat(post(restarted,base+"/"+b.registrationId()+"/leases/"+recovered.lease().attemptId()+"/events",workerB,finished)
                    .field("$.taskRevision")).isEqualTo("4");
                restarted.getBean(JdbcTemplate.class).update("UPDATE cp_worker_registration SET expires_at=clock_timestamp()-interval '1 second' WHERE registration_id=?",b.registrationId());
            }
            try(var restarted=start(pg,true)){
                assertThat(post(restarted,base+"/"+b.registrationId()+"/leases/"+recovered.lease().attemptId()+"/events",workerB,finished)
                    .field("$.replayed")).isEqualTo("true");
                assertThat(request(restarted,"GET","/v1/tasks/"+control,CALLER,null).field("$.status")).isEqualTo("COMPLETED");
                var db=restarted.getBean(JdbcTemplate.class);
                assertThat(db.queryForObject("SELECT count(*) FROM cp_task",Long.class)).isEqualTo(1);
                assertThat(db.queryForObject("SELECT count(*) FROM cp_attempt",Long.class)).isEqualTo(2);
                assertThat(db.queryForObject("SELECT count(*) FROM cp_worker_registration",Long.class)).isEqualTo(2);
                assertThat(db.queryForObject("SELECT count(*) FROM cp_worker_execution_binding",Long.class)).isEqualTo(2);
                assertThat(db.queryForObject("SELECT count(*) FROM cp_runtime_session",Long.class)).isEqualTo(1);
                assertThat(db.queryForObject("SELECT count(*) FROM cp_workspace",Long.class)).isEqualTo(1);
                assertThat(db.queryForObject("SELECT count(*) FROM cp_artifact",Long.class)).isEqualTo(1);
                assertThat(db.queryForObject("SELECT count(*) FROM cp_inbox",Long.class)).isEqualTo(1);
            }
        }
    }

    // One actual end-to-end path across three CP instances: durable inbound interaction,
    // managed local/remote worker, known-but-incomplete external operation, owner trace and offline ACK.
    private static final String REMOTE="restart-fixture-remote";
    private static final String BASE="/v1/worker-gateway/registrations";
    private static class RestartPeer implements AutoCloseable {
        final HttpServer server;
        final RegisteredPeer registration;
        final AtomicInteger sends=new AtomicInteger(), gets=new AtomicInteger();
        final AtomicReference<String> messageId=new AtomicReference<>();
        final AtomicBoolean failGet=new AtomicBoolean();
        RestartPeer(String capability,boolean taskResponse)throws Exception{
            server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
            String endpoint="http://127.0.0.1:"+server.getAddress().getPort();
            registration=new RegisteredPeer(GraphService.peer(capability),URI.create(endpoint),capability,
                "1.0.0",GraphService.skill(capability),"1.0.0");
            var json=new ObjectMapper();
            String text=(GraphService.ANALYZE.equals(capability)?"analyzed:":"checked:")+"prepared:artifact://sample@v1";
            server.createContext("/.well-known/agent-card.json",x->respond(x,json,Map.of("version","1.0.0",
                "supportedInterfaces",List.of(Map.of("url",endpoint,"protocolBinding","HTTP+JSON","protocolVersion","1.0")),
                "skills",List.of(Map.of("id",registration.skillId(),"inputModes",List.of("text/plain"),"outputModes",List.of("text/plain"))))));
            server.createContext("/message:send",x->{
                sends.incrementAndGet();messageId.set(json.readTree(x.getRequestBody().readAllBytes()).path("message").path("messageId").asText());
                if(taskResponse)respond(x,json,Map.of("task",Map.of("id","m18-peer-task","contextId","m18-peer-context",
                    "status",Map.of("state","TASK_STATE_WORKING"))));
                else respond(x,json,Map.of("message",Map.of("messageId","m18-sibling","role","ROLE_AGENT","contextId","m18-peer-context",
                    "parts",List.of(Map.of("text",text)))));
            });
            server.createContext("/tasks/m18-peer-task",x->{
                gets.incrementAndGet();
                if(failGet.get()){x.sendResponseHeaders(503,-1);x.close();return;}
                respond(x,json,Map.of("id","m18-peer-task","contextId","m18-peer-context","status",Map.of("state","TASK_STATE_COMPLETED"),
                    "artifacts",List.of(Map.of("artifactId","m18-peer-artifact","parts",List.of(Map.of("text",text))))));
            });server.start();
        }
        public void close(){server.stop(0);}
    }
    private <T>T ok(ConfigurableApplicationContext ctx,Response response,Class<T> type)throws Exception{
        assertThat(response.code()).withFailMessage(response.body()).isEqualTo(200);
        return ctx.getBean(ObjectMapper.class).readValue(response.body(),type);
    }
    private Registration registerManaged(ConfigurableApplicationContext ctx,String token,String key,String kind)throws Exception{
        return ok(ctx,post(ctx,BASE,token,new Register(key,kind,WorkerGateway.VERSION)),Registration.class);
    }
    private ManagedLease claimManaged(ConfigurableApplicationContext ctx,Registration registration,String token,String key,String profile)throws Exception{
        return ok(ctx,post(ctx,BASE+"/"+registration.registrationId()+"/leases:acquire",token,new Claim(key,profile)),ManagedLease.class);
    }
    private Response finishManaged(ConfigurableApplicationContext ctx,Registration registration,String token,ManagedLease lease,Completion completion)throws Exception{
        return post(ctx,BASE+"/"+registration.registrationId()+"/leases/"+lease.lease().attemptId()+"/events",token,completion);
    }
    private A2AWorkerClient remoteManaged(ConfigurableApplicationContext ctx,Registration registration){
        return new A2AWorkerClient(ctx.getBean(ObjectMapper.class),URI.create("http://127.0.0.1:"+ctx.getEnvironment().getRequiredProperty("local.server.port")),
            REMOTE,registration.registrationId());
    }

    @Test @Timeout(60) void integratedManagedA2aGraphRecoversKnownRemoteAcrossRestartsAndDeliversOnce()throws Exception{
        try(var pg=EmbeddedPostgres.builder().setServerConfig("unix_socket_directories","").start();
            var analysis=new RestartPeer(GraphService.ANALYZE,true);
            var validation=new RestartPeer(GraphService.VALIDATE,true)){
            String expected=System.getProperty("poc.pg.expected.version");
            assertThat(expected).withFailMessage("Maven must pass the expected server_version_num").isNotBlank();
            String protocolTask,context,root,delivery;
            Registration oldRemote,local,next;
            ManagedLease prep,original,recovered,sibling,join;
            Completion remoteResult,joinResult;
            RestartPeer failedPeer,otherPeer;
            String message=new ObjectMapper().writeValueAsString(Map.of("message",Map.of("messageId","m18-integrated","role","ROLE_USER",
                "parts",List.of(Map.of("text","graph artifact://sample@v1"))),"configuration",Map.of("returnImmediately",true)));
            try(var first=start(pg,true)){
                var db=first.getBean(JdbcTemplate.class);
                // Query the application DataSource, not a pom or binary filename.
                assertThat(db.queryForObject("SHOW server_version_num",String.class)).isEqualTo(expected);
                System.out.println("M18 actual PostgreSQL="+db.queryForObject("SHOW server_version",String.class));
                var accepted=request(first,"POST","/message:send",CALLER,message);
                assertThat(accepted.code()).isEqualTo(200);protocolTask=accepted.field("$.task.id");context=accepted.field("$.task.contextId");
                root=db.queryForObject("SELECT control_task_id FROM cp_agent_message WHERE a2a_task_id=?",String.class,protocolTask);
                assertThat(root).isNotEqualTo(protocolTask);
                local=registerManaged(first,WORKER,"m18-local",WorkerGateway.DIRECT);
                oldRemote=registerManaged(first,REMOTE,"m18-remote-old",WorkerGateway.REMOTE);
                prep=claimManaged(first,local,WORKER,"m18-prep",WorkerGateway.LOCAL_GRAPH);
                assertThat(prep.lease().capabilityId()).isEqualTo(GraphService.PREPARE);
                assertThat(finishManaged(first,local,WORKER,prep,new InProcessToolRuntime().execute(prep)).code()).isEqualTo(200);
                original=claimManaged(first,oldRemote,REMOTE,"m18-first-remote",WorkerGateway.REMOTE_GRAPH);
                failedPeer=original.lease().capabilityId().equals(GraphService.ANALYZE)?analysis:validation;
                otherPeer=failedPeer==analysis?validation:analysis;
                failedPeer.failGet.set(true);
                org.junit.jupiter.api.Assertions.assertThrows(java.io.IOException.class,
                    ()->remoteManaged(first,oldRemote).advance(original.lease(),failedPeer.registration));
                assertThat(failedPeer.sends).hasValue(1);assertThat(failedPeer.gets).hasValue(1);
                db.update("UPDATE cp_worker_registration SET expires_at=clock_timestamp()-interval '1 second' WHERE registration_id=?",oldRemote.registrationId());
                // Staleness is injected at the persisted registration; no pretend completion.
                assertThat(first.getBean(LifecycleSweepService.class).sweepOnce().changed()).isEqualTo(1);
                var trace=request(first,"GET","/v1/tasks/"+original.lease().controlTaskId()+"/trace",CALLER,null);
                assertThat(trace.field("$.sections.lifecycleFindings[0].classification")).isEqualTo("REMOTE_OBSERVE_CANDIDATE");
                assertThat(trace.field("$.sections.remoteDispatches[0].state")).isEqualTo("KNOWN");
                assertThat(db.queryForObject("SELECT count(*) FROM cp_inbox",Long.class)).isZero();
            }
            failedPeer.failGet.set(false);
            try(var second=start(pg,true)){
                var replay=request(second,"POST","/message:send",CALLER,message);
                assertThat(replay.field("$.task.id")).isEqualTo(protocolTask);
                assertThat(replay.field("$.task.contextId")).isEqualTo(context);
                assertThat(replay.field("$.task.status.state")).isEqualTo("TASK_STATE_WORKING");
                next=registerManaged(second,REMOTE,"m18-remote-new",WorkerGateway.REMOTE);
                recovered=ok(second,post(second,BASE+"/"+next.registrationId()+"/leases:reclaim",REMOTE,
                    new Reclaim("m18-reclaim",original.lease().attemptId(),original.lease().leaseEpoch())),ManagedLease.class);
                assertThat(recovered.binding().recoveryMode()).isEqualTo("REMOTE_OBSERVE_ONLY");
                assertThat(recovered.lease().controlTaskId()).isEqualTo(original.lease().controlTaskId());
                assertThat(recovered.binding().sessionId()).isEqualTo(original.binding().sessionId());
                assertThat(recovered.binding().workspaceId()).isEqualTo(original.binding().workspaceId());
                assertThat(recovered.lease().leaseEpoch()).isEqualTo(2);
                org.junit.jupiter.api.Assertions.assertThrows(java.io.IOException.class,
                    ()->remoteManaged(second,oldRemote).advance(original.lease(),failedPeer.registration));
                remoteResult=remoteManaged(second,next).execute(recovered.lease(),failedPeer.registration);
                assertThat(remoteResult.a2aReceipt().messageId()).isEqualTo(failedPeer.messageId.get());
                assertThat(failedPeer.sends).hasValue(1);assertThat(failedPeer.gets).hasValue(2);
                assertThat(finishManaged(second,next,REMOTE,recovered,remoteResult).code()).isEqualTo(200);
                sibling=claimManaged(second,next,REMOTE,"m18-sibling",WorkerGateway.REMOTE_GRAPH);
                assertThat(sibling.lease().capabilityId()).isEqualTo(otherPeer.registration.capabilityId());
                assertThat(finishManaged(second,next,REMOTE,sibling,remoteManaged(second,next).execute(sibling.lease(),otherPeer.registration)).code()).isEqualTo(200);
                assertThat(otherPeer.sends).hasValue(1);
                assertThat(second.getBean(JdbcTemplate.class).queryForObject("SELECT count(*) FROM cp_inbox",Long.class)).isZero();
                join=claimManaged(second,local,WORKER,"m18-join",WorkerGateway.LOCAL_GRAPH);
                assertThat(join.lease().capabilityId()).isEqualTo(GraphService.COMBINE);
                assertThat(join.binding().workspaceId()).isEqualTo(prep.binding().workspaceId());
                assertThat(join.binding().sessionId()).isNotEqualTo(prep.binding().sessionId());
                joinResult=new InProcessToolRuntime().execute(join);
                assertThat(finishManaged(second,local,WORKER,join,joinResult).code()).isEqualTo(200);
                assertThat(second.getBean(LifecycleSweepService.class).sweepOnce().resolved()).isEqualTo(1);
                var inbox=request(second,"GET","/v1/agent-messages/inbox",CALLER,null);
                delivery=inbox.field("$[0].deliveryId");assertThat(inbox.field("$[0].a2aTaskId")).isEqualTo(protocolTask);
            }
            try(var third=start(pg,true)){
                var db=third.getBean(JdbcTemplate.class);
                assertThat(finishManaged(third,next,REMOTE,recovered,remoteResult).field("$.replayed")).isEqualTo("true");
                assertThat(finishManaged(third,local,WORKER,join,joinResult).field("$.replayed")).isEqualTo("true");
                assertThat(request(third,"GET","/tasks/"+protocolTask,CALLER,null).field("$.status.state")).isEqualTo("TASK_STATE_COMPLETED");
                assertThat(request(third,"POST","/message:send",CALLER,message).field("$.task.id")).isEqualTo(protocolTask);
                assertThat(request(third,"POST","/tasks/"+protocolTask+":subscribe",CALLER,null).code()).isEqualTo(400);
                assertThat(request(third,"GET","/v1/tasks/"+root+"/trace","restart-fixture-other",null).code()).isEqualTo(404);
                var trace=request(third,"GET","/v1/tasks/"+root+"/trace",CALLER,null);
                assertThat(trace.code()).withFailMessage(trace.body()).isEqualTo(200);
                var sections=third.getBean(ObjectMapper.class).readTree(trace.body()).path("sections");
                assertThat(sections.path("tasks").size()).isEqualTo(5);
                assertThat(sections.path("attempts").size()).isEqualTo(5);
                assertThat(sections.path("workerBindings").size()).isEqualTo(5);
                assertThat(sections.path("sessions").size()).isEqualTo(4);
                assertThat(sections.path("remoteDispatches").size()).isEqualTo(2);
                assertThat(sections.path("inboxDeliveries").size()).isEqualTo(1);
                assertThat(trace.field("$.sections.lifecycleFindings[0].state")).isEqualTo("RESOLVED");
                assertThat(trace.field("$.sections.agentMessages[0].a2a_task_id")).isEqualTo(protocolTask);
                assertThat(trace.field("$.sections.inboxDeliveries[0].acknowledged")).isEqualTo("false");
                assertThat(request(third,"POST","/v1/agent-messages/inbox/"+delivery+":ack",CALLER,null).field("$.acknowledged")).isEqualTo("true");
                assertThat(request(third,"GET","/v1/agent-messages/inbox",CALLER,null).body()).isEqualTo("[]");
                assertThat(request(third,"GET","/v1/tasks/"+root+"/trace",CALLER,null).field("$.sections.inboxDeliveries[0].acknowledged")).isEqualTo("true");
                for(String table:List.of("cp_graph","cp_agent_message","cp_workspace","cp_inbox"))
                    assertThat(db.queryForObject("SELECT count(*) FROM "+table,Long.class)).isEqualTo(1);
                assertThat(db.queryForObject("SELECT count(*) FROM cp_a2a_interaction",Long.class)).isEqualTo(2);
                assertThat(analysis.sends).hasValue(1);assertThat(validation.sends).hasValue(1);
                System.out.println("M18 full-path: 3 CP contexts, 2 remote sends, 5 attempts, 4 sessions, 1 workspace, 1 acknowledged root delivery.");
            }
        }
    }

    private Response post(ConfigurableApplicationContext ctx,String path,String token,Object body)throws Exception{
        return request(ctx,"POST",path,token,body==null?null:ctx.getBean(ObjectMapper.class).writeValueAsString(body));
    }
    @Test void targetCommitAndUnknownOutcomeSurviveControlPlaneRestart()throws Exception{
        try(var pg=EmbeddedPostgres.builder().setServerConfig("unix_socket_directories","").start()){
            String task,action,approval,attempt;
            try(var first=start(pg)){
                var delegation=post(first,"/v1/delegations","restart-fixture-employee",Map.of("delegateId","agent-01",
                    "targetRef","fixture-record","actionType","UPDATE","validUntil",Instant.now().plusSeconds(600).toString(),"canRedelegate",false));
                assertThat(delegation.code()).isEqualTo(201);
                var submit=post(first,"/v1/governed-tasks",CALLER,Map.of("submissionKey","restart-governed","executionMode","ON_BEHALF_OF",
                    "delegationId",delegation.field("$.delegationId"),"targetRef","fixture-record","expectedVersion",1,"payload","restart proof"));
                assertThat(submit.code()).isEqualTo(201);
                task=submit.field("$.action.taskId");action=submit.field("$.action.actionId");approval=submit.field("$.action.approvalId");
                assertThat(post(first,"/v1/approvals/"+approval+":decide","restart-fixture-approver",
                    Map.of("decision","APPROVED","payloadHash",submit.field("$.action.payloadHash"))).code()).isEqualTo(200);
                var lease=post(first,"/v1/worker-leases:acquire?profile=governed-v1",WORKER,null);
                assertThat(lease.code()).isEqualTo(200);attempt=lease.field("$.attemptId");
                var unknown=post(first,"/v1/governed-executions/"+attempt+":apply",WORKER,Map.of("leaseEpoch",1,"simulateLostReceipt",true));
                assertThat(unknown.code()).isEqualTo(202);assertThat(unknown.field("$.taskStatus")).isEqualTo("RECONCILING");
                var db=first.getBean(JdbcTemplate.class);
                assertThat(db.queryForObject("SELECT version FROM fixture_target",Long.class)).isEqualTo(2);
                assertThat(db.queryForObject("SELECT count(*) FROM fixture_target_receipt",Long.class)).isEqualTo(1);
                assertThat(db.queryForObject("SELECT count(*) FROM cp_inbox",Long.class)).isZero();
                db.update("UPDATE cp_attempt SET expires_at=clock_timestamp()-interval '1 second' WHERE attempt_id=?",attempt);
            }
            try(var restarted=start(pg)){
                var state=request(restarted,"GET","/v1/governed-tasks/"+task,CALLER,null);
                assertThat(state.field("$.taskStatus")).isEqualTo("RECONCILING");
                assertThat(state.field("$.actionId")).isEqualTo(action);
                assertThat(post(restarted,"/v1/governed-executions/"+attempt+":apply",WORKER,Map.of("leaseEpoch",1)).code()).isEqualTo(409);
                var reconciled=post(restarted,"/v1/governed-tasks/"+task+":reconcile",CALLER,null);
                assertThat(reconciled.field("$.taskStatus")).isEqualTo("COMPLETED");
                assertThat(post(restarted,"/v1/governed-tasks/"+task+":reconcile",CALLER,null).field("$.targetReceiptId"))
                    .isEqualTo(reconciled.field("$.targetReceiptId"));
                var db=restarted.getBean(JdbcTemplate.class);
                assertThat(db.queryForObject("SELECT version FROM fixture_target",Long.class)).isEqualTo(2);
                assertThat(db.queryForObject("SELECT contents FROM fixture_target",String.class)).isEqualTo("restart proof");
                assertThat(db.queryForObject("SELECT count(*) FROM fixture_target_receipt",Long.class)).isEqualTo(1);
                assertThat(db.queryForObject("SELECT count(*) FROM cp_approval",Long.class)).isEqualTo(1);
                assertThat(db.queryForObject("SELECT count(*) FROM cp_inbox",Long.class)).isEqualTo(1);
            }
        }
    }

    @Test void proposalSurvivesRestartAndIsAdmittedOnlyOnce()throws Exception{
        try(var pg=EmbeddedPostgres.builder().setServerConfig("unix_socket_directories","").start()){
            String plan,graph,root;
            try(var first=start(pg)){
                var p=post(first,"/v1/plans:propose",CALLER,Map.of("goalId","goal.prepared","inputArtifactRef","artifact://sample@v1"));
                assertThat(p.code()).isEqualTo(201);plan=p.field("$.planId");
                assertThat(p.field("$.proposal.outcome")).isEqualTo("FOUND");
                assertThat(first.getBean(JdbcTemplate.class).queryForObject("SELECT count(*) FROM cp_task",Long.class)).isZero();
            }
            try(var restarted=start(pg)){
                assertThat(request(restarted,"GET","/v1/plans/"+plan,CALLER,null).field("$.proposal.totalCost")).isEqualTo("1");
                var a=post(restarted,"/v1/task-graphs:admit-plan",CALLER,Map.of("planId",plan,"submissionKey","restart-plan"));
                assertThat(a.code()).withFailMessage(a.body()).isEqualTo(201);graph=a.field("$.graph.graphId");root=a.field("$.graph.rootTaskId");
                assertThat(post(restarted,"/v1/task-graphs:admit-plan",CALLER,Map.of("planId",plan,"submissionKey","restart-plan")).code()).isEqualTo(200);
                var p=claim(restarted);
                assertThat(complete(restarted,p,fixtureResult(restarted,p)).code()).isEqualTo(200);
                assertThat(request(restarted,"GET","/v1/tasks/"+root,CALLER,null).field("$.status")).isEqualTo("COMPLETED");
                assertThat(request(restarted,"GET","/v1/task-graphs/"+graph,CALLER,null).field("$.planId")).isEqualTo(plan);
                var db=restarted.getBean(JdbcTemplate.class);
                assertThat(db.queryForObject("SELECT count(*) FROM cp_plan_proposal",Long.class)).isEqualTo(1);
                assertThat(db.queryForObject("SELECT count(*) FROM cp_graph",Long.class)).isEqualTo(1);
                assertThat(db.queryForObject("SELECT count(*) FROM cp_attempt",Long.class)).isEqualTo(1);
                assertThat(db.queryForObject("SELECT count(*) FROM cp_inbox",Long.class)).isEqualTo(1);
            }
        }
    }

    @Test void patchedGraphAndRetiredTaskSurviveServerRestart()throws Exception{
        try(var pg=EmbeddedPostgres.builder().setServerConfig("unix_socket_directories","").start()){
            String graph,root,patchPlan,retired;
            try(var first=start(pg)){
                var proposal=post(first,"/v1/plans:propose",CALLER,Map.of("goalId","goal.analysis","inputArtifactRef","artifact://sample@v1"));
                assertThat(proposal.code()).isEqualTo(201);
                var admission=post(first,"/v1/task-graphs:admit-plan",CALLER,Map.of("planId",proposal.field("$.planId"),"submissionKey","restart-patch"));
                graph=admission.field("$.graph.graphId");root=admission.field("$.graph.rootTaskId");
                var p=claim(first);assertThat(complete(first,p,fixtureResult(first,p)).code()).isEqualTo(200);
                var db=first.getBean(JdbcTemplate.class);
                retired=db.queryForObject("SELECT control_task_id FROM cp_graph_node WHERE graph_id=? AND node_id='analyze'",String.class,graph);
                db.update("UPDATE cp_planning_catalog SET enabled=false,revision=revision+1 WHERE action_id='analyze'");
                var plan=post(first,"/v1/task-graphs/"+graph+":propose-replan",CALLER,Map.of("expectedGraphRevision",1));
                assertThat(plan.code()).isEqualTo(201);patchPlan=plan.field("$.plan.planId");
                var patch=post(first,"/v1/task-graphs/"+graph+":apply-replan",CALLER,Map.of("planId",patchPlan,"expectedGraphRevision",1,"patchKey","restart-patch-1"));
                assertThat(patch.code()).withFailMessage(patch.body()).isEqualTo(201);
                assertThat(patch.field("$.graph.graphRevision")).isEqualTo("2");
            }
            try(var restarted=start(pg)){
                assertThat(request(restarted,"GET","/v1/tasks/"+retired,CALLER,null).field("$.status")).isEqualTo("CANCELED");
                assertThat(request(restarted,"GET","/v1/task-graphs/"+graph,CALLER,null).field("$.graphRevision")).isEqualTo("2");
                var replay=post(restarted,"/v1/task-graphs/"+graph+":apply-replan",CALLER,Map.of("planId",patchPlan,"expectedGraphRevision",1,"patchKey","restart-patch-1"));
                assertThat(replay.code()).isEqualTo(200);assertThat(replay.field("$.replayed")).isEqualTo("true");
                Lease next=claim(restarted);assertThat(next.capabilityId()).isEqualTo(GraphService.ANALYZE_LOCAL);
                assertThat(complete(restarted,next,fixtureResult(restarted,next)).code()).isEqualTo(200);
                assertThat(request(restarted,"GET","/v1/tasks/"+root,CALLER,null).field("$.revision")).isEqualTo("4");
                assertThat(request(restarted,"GET","/v1/tasks/"+root,CALLER,null).field("$.status")).isEqualTo("COMPLETED");
                var db=restarted.getBean(JdbcTemplate.class);
                assertThat(db.queryForObject("SELECT count(*) FROM cp_graph",Long.class)).isEqualTo(1);
                assertThat(db.queryForObject("SELECT count(*) FROM cp_graph_revision_history",Long.class)).isEqualTo(2);
                assertThat(db.queryForObject("SELECT count(*) FROM cp_attempt",Long.class)).isEqualTo(2);
                assertThat(db.queryForObject("SELECT count(*) FROM cp_inbox",Long.class)).isEqualTo(1);
            }
        }
    }

    @Test void workspaceStageAndPromotionReceiptSurviveControlPlaneRestart()throws Exception{
        try(var pg=EmbeddedPostgres.builder().setServerConfig("unix_socket_directories","").start()){
            String workspace,route,grantId,digest,requestBody;
            try(var first=start(pg,true)){
                var json=first.getBean(ObjectMapper.class);
                assertThat(request(first,"POST","/v1/tasks",CALLER,json.writeValueAsString(
                    new CreateTask("cap.validate-artifact","1.0.0","artifact://sample@v1","workspace-restart"))).code()).isEqualTo(201);
                var reg=request(first,"POST","/v1/worker-gateway/registrations",WORKER,json.writeValueAsString(new Register("workspace-restart",WorkerGateway.DIRECT,WorkerGateway.VERSION)));
                assertThat(reg.code()).isEqualTo(200);String prefix="/v1/worker-gateway/registrations/"+reg.field("$.registrationId");
                var claimed=request(first,"POST",prefix+"/leases:acquire",WORKER,json.writeValueAsString(new Claim("workspace-restart")));
                assertThat(claimed.code()).isEqualTo(200);var lease=json.readValue(claimed.body(),ManagedLease.class);
                workspace=lease.binding().workspaceId();route=prefix+"/leases/"+lease.lease().attemptId()+"/workspace";
                var granted=request(first,"POST","/v1/workspaces/"+workspace+"/write-grants",CALLER,
                    json.writeValueAsString(new GrantRequest(lease.lease().attemptId(),1,1,"outputs/restart.txt")));
                assertThat(granted.code()).isEqualTo(200);var grant=json.readValue(granted.body(),Grant.class);grantId=grant.grantId();
                try(var layer=new WorkspaceFileLayer(lease)){
                    var stage=layer.stage(grant,"durable staged bytes".getBytes(java.nio.charset.StandardCharsets.UTF_8));digest=stage.contentDigest();
                    assertThat(request(first,"POST",route+"/stage",WORKER,json.writeValueAsString(stage)).code()).isEqualTo(200);
                    requestBody=json.writeValueAsString(new Promote(1,grantId,1,digest));
                }
                assertThat(request(first,"GET","/v1/workspaces/"+workspace+"/files?path=outputs/restart.txt",CALLER,null).code()).isEqualTo(404);
            }
            String artifactId;
            try(var second=start(pg,true)){
                var result=request(second,"POST",route+"/promote",WORKER,requestBody);
                assertThat(result.code()).isEqualTo(200);assertThat(result.field("$.artifact.revision")).isEqualTo("2");
                artifactId=result.field("$.artifact.artifactId"); // worker may lose this response
            }
            try(var third=start(pg,true)){
                var replay=request(third,"POST",route+"/promote",WORKER,requestBody);
                assertThat(replay.code()).isEqualTo(200);assertThat(replay.field("$.replayed")).isEqualTo("true");
                assertThat(replay.field("$.artifact.artifactId")).isEqualTo(artifactId);
                var current=request(third,"GET","/v1/workspaces/"+workspace+"/files?path=outputs/restart.txt",CALLER,null);
                assertThat(current.code()).isEqualTo(200);
                var s=third.getBean(ObjectMapper.class).readValue(current.body(),Snapshot.class);
                assertThat(s.snapshotRevision()).isEqualTo(2);
                assertThat(s.artifact().contentDigest()).isEqualTo(digest);
                assertThat(WorkspaceContract.decode(s.contentBase64(),digest)).isEqualTo("durable staged bytes".getBytes(java.nio.charset.StandardCharsets.UTF_8));
                var db=third.getBean(JdbcTemplate.class);
                assertThat(db.queryForObject("SELECT count(*) FROM cp_workspace_stage",Long.class)).isEqualTo(1);
                assertThat(db.queryForObject("SELECT count(*) FROM cp_workspace_artifact",Long.class)).isEqualTo(2);
                assertThat(db.queryForObject("SELECT revision FROM cp_workspace WHERE workspace_id=?",Long.class,workspace)).isEqualTo(2);
                assertThat(db.queryForObject("SELECT count(*) FROM cp_artifact",Long.class)).isZero();
                assertThat(db.queryForObject("SELECT count(*) FROM cp_inbox",Long.class)).isZero();
            }
        }
    }

    @Test void delegatedTaskCannotBypassManagedGatewayAndRevocationSurvivesRestart()throws Exception{
        String other="restart-fixture-other",workerB="restart-fixture-worker-b";
        try(var pg=EmbeddedPostgres.builder().setServerConfig("unix_socket_directories","").start()){
            String workspaceId,delegationId,taskId,route,promoteBody;
            try(var first=start(pg,true)){
                var json=first.getBean(ObjectMapper.class);
                assertThat(request(first,"POST","/v1/tasks",CALLER,json.writeValueAsString(
                    new CreateTask("cap.validate-artifact","1.0.0","artifact://sample@v1","workspace-owner"))).code()).isEqualTo(201);
                var reg=request(first,"POST","/v1/worker-gateway/registrations",WORKER,json.writeValueAsString(new Register("owner-restart",WorkerGateway.DIRECT,WorkerGateway.VERSION)));
                assertThat(reg.code()).isEqualTo(200);String prefix="/v1/worker-gateway/registrations/"+reg.field("$.registrationId");
                var claim=request(first,"POST",prefix+"/leases:acquire",WORKER,json.writeValueAsString(new Claim("owner-restart")));
                assertThat(claim.code()).isEqualTo(200);var owned=json.readValue(claim.body(),ManagedLease.class);
                workspaceId=owned.binding().workspaceId();
                assertThat(request(first,"POST",prefix+"/leases/"+owned.lease().attemptId()+"/events",WORKER,
                    json.writeValueAsString(new io.agentpoc.worker.InProcessToolRuntime().execute(owned))).code()).isEqualTo(200);
                var permission=request(first,"POST","/v1/workspaces/"+workspaceId+"/delegations",CALLER,
                    json.writeValueAsString(new Issue("restart-share","agent-02",1,WorkspaceContract.SEED,"outputs/shared.txt",600)));
                assertThat(permission.code()).isEqualTo(200);delegationId=permission.field("$.delegationId");
                var admitted=request(first,"POST","/v1/workspaces/"+workspaceId+"/delegated-tasks",other,
                    json.writeValueAsString(new DelegatedTaskRequest(delegationId,new CreateTask("cap.validate-artifact","1.0.0","artifact://sample@v1","delegate-pending"))));
                assertThat(admitted.code()).isEqualTo(201);taskId=admitted.field("$.admission.task.controlTaskId");
            }
            // Legacy compatibility mode is deliberately enabled; delegated Task is still managed-only.
            try(var second=start(pg,false)){
                var json=second.getBean(ObjectMapper.class);
                assertThat(request(second,"POST","/v1/worker-leases:acquire",workerB,null).code()).isEqualTo(204);
                var reg=request(second,"POST","/v1/worker-gateway/registrations",workerB,json.writeValueAsString(new Register("delegate-restart",WorkerGateway.PROCESS,WorkerGateway.VERSION)));
                assertThat(reg.code()).isEqualTo(200);String prefix="/v1/worker-gateway/registrations/"+reg.field("$.registrationId");
                var claim=request(second,"POST",prefix+"/leases:acquire",workerB,json.writeValueAsString(new Claim("delegate-restart")));
                assertThat(claim.code()).isEqualTo(200);var leased=json.readValue(claim.body(),ManagedLease.class);
                assertThat(leased.lease().controlTaskId()).isEqualTo(taskId);
                assertThat(leased.binding().workspaceId()).isEqualTo(workspaceId);
                assertThat(leased.binding().workspaceDelegationId()).isEqualTo(delegationId);
                route=prefix+"/leases/"+leased.lease().attemptId()+"/workspace";
                var granted=request(second,"POST","/v1/workspaces/"+workspaceId+"/write-grants",other,
                    json.writeValueAsString(new GrantRequest(leased.lease().attemptId(),1,1,"outputs/shared.txt")));
                assertThat(granted.code()).isEqualTo(200);var g=json.readValue(granted.body(),Grant.class);
                try(var layer=new WorkspaceFileLayer(leased)){
                    var stage=layer.stage(g,"staged before revocation".getBytes(java.nio.charset.StandardCharsets.UTF_8));
                    assertThat(request(second,"POST",route+"/stage",workerB,json.writeValueAsString(stage)).code()).isEqualTo(200);
                    promoteBody=json.writeValueAsString(new Promote(1,g.grantId(),1,stage.contentDigest()));
                }
                assertThat(request(second,"POST","/v1/workspaces/"+workspaceId+"/delegations/"+delegationId+":revoke",CALLER,null).code()).isEqualTo(200);
            }
            try(var third=start(pg,true)){
                assertThat(request(third,"GET","/v1/workspaces/"+workspaceId+"/delegations/"+delegationId+"/files?path=inputs/seed.txt",other,null).code()).isEqualTo(403);
                assertThat(request(third,"POST",route+"/promote",workerB,promoteBody).code()).isEqualTo(403);
                assertThat(request(third,"GET",route+"/files?leaseEpoch=1&path=inputs/seed.txt",workerB,null).code()).isEqualTo(403);
                var db=third.getBean(JdbcTemplate.class);
                assertThat(db.queryForObject("SELECT revision FROM cp_workspace WHERE workspace_id=?",Long.class,workspaceId)).isEqualTo(1);
                assertThat(db.queryForObject("SELECT count(*) FROM cp_workspace_delegation WHERE revoked_at IS NOT NULL",Long.class)).isEqualTo(1);
                assertThat(db.queryForObject("SELECT count(*) FROM cp_workspace_artifact",Long.class)).isEqualTo(1);
                assertThat(db.queryForObject("SELECT count(*) FROM cp_workspace_stage",Long.class)).isEqualTo(1);
                assertThat(db.queryForObject("SELECT count(*) FROM cp_inbox",Long.class)).isEqualTo(1);
            }
        }
    }

    @Test void cancellationReceiptAndFencedAttemptSurviveRestart()throws Exception{
        try(var pg=EmbeddedPostgres.builder().setServerConfig("unix_socket_directories","").start()){
            String task,reg,attempt,command,completion;
            try(var first=start(pg,true)){
                var json=first.getBean(ObjectMapper.class);
                var admitted=request(first,"POST","/v1/tasks",CALLER,json.writeValueAsString(new CreateTask("cap.validate-artifact","1.0.0","artifact://sample@v1","termination-restart")));
                assertThat(admitted.code()).isEqualTo(201);task=admitted.field("$.task.controlTaskId");
                var registered=request(first,"POST","/v1/worker-gateway/registrations",WORKER,json.writeValueAsString(new Register("termination-restart",WorkerGateway.DIRECT,WorkerGateway.VERSION)));
                reg=registered.field("$.registrationId");String prefix="/v1/worker-gateway/registrations/"+reg;
                var claimed=request(first,"POST",prefix+"/leases:acquire",WORKER,json.writeValueAsString(new Claim("termination-restart")));
                var l=json.readValue(claimed.body(),ManagedLease.class);attempt=l.lease().attemptId();
                completion=json.writeValueAsString(new io.agentpoc.worker.InProcessToolRuntime().execute(l));
                command=json.writeValueAsString(new Cancel("durable-cancel",2));
                assertThat(request(first,"POST","/v1/tasks/"+task+":cancel",CALLER,command).code()).isEqualTo(200);
            }
            try(var second=start(pg,true)){
                var replay=request(second,"POST","/v1/tasks/"+task+":cancel",CALLER,command);
                assertThat(replay.code()).isEqualTo(200);assertThat(replay.field("$.replayed")).isEqualTo("true");
                assertThat(replay.field("$.terminalRevision")).isEqualTo("3");
                assertThat(request(second,"GET","/v1/tasks/"+task+"/termination",CALLER,null).field("$.status")).isEqualTo("CANCELED");
                assertThat(request(second,"POST","/v1/worker-gateway/registrations/"+reg+"/leases/"+attempt+"/events",WORKER,completion).code()).isEqualTo(409);
                var db=second.getBean(JdbcTemplate.class);
                assertThat(db.queryForObject("SELECT status FROM cp_attempt WHERE attempt_id=?",String.class,attempt)).isEqualTo("CANCELED");
                assertThat(db.queryForObject("SELECT count(*) FROM cp_task_termination",Long.class)).isEqualTo(1);
                assertThat(db.queryForObject("SELECT count(*) FROM cp_artifact",Long.class)).isZero();
                assertThat(db.queryForObject("SELECT count(*) FROM cp_inbox",Long.class)).isZero();
            }
        }
    }

    @Test void optInScheduledSweepReclaimsOldStageAndFindsLostLeaseAcrossRestarts()throws Exception{
        try(var pg=EmbeddedPostgres.builder().setServerConfig("unix_socket_directories","").start()){
            String grantId,staleTask;
            try(var first=start(pg,true)){
                var json=first.getBean(ObjectMapper.class);var db=first.getBean(JdbcTemplate.class);
                assertThat(request(first,"POST","/v1/tasks",CALLER,json.writeValueAsString(new CreateTask("cap.validate-artifact","1.0.0","artifact://sample@v1","sweep-stage"))).code()).isEqualTo(201);
                var reg=request(first,"POST","/v1/worker-gateway/registrations",WORKER,json.writeValueAsString(new Register("sweep-restart",WorkerGateway.DIRECT,WorkerGateway.VERSION)));
                String prefix="/v1/worker-gateway/registrations/"+reg.field("$.registrationId");
                var claim=request(first,"POST",prefix+"/leases:acquire",WORKER,json.writeValueAsString(new Claim("sweep-stage")));
                var l=json.readValue(claim.body(),ManagedLease.class);
                var granted=request(first,"POST","/v1/workspaces/"+l.binding().workspaceId()+"/write-grants",CALLER,
                    json.writeValueAsString(new GrantRequest(l.lease().attemptId(),1,1,"outputs/sweep.txt")));
                var g=json.readValue(granted.body(),Grant.class);grantId=g.grantId();
                try(var layer=new WorkspaceFileLayer(l)){
                    var stage=layer.stage(g,"old orphan bytes".getBytes(java.nio.charset.StandardCharsets.UTF_8));
                    assertThat(request(first,"POST",prefix+"/leases/"+l.lease().attemptId()+"/workspace/stage",WORKER,json.writeValueAsString(stage)).code()).isEqualTo(200);
                }
                assertThat(request(first,"POST","/v1/tasks/"+l.lease().controlTaskId()+":cancel",CALLER,json.writeValueAsString(new Cancel("cancel-for-sweep",2))).code()).isEqualTo(200);
                db.update("UPDATE cp_workspace_stage SET created_at=clock_timestamp()-interval '2 days' WHERE grant_id=?",grantId);
                db.update("UPDATE cp_task_event SET accepted_at=clock_timestamp()-interval '2 days' WHERE control_task_id=? AND task_revision=3",l.lease().controlTaskId());
                var secondTask=request(first,"POST","/v1/tasks",CALLER,json.writeValueAsString(new CreateTask("cap.validate-artifact","1.0.0","artifact://sample@v1","sweep-stale")));
                staleTask=secondTask.field("$.task.controlTaskId");
                var stale=request(first,"POST",prefix+"/leases:acquire",WORKER,json.writeValueAsString(new Claim("stale")));
                var staleLease=json.readValue(stale.body(),ManagedLease.class);
                db.update("UPDATE cp_attempt SET expires_at=clock_timestamp()-interval '1 second' WHERE attempt_id=?",staleLease.lease().attemptId());
                assertThat(db.queryForObject("SELECT count(*) FROM cp_lifecycle_finding",Long.class)).isZero();
                assertThat(db.queryForObject("SELECT count(*) FROM cp_workspace_stage_gc",Long.class)).isZero();
            }
            // Real scheduled callback on the restarted application, not a test call to sweepOnce().
            try(var scheduled=SpringApplication.run(ControlPlaneApplication.class,"--server.port=0","--spring.main.banner-mode=off",
                "--spring.datasource.url="+pg.getJdbcUrl("postgres","postgres"),"--spring.datasource.username=postgres","--spring.datasource.password=",
                "--poc.caller-token="+CALLER,"--poc.other-token=restart-fixture-other","--poc.worker-token="+WORKER,"--poc.denied-token=restart-fixture-denied",
                "--poc.lifecycle.sweep.enabled=true","--poc.lifecycle.sweep.interval-ms=100")){
                var db=scheduled.getBean(JdbcTemplate.class);long deadline=System.nanoTime()+java.util.concurrent.TimeUnit.SECONDS.toNanos(8);
                while(System.nanoTime()<deadline&&(db.queryForObject("SELECT count(*) FROM cp_workspace_stage_gc",Long.class)!=1||
                    db.queryForObject("SELECT count(*) FROM cp_lifecycle_finding",Long.class)!=1))Thread.sleep(50);
                assertThat(db.queryForObject("SELECT count(*) FROM cp_workspace_stage_gc",Long.class)).isEqualTo(1);
                assertThat(db.queryForObject("SELECT classification FROM cp_lifecycle_finding WHERE control_task_id=?",String.class,staleTask)).isEqualTo("LOCAL_RECOVERY_CANDIDATE");
                assertThat(db.queryForObject("SELECT status FROM cp_task WHERE control_task_id=?",String.class,staleTask)).isEqualTo("RUNNING");
            }
            try(var third=start(pg,true)){
                var db=third.getBean(JdbcTemplate.class);
                assertThat(db.queryForObject("SELECT count(*) FROM cp_workspace_stage WHERE grant_id=?",Long.class,grantId)).isZero();
                assertThat(db.queryForObject("SELECT count(*) FROM cp_workspace_stage_gc WHERE grant_id=?",Long.class,grantId)).isEqualTo(1);
                assertThat(request(third,"GET","/v1/tasks/"+staleTask+"/lifecycle-finding",CALLER,null).field("$.state")).isEqualTo("ACTIVE");
                assertThat(third.getBean(LifecycleSweepService.class).sweepOnce().reclaimedStages()).isZero();
                String terminalTask=db.queryForObject("SELECT control_task_id FROM cp_workspace_write_grant WHERE grant_id=?",String.class,grantId);
                var trace=request(third,"GET","/v1/tasks/"+terminalTask+"/trace",CALLER,null);
                assertThat(trace.code()).withFailMessage(trace.body()).isEqualTo(200);
                assertThat(trace.field("$.sections.stageGcReceipts[0].grant_id")).isEqualTo(grantId);
                assertThat(trace.field("$.sections.terminations[0].terminal_status")).isEqualTo("CANCELED");
                assertThat(trace.body()).doesNotContain("old orphan bytes");

            }
        }
    }
}
