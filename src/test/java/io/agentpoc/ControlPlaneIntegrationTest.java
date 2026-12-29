package io.agentpoc;

import com.jayway.jsonpath.JsonPath;
import com.sun.net.httpserver.HttpServer;
import io.agentpoc.a2a.A2AWorkerClient;
import io.agentpoc.a2a.A2AWorkerClient.RegisteredPeer;
import io.agentpoc.a2a.A2ADispatchService.*;
import io.agentpoc.domain.Contracts.*;
import io.agentpoc.graph.GraphService;
import io.agentpoc.intelligence.*;
import io.agentpoc.policy.FixturePolicy;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.databind.ObjectMapper;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.io.IOException;
import java.io.InputStream;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import tools.jackson.databind.JsonNode;
import java.net.URI;
import java.net.http.*;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.Optional;
import java.util.concurrent.*;
import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(webEnvironment=SpringBootTest.WebEnvironment.RANDOM_PORT)
class ControlPlaneIntegrationTest {
    private static final EmbeddedPostgres POSTGRES=startPostgres();
    private static final String CALLER="fixture-caller-a",OTHER="fixture-caller-b",WORKER="fixture-worker",DENIED="fixture-denied";
    private final HttpClient http=HttpClient.newBuilder().connectTimeout(java.time.Duration.ofSeconds(5)).build();
    @LocalServerPort int port;
    @Autowired JdbcTemplate db;

    private static EmbeddedPostgres startPostgres(){
        try { return EmbeddedPostgres.builder().setServerConfig("unix_socket_directories","").start(); }
        catch (IOException e) { throw new ExceptionInInitializerError(e); }
    }

    @DynamicPropertySource
    static void config(DynamicPropertyRegistry r) {
        r.add("spring.datasource.url",()->POSTGRES.getJdbcUrl("postgres","postgres"));
        r.add("spring.datasource.username",()->"postgres");
        r.add("spring.datasource.password",()->"");
        r.add("poc.caller-token",()->CALLER);
        r.add("poc.other-token",()->OTHER);
        r.add("poc.worker-token",()->WORKER);
        r.add("poc.worker-gateway.required",()->false);
        r.add("poc.denied-token",()->DENIED);
        r.add("poc.openai.enabled",()->false);
    }
    @BeforeEach void clean(){
        db.execute("TRUNCATE cp_task,cp_plan_proposal CASCADE");
        db.update("UPDATE cp_planning_catalog SET enabled=true,revision=1");
    }
    @AfterAll static void close() throws IOException { POSTGRES.close(); }

    record Resp(int status,String body) {
        String field(String path){return JsonPath.read(body,path).toString();}
    }
    Resp request(String method,String path,String token,String body) throws Exception {
        var b=HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+port+path))
                .timeout(java.time.Duration.ofSeconds(20));
        if(token!=null)b.header("Authorization","Bearer "+token);
        if(body!=null)b.header("Content-Type","application/json");
        var r=http.send(b.method(method,body==null?HttpRequest.BodyPublishers.noBody():HttpRequest.BodyPublishers.ofString(body)).build(),
                HttpResponse.BodyHandlers.ofString());
        return new Resp(r.statusCode(),r.body());
    }
    static String submission(String key,String input) {
        return """
          {"requestedCapabilityId":"cap.validate-artifact","capabilityVersion":"1.0.0","inputArtifactRef":"%s","submissionKey":"%s"}
          """.formatted(input,key);
    }
    static String completion(String eventId,long epoch,String result) {
        return """
          {"eventId":"%s","leaseEpoch":%d,"producerSequence":1,"result":"%s"}
          """.formatted(eventId,epoch,result);
    }
    long count(String table){return db.queryForObject("SELECT count(*) FROM "+table,Long.class);}

    @Test void admissionIsDurableAndConcurrentRetriesHaveOneTaskAndOneOutbox() throws Exception {
        String json=submission("submit-01","artifact://input-01@v1");
        var start=new CountDownLatch(1);
        List<Future<Resp>> attempts=new ArrayList<>();
        try(var executor=Executors.newFixedThreadPool(6)) {
            for(int i=0;i<6;i++) attempts.add(executor.submit(()->{start.await();return request("POST","/v1/tasks",CALLER,json);}));
            start.countDown();
            List<Resp> responses=new ArrayList<>();
            for(var a:attempts) responses.add(a.get(30,TimeUnit.SECONDS));
            assertThat(responses.stream().filter(r->r.status()==201).count()).isEqualTo(1);
            assertThat(responses).allMatch(r->r.status()==200||r.status()==201);
            assertThat(responses.stream().map(r->r.field("$.task.controlTaskId")).distinct()).hasSize(1);
        }
        assertThat(count("cp_task")).isEqualTo(1);
        assertThat(count("cp_dispatch")).isEqualTo(1);
        assertThat(count("cp_task_event")).isEqualTo(1);
        assertThat(request("POST","/v1/tasks",CALLER,submission("submit-01","artifact://input-01@v2")).status()).isEqualTo(409);
        assertThat(request("POST","/v1/tasks",OTHER,json).status()).isEqualTo(201);
        assertThat(count("cp_task")).isEqualTo(2);
    }

    @Test void permissionNoMatchAndReadIsolation() throws Exception {
        String json=submission("s","artifact://input-01@v1");
        assertThat(request("POST","/v1/tasks",null,json).status()).isEqualTo(401);
        assertThat(request("POST","/v1/tasks",WORKER,json).status()).isEqualTo(403);
        assertThat(request("POST","/v1/tasks",DENIED,json).status()).isEqualTo(403);
        assertThat(request("POST","/v1/tasks",CALLER,json.replace("1.0.0","9.0.0")).status()).isEqualTo(422);
        assertThat(count("cp_task")).isZero();
        Resp newTask=request("POST","/v1/tasks",CALLER,json);
        assertThat(newTask.status()).isEqualTo(201);
        assertThat(request("GET","/v1/tasks/"+newTask.field("$.task.controlTaskId"),OTHER,null).status()).isEqualTo(404);
        assertThat(request("POST","/v1/worker-leases:acquire",CALLER,null).status()).isEqualTo(403);
    }

    @Test void workerClaimCompletionReplayAndIndependentInboxAck() throws Exception {
        var accepted=request("POST","/v1/tasks",CALLER,submission("s","artifact://input-01@v1"));
        assertThat(accepted.status()).isEqualTo(201);
        String taskId=accepted.field("$.task.controlTaskId");
        var gate=new CountDownLatch(1);
        Resp lease;
        try(var pool=Executors.newFixedThreadPool(2)){
            var a=pool.submit(()->{gate.await();return request("POST","/v1/worker-leases:acquire",WORKER,null);});
            var b=pool.submit(()->{gate.await();return request("POST","/v1/worker-leases:acquire",WORKER,null);});
            gate.countDown();
            Resp x=a.get(30,TimeUnit.SECONDS),y=b.get(30,TimeUnit.SECONDS);
            assertThat(Set.of(x.status(),y.status())).containsExactlyInAnyOrder(200,204);
            lease=x.status()==200?x:y;
        }
        assertThat(count("cp_attempt")).isEqualTo(1);
        String attempt=lease.field("$.attemptId");
        String path="/v1/executions/"+attempt+"/events";
        assertThat(request("POST",path,WORKER,completion("stale",2,"validated:artifact://input-01@v1")).status()).isEqualTo(409);
        assertThat(request("POST",path,WORKER,completion("wrong",1,"wrong-result")).status()).isEqualTo(400);
        assertThat(count("cp_artifact")).isZero();
        String event=completion("event-01",1,"validated:artifact://input-01@v1");
        Resp done=request("POST",path,WORKER,event);
        assertThat(done.status()).isEqualTo(200);
        assertThat(done.field("$.replayed")).isEqualTo("false");
        assertThat(request("POST",path,WORKER,event).field("$.replayed")).isEqualTo("true");
        assertThat(request("POST",path,WORKER,completion("event-01",1,"changed")).status()).isEqualTo(409);
        assertThat(count("cp_runtime_event")).isEqualTo(1);
        assertThat(count("cp_task_event")).isEqualTo(3);
        assertThat(count("cp_artifact")).isEqualTo(1);
        assertThat(count("cp_inbox")).isEqualTo(1);
        Resp current=request("GET","/v1/tasks/"+taskId,CALLER,null);
        assertThat(current.field("$.status")).isEqualTo("COMPLETED");
        String artifact=current.field("$.artifactId");
        assertThat(request("GET","/v1/artifacts/"+artifact,CALLER,null).field("$.contents")).isEqualTo("validated:artifact://input-01@v1");
        assertThat(request("GET","/v1/artifacts/"+artifact,OTHER,null).status()).isEqualTo(404);
        Resp inbox=request("GET","/v1/inbox",CALLER,null);
        String delivery=inbox.field("$[0].deliveryId");
        assertThat(inbox.field("$[0].acknowledged")).isEqualTo("false");
        assertThat(request("GET","/v1/inbox",OTHER,null).body()).isEqualTo("[]");
        assertThat(request("POST","/v1/inbox/"+delivery+":ack",OTHER,null).status()).isEqualTo(404);
        assertThat(request("POST","/v1/inbox/"+delivery+":ack",CALLER,null).field("$.acknowledged")).isEqualTo("true");
        assertThat(request("POST","/v1/inbox/"+delivery+":ack",CALLER,null).field("$.acknowledged")).isEqualTo("true");
        assertThat(request("GET","/v1/tasks/"+taskId,CALLER,null).field("$.revision")).isEqualTo("3");
    }

    @Test @Timeout(30) void taskTraceIsScopedReadOnlyAndConsistentDuringCompletion()throws Exception{
        String task=request("POST","/v1/tasks",CALLER,submission("trace-task","artifact://trace-secret@v1")).field("$.task.controlTaskId");
        String other=request("POST","/v1/tasks",OTHER,submission("trace-other","artifact://other-secret@v1")).field("$.task.controlTaskId");
        String path="/v1/tasks/"+task+"/trace";
        assertThat(request("GET",path,null,null).status()).isEqualTo(401);
        assertThat(request("GET",path,WORKER,null).status()).isEqualTo(403);
        assertThat(request("GET",path,DENIED,null).status()).isEqualTo(403);
        assertThat(request("GET",path,OTHER,null).status()).isEqualTo(404);
        assertThat(request("GET","/v1/tasks/"+other+"/trace",CALLER,null).status()).isEqualTo(404);
        // Fixture identity is single-tenant; inject same-owner second tenant to exercise query scope.
        db.update("UPDATE cp_task SET tenant_id='tenant-other',caller_principal_id='agent-01' WHERE control_task_id=?",other);
        assertThat(request("GET","/v1/tasks/"+other+"/trace",CALLER,null).status()).isEqualTo(404);
        // Keep only the admitted owner's dispatch claimable for this test.
        db.update("UPDATE cp_dispatch SET consumed=true WHERE control_task_id=?",other);
        var lease=request("POST","/v1/worker-leases:acquire",WORKER,null);
        assertThat(lease.status()).isEqualTo(200);
        String attempt=lease.field("$.attemptId");
        var gate=new CountDownLatch(1);
        try(var pool=Executors.newFixedThreadPool(2)){
            var writer=pool.submit(()->{gate.await();return request("POST","/v1/executions/"+attempt+"/events",WORKER,
                completion("trace-event",1,"validated:artifact://trace-secret@v1"));});
            var reader=pool.submit(()->{
                gate.await();
                for(int i=0;i<12;i++){
                    var trace=request("GET",path,CALLER,null);
                    assertThat(trace.status()).withFailMessage(trace.body()).isEqualTo(200);
                    var sections=json.readTree(trace.body()).path("sections");
                    var head=sections.path("tasks").get(0);
                    var events=sections.path("taskEvents");
                    long revision=head.path("revision").asLong();
                    assertThat(events.get(events.size()-1).path("task_revision").asLong()).isEqualTo(revision);
                    assertThat(sections.path("tasks").size()).isEqualTo(1);
                    if(head.path("status").asText().equals("COMPLETED")){
                        assertThat(sections.path("runtimeReceipts").size()).isEqualTo(1);
                        assertThat(sections.path("taskArtifacts").size()).isEqualTo(1);
                        assertThat(sections.path("inboxDeliveries").size()).isEqualTo(1);
                        assertThat(sections.path("attempts").get(0).path("status").asText()).isEqualTo("SUCCEEDED");
                    }else{
                        assertThat(head.path("status").asText()).isEqualTo("RUNNING");
                        assertThat(sections.path("runtimeReceipts").size()).isZero();
                        assertThat(sections.path("inboxDeliveries").size()).isZero();
                    }
                    assertThat(trace.body()).doesNotContain("trace-secret","other-secret",other);
                }
                return true;
            });
            gate.countDown();assertThat(writer.get(15,TimeUnit.SECONDS).status()).isEqualTo(200);
            assertThat(reader.get(15,TimeUnit.SECONDS)).isTrue();
        }
        var before=request("GET",path,CALLER,null);
        assertThat(before.field("$.scope")).isEqualTo("TASK");
        assertThat(request("GET",path,CALLER,null).body()).isEqualTo(before.body());
        assertThat(before.field("$.sections.inboxDeliveries[0].acknowledged")).isEqualTo("false");
        String delivery=before.field("$.sections.inboxDeliveries[0].delivery_id");
        assertThat(request("POST","/v1/inbox/"+delivery+":ack",CALLER,null).status()).isEqualTo(200);
        var after=request("GET",path,CALLER,null);
        assertThat(after.field("$.sections.inboxDeliveries[0].acknowledged")).isEqualTo("true");
        assertThat(after.field("$.sections.tasks[0].revision")).isEqualTo("3");
        assertThat(count("cp_runtime_event")).isEqualTo(1);assertThat(count("cp_inbox")).isEqualTo(1);
    }

    @Test void oversizedTraceFailsClosedRatherThanSilentlyTruncating()throws Exception{
        String task=request("POST","/v1/tasks",CALLER,submission("bounded-trace","artifact://bounded@v1")).field("$.task.controlTaskId");
        // Synthetic retained event history only, not a valid execution simulation.
        db.update("INSERT INTO cp_task_event(control_task_id,task_revision,event_type) SELECT ?,n,'FixtureHistory' FROM generate_series(2,1001) n",task);
        db.update("UPDATE cp_task SET revision=1001 WHERE control_task_id=?",task);
        var trace=request("GET","/v1/tasks/"+task+"/trace",CALLER,null);
        assertThat(trace.status()).isEqualTo(409);
        assertThat(trace.body()).contains("no partial trace returned").doesNotContain("FixtureHistory");
        assertThat(count("cp_task_event")).isEqualTo(1001);
    }

    @Test void expiredAttemptCannotAdvanceTask() throws Exception {
        request("POST","/v1/tasks",CALLER,submission("s","artifact://input-01@v1"));
        Resp lease=request("POST","/v1/worker-leases:acquire",WORKER,null);
        String attempt=lease.field("$.attemptId");
        db.update("UPDATE cp_attempt SET expires_at=clock_timestamp()-interval '1 second' WHERE attempt_id=?",attempt);
        assertThat(request("POST","/v1/executions/"+attempt+"/events",WORKER,completion("late-event",1,"validated:artifact://input-01@v1")).status()).isEqualTo(409);
        assertThat(count("cp_runtime_event")).isZero();
        assertThat(count("cp_artifact")).isZero();
        assertThat(count("cp_task_event")).isEqualTo(2);
        assertThat(request("GET","/v1/tasks/"+lease.field("$.controlTaskId"),CALLER,null).field("$.status")).isEqualTo("RUNNING");
    }

    @Autowired ObjectMapper json;
    private Resp graph(String key) throws Exception{
        return request("POST","/v1/task-graphs",CALLER,json.writeValueAsString(Map.of("submissionKey",key,"inputArtifactRef","artifact://sample@v1")));
    }
    private Lease claim() throws Exception{
        var r=request("POST","/v1/worker-leases:acquire?profile=graph-v1",WORKER,null);
        assertThat(r.status()).isEqualTo(200);
        return json.readValue(r.body(),Lease.class);
    }
    private Resp finish(Lease lease,Completion event)throws Exception{
        return request("POST","/v1/executions/"+lease.attemptId()+"/events",WORKER,json.writeValueAsString(event));
    }
    private Completion local(Lease l){
        return new Completion("event-"+l.attemptId(),1,1,GraphService.expected(l.capabilityId(),l.inputArtifactRef(),l.graphWork()),null);
    }
    /** Separate real loopback endpoints; A returns a working Task then GET; B returns a direct Message. */
    class Peer implements AutoCloseable{
        final HttpServer server;
        final String endpoint,cap,skill,agent;
        final boolean taskResponse;
        final AtomicInteger sends=new AtomicInteger(),gets=new AtomicInteger();
        volatile String advertisedSkill;
        volatile String advertisedProtocol="1.0";
        volatile boolean wrongContext,dropSend,dropGet,stayWorking,failed;
        volatile String sentId;
        Peer(boolean taskResponse)throws Exception{
            this.taskResponse=taskResponse;
            cap=taskResponse?GraphService.ANALYZE:GraphService.VALIDATE;skill=GraphService.skill(cap);agent=GraphService.peer(cap);
            advertisedSkill=skill;
            server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
            endpoint="http://127.0.0.1:"+server.getAddress().getPort();
            server.createContext("/.well-known/agent-card.json",x->{
                var card=Map.of("name",agent,"description","Model-free fixture","version","1.0.0",
                        "supportedInterfaces",List.of(Map.of("url",endpoint,"protocolBinding","HTTP+JSON","protocolVersion",advertisedProtocol)),
                        "capabilities",Map.of("streaming",false),"defaultInputModes",List.of("text/plain"),"defaultOutputModes",List.of("text/plain"),
                        "skills",List.of(Map.of("id",advertisedSkill,"name",skill,"description","Fixture","tags",List.of("fixture"),
                            "inputModes",List.of("text/plain"),"outputModes",List.of("text/plain"))));
                respond(x,card);
            });
            server.createContext("/message:send",x->{
                sends.incrementAndGet();
                var input=json.readTree(x.getRequestBody().readAllBytes());
                assertThat(x.getRequestMethod()).isEqualTo("POST");
                assertThat(x.getRequestHeaders().getFirst("A2A-Version")).isEqualTo("1.0");
                assertThat(input.path("message").path("role").asText()).isEqualTo("ROLE_USER");
                assertThat(input.path("configuration").path("returnImmediately").asBoolean()).isTrue();
                sentId=input.path("message").path("messageId").asText();
                assertThat(sentId).isNotBlank();
                String prepared=input.path("message").path("parts").get(0).path("text").asText();
                assertThat(prepared).isEqualTo("prepared:artifact://sample@v1");
                if(dropSend){x.sendResponseHeaders(503,-1);x.close();return;}
                if(taskResponse) respond(x,Map.of("task",Map.of("id","peer-task-1","contextId","peer-context-1",
                       "status",Map.of("state","TASK_STATE_WORKING"))));
                else respond(x,Map.of("message",Map.of("messageId","peer-message-1","contextId","peer-context-1","role","ROLE_AGENT",
                       "parts",List.of(Map.of("text","checked:"+prepared)))));
            });
            server.createContext("/tasks/peer-task-1",x->{
                gets.incrementAndGet();assertThat(x.getRequestMethod()).isEqualTo("GET");
                if(dropGet){x.sendResponseHeaders(503,-1);x.close();return;}
                respond(x,Map.of("id","peer-task-1","contextId",wrongContext?"wrong":"peer-context-1","status",Map.of("state",stayWorking?"TASK_STATE_WORKING":failed?"TASK_STATE_FAILED":"TASK_STATE_COMPLETED"),
                        "artifacts",List.of(Map.of("artifactId","remote-artifact-1","parts",List.of(Map.of("text","analyzed:prepared:artifact://sample@v1"))))));
            });
            server.start();
        }
        private void respond(com.sun.net.httpserver.HttpExchange x,Object content)throws IOException{
            byte[] bytes=json.writeValueAsString(content).getBytes(StandardCharsets.UTF_8);
            x.getResponseHeaders().set("Content-Type","application/json");
            x.sendResponseHeaders(200,bytes.length);try(var out=x.getResponseBody()){out.write(bytes);}
        }
        RegisteredPeer registration(){return new RegisteredPeer(agent,URI.create(endpoint),cap,"1.0.0",skill,"1.0.0");}
        public void close(){server.stop(0);}
    }

    @Test void graphA2aFanOutJoinAndOneRootDelivery()throws Exception{
        var admission=graph("graph-1");
        assertThat(admission.status()).isEqualTo(201);
        String graphId=admission.field("$.graph.graphId"),root=admission.field("$.graph.rootTaskId");
        assertThat(graph("graph-1").field("$.graph.graphId")).isEqualTo(graphId);
        assertThat(request("GET","/v1/task-graphs/"+graphId,OTHER,null).status()).isEqualTo(404);
        assertThat(request("POST","/v1/tasks",CALLER,submission("graph-1","artifact://sample@v1")).status()).isEqualTo(409);
        assertThat(count("cp_task")).isEqualTo(2);assertThat(count("cp_graph_edge")).isEqualTo(4);
        assertThat(request("POST","/v1/worker-leases:acquire",WORKER,null).status()).isEqualTo(204);
        assertThat(request("POST","/v1/worker-leases:acquire?profile=unknown",WORKER,null).status()).isEqualTo(400);
        var prepare=claim();
        assertThat(prepare.capabilityId()).isEqualTo(GraphService.PREPARE);
        assertThat(request("POST","/v1/worker-leases:acquire?profile=graph-v1",WORKER,null).status()).isEqualTo(204);
        assertThat(finish(prepare,local(prepare)).status()).isEqualTo(200);
        assertThat(count("cp_task")).isEqualTo(4);assertThat(count("cp_graph_input")).isEqualTo(2);
        var left=claim();var right=claim();
        assertThat(Set.of(left.capabilityId(),right.capabilityId())).containsExactlyInAnyOrder(GraphService.ANALYZE,GraphService.VALIDATE);
        Lease analysis=left.capabilityId().equals(GraphService.ANALYZE)?left:right;
        Lease validation=left.capabilityId().equals(GraphService.VALIDATE)?left:right;
        assertThat(analysis.graphWork().inputs().getFirst().artifactId()).isEqualTo(validation.graphWork().inputs().getFirst().artifactId());
        assertThat(analysis.graphWork().inputs().getFirst().version()).isEqualTo(1);
        var client=new A2AWorkerClient(json,URI.create("http://127.0.0.1:"+port),WORKER);
        try(var a=new Peer(true);var b=new Peer(false)){
            a.advertisedSkill="unknown";
            org.junit.jupiter.api.Assertions.assertThrows(IOException.class,()->client.execute(analysis,a.registration()));
            assertThat(a.sends).hasValue(0);
            a.advertisedSkill=a.skill;
            a.advertisedProtocol="0.3";
            org.junit.jupiter.api.Assertions.assertThrows(IOException.class,()->client.execute(analysis,a.registration()));
            assertThat(a.sends).hasValue(0);a.advertisedProtocol="1.0";
            var ar=client.execute(analysis,a.registration());
            var br=client.execute(validation,b.registration());
            assertThat(a.sends).hasValue(1);assertThat(a.gets).hasValue(1);assertThat(b.sends).hasValue(1);assertThat(b.gets).hasValue(0);
            assertThat(finish(analysis,new Completion(ar.eventId(),1,1,ar.result(),null)).status()).isEqualTo(400);
            assertThat(count("cp_a2a_interaction")).isZero();
            assertThat(finish(analysis,ar).status()).isEqualTo(200);
            assertThat(finish(analysis,ar).field("$.replayed")).isEqualTo("true");
            var receipt=ar.a2aReceipt();
            var changed=new A2AReceipt(receipt.remoteAgentId(),receipt.endpoint(),receipt.skillId(),receipt.cardDigest(),
                receipt.messageId(),"changed-task",receipt.remoteContextId(),receipt.responseKind());
            assertThat(finish(analysis,new Completion(ar.eventId(),1,1,ar.result(),changed)).status()).isEqualTo(409);
            assertThat(request("POST","/v1/worker-leases:acquire?profile=graph-v1",WORKER,null).status()).isEqualTo(204);
            assertThat(count("cp_task")).isEqualTo(4);
            assertThat(request("GET","/v1/tasks/"+root,CALLER,null).field("$.status")).isEqualTo("RUNNING");
            assertThat(count("cp_inbox")).isZero();
            assertThat(finish(validation,br).status()).isEqualTo(200);
            assertThat(finish(validation,br).field("$.replayed")).isEqualTo("true");
        }
        assertThat(count("cp_a2a_interaction")).isEqualTo(2);
        assertThat(db.queryForList("SELECT response_kind FROM cp_a2a_interaction",String.class)).containsExactlyInAnyOrder("TASK","MESSAGE");
        assertThat(db.queryForObject("SELECT remote_task_id FROM cp_a2a_interaction WHERE response_kind='TASK'",String.class)).isEqualTo("peer-task-1");
        assertThat(db.queryForObject("SELECT count(*) FROM cp_a2a_interaction WHERE remote_task_id IS NULL",Long.class)).isEqualTo(1);
        assertThat(count("cp_task")).isEqualTo(5);assertThat(count("cp_graph_input")).isEqualTo(4);
        var join=claim();assertThat(join.capabilityId()).isEqualTo(GraphService.COMBINE);
        assertThat(join.graphWork().inputs().stream().map(GraphInput::name)).containsExactly("analysis","validation");
        assertThat(request("POST","/v1/worker-leases:acquire?profile=graph-v1",WORKER,null).status()).isEqualTo(204);
        var joined=local(join);
        assertThat(finish(join,joined).status()).isEqualTo(200);
        assertThat(finish(join,joined).field("$.replayed")).isEqualTo("true");
        var done=request("GET","/v1/tasks/"+root,CALLER,null);
        assertThat(done.field("$.status")).isEqualTo("COMPLETED");
        assertThat(request("GET","/v1/artifacts/"+done.field("$.artifactId"),CALLER,null).field("$.contents")).isEqualTo(joined.result());
        assertThat(count("cp_inbox")).isEqualTo(1);assertThat(count("cp_attempt")).isEqualTo(4);assertThat(count("cp_artifact")).isEqualTo(5);
        assertThat(request("GET","/v1/task-graphs/"+graphId,CALLER,null).field("$.status")).isEqualTo("COMPLETED");
    }

    @Test void concurrentGraphAdmissionAndSiblingCompletionReleaseOneJoin() throws Exception {
        var gate=new CountDownLatch(1);
        try(var pool=Executors.newFixedThreadPool(4)){
            var futures=new ArrayList<Future<Resp>>();
            for(int i=0;i<4;i++)futures.add(pool.submit(()->{gate.await();return graph("concurrent");}));
            gate.countDown();
            List<Resp> admissions=new ArrayList<>();
            for(var f:futures)admissions.add(f.get(30,TimeUnit.SECONDS));
            assertThat(admissions.stream().filter(x->x.status()==201).count()).isEqualTo(1);
            assertThat(admissions.stream().map(x->x.field("$.graph.graphId")).distinct()).hasSize(1);
        }
        assertThat(count("cp_graph")).isEqualTo(1);assertThat(count("cp_task")).isEqualTo(2);
        var prepare=claim();assertThat(finish(prepare,local(prepare)).status()).isEqualTo(200);
        var l=claim();var r=claim();
        Lease analysis=l.capabilityId().equals(GraphService.ANALYZE)?l:r;
        Lease validation=l.capabilityId().equals(GraphService.VALIDATE)?l:r;
        var client=new A2AWorkerClient(json,URI.create("http://127.0.0.1:"+port),WORKER);
        // Wrong-context response cannot overwrite known remote identity; retry same peer via GetTask.
        try(var a=new Peer(true);var b=new Peer(false);var pool=Executors.newFixedThreadPool(2)){
            a.wrongContext=true;
            org.junit.jupiter.api.Assertions.assertThrows(IOException.class,()->client.execute(analysis,a.registration()));
            assertThat(count("cp_a2a_interaction")).isZero();
            a.wrongContext=false;
            Completion ar=client.execute(analysis,a.registration()),br=client.execute(validation,b.registration());
            assertThat(a.sends).hasValue(1);assertThat(a.gets).hasValue(2);
            var go=new CountDownLatch(1);
            var aDone=pool.submit(()->{go.await();return finish(analysis,ar);});
            var bDone=pool.submit(()->{go.await();return finish(validation,br);});
            go.countDown();
            assertThat(aDone.get(30,TimeUnit.SECONDS).status()).isEqualTo(200);
            assertThat(bDone.get(30,TimeUnit.SECONDS).status()).isEqualTo(200);
        }
        assertThat(count("cp_task")).isEqualTo(5);assertThat(count("cp_graph_input")).isEqualTo(4);
        assertThat(count("cp_inbox")).isZero();
        var join=claim();assertThat(join.capabilityId()).isEqualTo(GraphService.COMBINE);
        assertThat(request("POST","/v1/worker-leases:acquire?profile=graph-v1",WORKER,null).status()).isEqualTo(204);
        assertThat(finish(join,local(join)).status()).isEqualTo(200);
        assertThat(count("cp_inbox")).isEqualTo(1);
    }

    private Lease analysisLease(String key)throws Exception{
        var g=graph(key);assertThat(g.status()).isEqualTo(201);
        var prep=claim();assertThat(finish(prep,local(prep)).status()).isEqualTo(200);
        var a=claim();var b=claim();return GraphService.ANALYZE.equals(a.capabilityId())?a:b;
    }
    @Test void unknownSendNeverReissuesPermitOrAcceptsUnobservedCompletion()throws Exception{
        Lease a=analysisLease("m7-unknown");
        var client=new A2AWorkerClient(json,URI.create("http://127.0.0.1:"+port),WORKER);
        try(var peer=new Peer(true);var other=new Peer(true)){
            peer.dropSend=true;
            org.junit.jupiter.api.Assertions.assertThrows(IOException.class,()->client.advance(a,peer.registration()));
            assertThat(peer.sends).hasValue(1);
            String path="/v1/executions/"+a.attemptId()+"/a2a";
            var state=request("GET",path+"?leaseEpoch=1",WORKER,null);
            assertThat(state.field("$.state")).isEqualTo("UNKNOWN");
            assertThat(state.field("$.messageId")).isEqualTo(peer.sentId);
            assertThat(state.field("$.sendAllowed")).isEqualTo("false");
            assertThat(client.advance(a,peer.registration())).isEmpty();
            org.junit.jupiter.api.Assertions.assertThrows(IOException.class,()->client.advance(a,other.registration()));
            assertThat(peer.sends).hasValue(1);assertThat(other.sends).hasValue(0);
            var forged=new Completion("a2a-"+peer.sentId,1,1,GraphService.expected(a.capabilityId(),a.inputArtifactRef(),a.graphWork()),
                new A2AReceipt(peer.agent,peer.endpoint,peer.skill,state.field("$.cardDigest"),peer.sentId,"fake","fake","TASK"));
            assertThat(finish(a,forged).status()).isEqualTo(409);
            assertThat(count("cp_a2a_interaction")).isZero();
            assertThat(count("cp_a2a_observation")).isEqualTo(1);
            assertThat(count("cp_inbox")).isZero();
            db.update("UPDATE cp_attempt SET expires_at=clock_timestamp()-interval '1 second' WHERE attempt_id=?",a.attemptId());
            org.junit.jupiter.api.Assertions.assertThrows(IOException.class,()->client.recover(a));
            assertThat(peer.sends).hasValue(1);
        }
    }
    @Test void knownTaskRecoversAfterGetFailureAndLeaseExpiryWithoutResend()throws Exception{
        Lease a=analysisLease("m7-known");
        var client=new A2AWorkerClient(json,URI.create("http://127.0.0.1:"+port),WORKER);
        try(var peer=new Peer(true)){
            peer.dropGet=true;
            org.junit.jupiter.api.Assertions.assertThrows(IOException.class,()->client.advance(a,peer.registration()));
            assertThat(peer.sends).hasValue(1);assertThat(peer.gets).hasValue(1);
            String path="/v1/executions/"+a.attemptId()+"/a2a";
            var state=request("GET",path+"?leaseEpoch=1",WORKER,null);
            assertThat(state.field("$.state")).isEqualTo("KNOWN");
            assertThat(state.field("$.remoteTaskId")).isEqualTo("peer-task-1");
            assertThat(state.field("$.messageId")).isEqualTo(peer.sentId);
            db.update("UPDATE cp_attempt SET expires_at=clock_timestamp()-interval '1 second' WHERE attempt_id=?",a.attemptId());
            Lease recovered=client.recover(a);
            assertThat(recovered.controlTaskId()).isEqualTo(a.controlTaskId());assertThat(recovered.leaseEpoch()).isEqualTo(2);
            assertThat(recovered.attemptId()).isNotEqualTo(a.attemptId());
            assertThat(client.recover(a)).isEqualTo(recovered);
            assertThat(request("GET",path+"?leaseEpoch=1",WORKER,null).status()).isEqualTo(409);
            peer.dropGet=false;peer.stayWorking=true;
            assertThat(client.advance(recovered,peer.registration())).isEmpty();
            assertThat(count("cp_inbox")).isZero();
            peer.stayWorking=false;
            var done=client.execute(recovered,peer.registration());
            assertThat(done.a2aReceipt().messageId()).isEqualTo(peer.sentId);
            assertThat(peer.sends).hasValue(1);assertThat(peer.gets).hasValue(3);
            var newClient=new A2AWorkerClient(json,URI.create("http://127.0.0.1:"+port),WORKER);
            assertThat(newClient.execute(recovered,peer.registration())).isEqualTo(done);
            assertThat(peer.gets).hasValue(3);
            assertThat(finish(a,new Completion(done.eventId(),1,1,done.result(),done.a2aReceipt())).status()).isEqualTo(409);
            assertThat(finish(recovered,done).field("$.taskRevision")).isEqualTo("4");
            assertThat(finish(recovered,done).field("$.replayed")).isEqualTo("true");
            assertThat(count("cp_a2a_interaction")).isEqualTo(1);
        }
    }
    @Test void concurrentBeginPermitsOnlyOneSendAndTerminalFailureBlocksClosure()throws Exception{
        Lease a=analysisLease("m7-race");
        try(var peer=new Peer(true);var pool=Executors.newFixedThreadPool(4)){
            peer.failed=true;
            var go=new CountDownLatch(1);
            var jobs=new ArrayList<Future<Optional<Completion>>>();
            for(int i=0;i<4;i++)jobs.add(pool.submit(()->{
                go.await();
                return new A2AWorkerClient(json,URI.create("http://127.0.0.1:"+port),WORKER).advance(a,peer.registration());
            }));
            go.countDown();
            for(var job:jobs)assertThat(job.get(30,TimeUnit.SECONDS)).isEmpty();
            assertThat(peer.sends).hasValue(1);
            var state=request("GET","/v1/executions/"+a.attemptId()+"/a2a?leaseEpoch=1",WORKER,null);
            assertThat(state.field("$.state")).isEqualTo("BLOCKED");
            assertThat(state.field("$.remoteState")).isEqualTo("TASK_STATE_FAILED");
            assertThat(count("cp_a2a_interaction")).isZero();assertThat(count("cp_inbox")).isZero();
        }
    }

    @Test void legacyAttemptAndUnauthorizedCallerCannotObtainSendPermit()throws Exception{
        Lease a=analysisLease("m7-legacy");
        try(var peer=new Peer(true)){
            var begin=new Begin(1,peer.agent,peer.endpoint,peer.skill,"1.0.0","a".repeat(64));
            String path="/v1/executions/"+a.attemptId()+"/a2a:begin";
            assertThat(request("POST",path,CALLER,json.writeValueAsString(begin)).status()).isEqualTo(403);
            db.update("UPDATE cp_attempt SET a2a_journal_enabled=false WHERE attempt_id=?",a.attemptId());
            assertThat(request("POST",path,WORKER,json.writeValueAsString(begin)).status()).isEqualTo(409);
            assertThat(count("cp_a2a_dispatch")).isZero();
            assertThat(peer.sends).hasValue(0);
        }
    }

    private String a2aMessage(String id,String text,boolean immediate){
        return json.writeValueAsString(Map.of("message",Map.of("messageId",id,"role","ROLE_USER","parts",List.of(Map.of("text",text))),
            "configuration",Map.of("returnImmediately",immediate,"acceptedOutputModes",List.of("text/plain"))));
    }
    private HttpRequest a2aRequest(String method,String path,String token,String body,String version,String accept){
        var b=HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+port+path)).timeout(java.time.Duration.ofSeconds(25))
            .header("Accept",accept).header("A2A-Version",version);
        if(token!=null)b.header("Authorization","Bearer "+token);
        if(body!=null)b.header("Content-Type","application/json");
        return b.method(method,body==null?HttpRequest.BodyPublishers.noBody():HttpRequest.BodyPublishers.ofString(body)).build();
    }
    private Resp a2a(String method,String path,String token,String body)throws Exception{
        var r=http.send(a2aRequest(method,path,token,body,"1.0","application/json"),HttpResponse.BodyHandlers.ofString());
        return new Resp(r.statusCode(),r.body());
    }
    private BufferedReader subscribe(String path,String body)throws Exception{
        var response=http.send(a2aRequest("POST",path,CALLER,body,"1.0","text/event-stream"),HttpResponse.BodyHandlers.ofInputStream());
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.headers().firstValue("Content-Type").orElse("")).contains("text/event-stream");
        return new BufferedReader(new InputStreamReader(response.body(),StandardCharsets.UTF_8));
    }
    private JsonNode nextFrame(BufferedReader reader)throws Exception{
        for(String line;(line=reader.readLine())!=null;)if(line.startsWith("data:"))return json.readTree(line.substring(5).strip());
        return null;
    }
    private Lease claimM1()throws Exception{
        var a=request("POST","/v1/worker-leases:acquire",WORKER,null);
        assertThat(a.status()).isEqualTo(200);return json.readValue(a.body(),Lease.class);
    }
    private Completion m1Complete(Lease l){
        return new Completion("event-"+l.attemptId(),l.leaseEpoch(),1,"validated:"+l.inputArtifactRef(),null);
    }

    @Test void inboundCardConcurrentDedupAndScopedProtocolIdentity()throws Exception{
        var card=request("GET","/.well-known/agent-card.json",null,null);
        assertThat(card.status()).isEqualTo(200);
        assertThat(card.field("$.supportedInterfaces[0].url")).isEqualTo("http://127.0.0.1:"+port);
        assertThat(card.field("$.supportedInterfaces[0].protocolVersion")).isEqualTo("1.0");
        assertThat(card.field("$.capabilities.streaming")).isEqualTo("true");
        assertThat(card.field("$.securityRequirements[0].schemes.fixtureBearer.list")).isEqualTo("[]");
        String msg=a2aMessage("inbound-1","artifact://sample@v1",true);
        var invalid=http.send(a2aRequest("POST","/message:send",CALLER,msg,"0.3","application/json"),HttpResponse.BodyHandlers.ofString());
        assertThat(invalid.statusCode()).isEqualTo(400);
        assertThat(JsonPath.read(invalid.body(),"$.error.details[0].reason").toString()).isEqualTo("VERSION_NOT_SUPPORTED");
        assertThat(a2a("POST","/message:send",WORKER,msg).status()).isEqualTo(403);
        assertThat(a2a("POST","/message:send",DENIED,msg).status()).isEqualTo(403);
        var go=new CountDownLatch(1);String taskId;
        try(var pool=Executors.newFixedThreadPool(5)){
            var futures=new ArrayList<Future<Resp>>();
            for(int i=0;i<5;i++)futures.add(pool.submit(()->{go.await();return a2a("POST","/message:send",CALLER,msg);}));
            go.countDown();
            var responses=new ArrayList<Resp>();for(var f:futures)responses.add(f.get(25,TimeUnit.SECONDS));
            assertThat(responses).allMatch(x->x.status()==200);
            assertThat(responses.stream().map(x->x.field("$.task.id")).distinct()).hasSize(1);
            assertThat(responses.stream().map(x->x.field("$.task.contextId")).distinct()).hasSize(1);
            taskId=responses.getFirst().field("$.task.id");
        }
        assertThat(count("cp_task")).isEqualTo(1);assertThat(count("cp_dispatch")).isEqualTo(1);
        assertThat(count("cp_agent_message")).isEqualTo(1);
        String control=db.queryForObject("SELECT control_task_id FROM cp_agent_message",String.class);
        assertThat(taskId).isNotEqualTo(control);
        assertThat(a2a("GET","/tasks/"+control,CALLER,null).status()).isEqualTo(404);
        assertThat(a2a("GET","/tasks/"+taskId,OTHER,null).status()).isEqualTo(404);
        assertThat(a2a("GET","/tasks/"+taskId+"?historyLength=0",CALLER,null).field("$.history")).isEqualTo("[]");
        assertThat(a2a("GET","/tasks/"+taskId,CALLER,null).field("$.history[0].messageId")).isEqualTo("inbound-1");
        assertThat(a2a("POST","/message:send",CALLER,a2aMessage("inbound-1","artifact://changed@v1",true)).status()).isEqualTo(400);
        assertThat(a2a("POST","/message:send",CALLER,a2aMessage("inbound-1","graph artifact://sample@v1",true)).status()).isEqualTo(400);
        String wrongContext=json.writeValueAsString(Map.of("message",Map.of("messageId","continuation-1","role","ROLE_USER",
            "taskId",taskId,"contextId","wrong-context","parts",List.of(Map.of("text","artifact://sample@v1")))));
        assertThat(a2a("POST","/message:send",CALLER,wrongContext).status()).isEqualTo(400);
        assertThat(a2a("POST","/message:send",CALLER,wrongContext.replace(taskId,"nonexistent-task")).status()).isEqualTo(404);
        var contextOnly=json.writeValueAsString(Map.of("message",Map.of("messageId","continuation-2","role","ROLE_USER",
            "contextId","unknown-context","parts",List.of(Map.of("text","artifact://sample@v1")))));
        assertThat(a2a("POST","/message:send",CALLER,contextOnly).status()).isEqualTo(400);
        assertThat(count("cp_agent_message")).isEqualTo(1);assertThat(count("cp_dispatch")).isEqualTo(1);
        assertThat(count("cp_attempt")).isZero();assertThat(count("cp_inbox")).isZero();
        assertThat(count("cp_task")).isEqualTo(1);
        assertThat(request("POST","/v1/tasks",CALLER,submission("internal:a2a:"+GraphService.hash("inbound-1"),"artifact://sample@v1")).status()).isEqualTo(400);
        assertThat(a2a("POST","/message:send",OTHER,msg).field("$.task.id")).isNotEqualTo(taskId);
        assertThat(count("cp_agent_message")).isEqualTo(2);
    }

    @Test @Timeout(30) void subscribeSnapshotThenCatchupAndIndependentInboxAck()throws Exception{
        String id=a2a("POST","/message:send",CALLER,a2aMessage("subscribe","artifact://sample@v1",true)).field("$.task.id");
        try(var stream=subscribe("/tasks/"+id+":subscribe",null)){
            JsonNode first=nextFrame(stream);
            assertThat(first.path("task").path("status").path("state").asText()).isEqualTo("TASK_STATE_SUBMITTED");
            // Both transactions can commit before poll reads; source revisions must not be collapsed.
            var lease=claimM1();assertThat(finish(lease,m1Complete(lease)).status()).isEqualTo(200);
            var working=nextFrame(stream);var artifact=nextFrame(stream);var done=nextFrame(stream);
            assertThat(working.path("statusUpdate").path("status").path("state").asText()).isEqualTo("TASK_STATE_WORKING");
            assertThat(artifact.path("artifactUpdate").path("artifact").path("parts").get(0).path("text").asText()).isEqualTo("validated:artifact://sample@v1");
            assertThat(done.path("statusUpdate").path("status").path("state").asText()).isEqualTo("TASK_STATE_COMPLETED");
            assertThat(done.path("statusUpdate").path("taskId").asText()).isEqualTo(id);
            assertThat(nextFrame(stream)).isNull();
        }
        assertThat(a2a("GET","/tasks/"+id,CALLER,null).field("$.status.state")).isEqualTo("TASK_STATE_COMPLETED");
        var rejected=http.send(a2aRequest("POST","/tasks/"+id+":subscribe",CALLER,null,"1.0","text/event-stream"),HttpResponse.BodyHandlers.ofString());
        assertThat(rejected.statusCode()).isEqualTo(400);
        assertThat(JsonPath.read(rejected.body(),"$.error.details[0].reason").toString()).isEqualTo("UNSUPPORTED_OPERATION");
        var inbox=request("GET","/v1/agent-messages/inbox",CALLER,null);
        String delivery=inbox.field("$[0].deliveryId");
        assertThat(inbox.field("$[0].a2aTaskId")).isEqualTo(id);
        assertThat(inbox.field("$[0].acknowledged")).isEqualTo("false");
        assertThat(request("GET","/v1/agent-messages/inbox",OTHER,null).body()).isEqualTo("[]");
        assertThat(request("POST","/v1/agent-messages/inbox/"+delivery+":ack",OTHER,null).status()).isEqualTo(404);
        assertThat(request("POST","/v1/agent-messages/inbox/"+delivery+":ack",CALLER,null).field("$.acknowledged")).isEqualTo("true");
        assertThat(request("POST","/v1/agent-messages/inbox/"+delivery+":ack",CALLER,null).field("$.deliveryId")).isEqualTo(delivery);
        assertThat(request("GET","/v1/agent-messages/inbox",CALLER,null).body()).isEqualTo("[]");
        assertThat(request("GET","/v1/agent-messages/inbox?unacknowledgedOnly=false",CALLER,null).field("$[0].acknowledged")).isEqualTo("true");
        assertThat(count("cp_inbox")).isEqualTo(1);assertThat(count("cp_task")).isEqualTo(1);assertThat(count("cp_attempt")).isEqualTo(1);
    }

    @Test @Timeout(30) void disconnectedStreamResumesFromCurrentSnapshotWithoutNewTask()throws Exception{
        String message=a2aMessage("disconnect","artifact://sample@v1",true);
        String id;
        try(var initial=subscribe("/message:stream",message)){
            var first=nextFrame(initial);id=first.path("task").path("id").asText();
            assertThat(first.path("task").path("status").path("state").asText()).isEqualTo("TASK_STATE_SUBMITTED");
        }
        var lease=claimM1();
        try(var resumed=subscribe("/tasks/"+id+":subscribe",null)){
            var first=nextFrame(resumed);
            assertThat(first.path("task").path("status").path("state").asText()).isEqualTo("TASK_STATE_WORKING");
            assertThat(first.path("task").path("id").asText()).isEqualTo(id);
            assertThat(finish(lease,m1Complete(lease)).status()).isEqualTo(200);
            assertThat(nextFrame(resumed).has("artifactUpdate")).isTrue();
            assertThat(nextFrame(resumed).path("statusUpdate").path("status").path("state").asText()).isEqualTo("TASK_STATE_COMPLETED");
        }
        assertThat(a2a("POST","/message:send",CALLER,message).field("$.task.id")).isEqualTo(id);
        try(var completedReplay=subscribe("/message:stream",message)){
            var terminal=nextFrame(completedReplay);
            assertThat(terminal.path("task").path("id").asText()).isEqualTo(id);
            assertThat(terminal.path("task").path("status").path("state").asText()).isEqualTo("TASK_STATE_COMPLETED");
            assertThat(nextFrame(completedReplay)).isNull();
        }
        assertThat(count("cp_task")).isEqualTo(1);assertThat(count("cp_attempt")).isEqualTo(1);assertThat(count("cp_inbox")).isEqualTo(1);
    }

    @Test @Timeout(30) void blockingSendWaitsForWorkerAndReturnsTerminalArtifact()throws Exception{
        try(var pool=Executors.newSingleThreadExecutor()){
            String defaultBlocking=json.writeValueAsString(Map.of("message",Map.of("messageId","blocking","role","ROLE_USER",
                "parts",List.of(Map.of("text","artifact://sample@v1")))));
            var call=pool.submit(()->a2a("POST","/message:send",CALLER,defaultBlocking));
            for(int i=0;i<100&&count("cp_agent_message")==0;i++)Thread.sleep(20);
            assertThat(count("cp_agent_message")).isEqualTo(1);
            assertThat(call.isDone()).isFalse();
            var lease=claimM1();assertThat(finish(lease,m1Complete(lease)).status()).isEqualTo(200);
            var result=call.get(20,TimeUnit.SECONDS);
            assertThat(result.status()).isEqualTo(200);assertThat(result.field("$.task.status.state")).isEqualTo("TASK_STATE_COMPLETED");
            assertThat(result.field("$.task.artifacts[0].parts[0].text")).isEqualTo("validated:artifact://sample@v1");
        }
    }

    @Test @Timeout(40) void inboundGraphProjectsOnlyRootThroughRealOutboundA2aWorkers()throws Exception{
        String id=a2a("POST","/message:send",CALLER,a2aMessage("inbound-graph","graph artifact://sample@v1",true)).field("$.task.id");
        assertThat(count("cp_graph")).isEqualTo(1);
        try(var stream=subscribe("/tasks/"+id+":subscribe",null);var a=new Peer(true);var b=new Peer(false)){
            var first=nextFrame(stream);assertThat(first.path("task").path("status").path("state").asText()).isEqualTo("TASK_STATE_WORKING");
            var prep=claim();assertThat(finish(prep,local(prep)).status()).isEqualTo(200);
            var l=claim();var r=claim();var analysis=l.capabilityId().equals(GraphService.ANALYZE)?l:r;var validation=analysis==l?r:l;
            var client=new A2AWorkerClient(json,URI.create("http://127.0.0.1:"+port),WORKER);
            assertThat(finish(analysis,client.execute(analysis,a.registration())).status()).isEqualTo(200);
            assertThat(finish(validation,client.execute(validation,b.registration())).status()).isEqualTo(200);
            assertThat(count("cp_inbox")).isZero();
            var join=claim();assertThat(finish(join,local(join)).status()).isEqualTo(200);
            var artifact=nextFrame(stream);assertThat(artifact.path("artifactUpdate").path("taskId").asText()).isEqualTo(id);
            assertThat(artifact.path("artifactUpdate").path("artifact").path("parts").get(0).path("text").asText()).startsWith("combined:");
            assertThat(nextFrame(stream).path("statusUpdate").path("status").path("state").asText()).isEqualTo("TASK_STATE_COMPLETED");
            assertThat(nextFrame(stream)).isNull();
            assertThat(a.sends).hasValue(1);assertThat(b.sends).hasValue(1);
        }
        assertThat(count("cp_task")).isEqualTo(5);assertThat(count("cp_attempt")).isEqualTo(4);
        assertThat(count("cp_agent_message")).isEqualTo(1);assertThat(count("cp_inbox")).isEqualTo(1);
        assertThat(count("cp_a2a_interaction")).isEqualTo(2);
        String root=db.queryForObject("SELECT root_task_id FROM cp_graph",String.class);
        var trace=request("GET","/v1/tasks/"+root+"/trace",CALLER,null);
        assertThat(trace.status()).withFailMessage(trace.body()).isEqualTo(200);
        assertThat(trace.field("$.scope")).isEqualTo("GRAPH_ROOT");
        var body=json.readTree(trace.body());var sections=body.path("sections");
        assertThat(body.path("graphNodes").size()).isEqualTo(4);
        assertThat(body.path("graphEdges").size()).isEqualTo(4);
        assertThat(body.path("graphInputs").size()).isEqualTo(4);
        assertThat(sections.path("tasks").size()).isEqualTo(5);
        assertThat(sections.path("attempts").size()).isEqualTo(4);
        assertThat(sections.path("remoteDispatches").size()).isEqualTo(2);
        assertThat(sections.path("remoteObservations").size()).isGreaterThanOrEqualTo(4);
        assertThat(sections.path("inboxDeliveries").size()).isEqualTo(1);
        assertThat(trace.field("$.sections.agentMessages[0].a2a_task_id")).isEqualTo(id);
        assertThat(trace.field("$.sections.inboxDeliveries[0].control_task_id")).isEqualTo(root);
        String child=trace.field("$.sections.remoteDispatches[0].control_task_id");
        var childTrace=request("GET","/v1/tasks/"+child+"/trace",CALLER,null);
        assertThat(childTrace.field("$.scope")).isEqualTo("GRAPH_CHILD");
        assertThat(childTrace.field("$.graph.root_task_id")).isEqualTo(root);
        assertThat(json.readTree(childTrace.body()).path("sections").path("tasks").size()).isEqualTo(1);
        assertThat(json.readTree(childTrace.body()).path("graphNodes").size()).isZero();
        assertThat(request("GET","/v1/tasks/"+root+"/trace",OTHER,null).status()).isEqualTo(404);
        assertThat(trace.body()).doesNotContain("combined:","graph artifact://","payload_json","message_text","endpoint");
    }

    private Resp propose(String goal,String seed,List<Map<String,Object>> evidence,String token)throws Exception{
        return request("POST","/v1/plans:propose",token,json.writeValueAsString(Map.of("goalId",goal,"inputArtifactRef",seed,"evidenceRefs",evidence)));
    }
    private Resp admitPlan(String plan,String key,String actor)throws Exception{
        return request("POST","/v1/task-graphs:admit-plan",actor,json.writeValueAsString(Map.of("planId",plan,"submissionKey",key)));
    }
    private Map<String,Object> evidence(String artifact,int version){return Map.of("artifactId",artifact,"version",version);}
    @Test void goapProposalCompilesToParallelGraphAndReusesOnlyVerifiedArtifacts()throws Exception{
        String seed="artifact://sample@v1";
        Resp proposal=propose("goal.combined",seed,List.of(),CALLER);
        assertThat(proposal.status()).withFailMessage(proposal.body()).isEqualTo(201);
        String plan=proposal.field("$.planId");
        assertThat(proposal.field("$.proposal.outcome")).isEqualTo("FOUND");
        assertThat(proposal.field("$.proposal.totalCost")).isEqualTo("6");
        assertThat(proposal.field("$.snapshot.facts.validation")).isEqualTo("UNKNOWN");
        assertThat(count("cp_task")).isZero();assertThat(count("cp_dispatch")).isZero();
        assertThat(request("GET","/v1/plans/"+plan,OTHER,null).status()).isEqualTo(404);
        assertThat(admitPlan(plan,"other",OTHER).status()).isEqualTo(404);
        assertThat(propose("goal.combined",seed,List.of(),DENIED).status()).isEqualTo(403);
        Resp admitted=admitPlan(plan,"planned",CALLER);assertThat(admitted.status()).withFailMessage(admitted.body()).isEqualTo(201);
        String root=admitted.field("$.graph.rootTaskId"),graph=admitted.field("$.graph.graphId");
        assertThat(admitPlan(plan,"planned",CALLER).field("$.graph.graphId")).isEqualTo(graph);
        assertThat(admitPlan(plan,"duplicate-with-new-key",CALLER).status()).isEqualTo(409);
        assertThat(count("cp_graph_edge")).isEqualTo(4);assertThat(count("cp_plan_node")).isEqualTo(4);
        var prep=claim();assertThat(prep.capabilityId()).isEqualTo(GraphService.PREPARE);
        assertThat(finish(prep,local(prep)).status()).isEqualTo(200);
        String preparedArtifact=request("GET","/v1/tasks/"+prep.controlTaskId(),CALLER,null).field("$.artifactId");
        var left=claim();var right=claim();
        Lease analyze=left.capabilityId().equals(GraphService.ANALYZE)?left:right;
        Lease validate=left.capabilityId().equals(GraphService.VALIDATE)?left:right;
        var client=new A2AWorkerClient(json,URI.create("http://127.0.0.1:"+port),WORKER);
        try(var a=new Peer(true);var b=new Peer(false)){
            assertThat(finish(analyze,client.execute(analyze,a.registration())).status()).isEqualTo(200);
            assertThat(request("POST","/v1/worker-leases:acquire?profile=graph-v1",WORKER,null).status()).isEqualTo(204);
            assertThat(finish(validate,client.execute(validate,b.registration())).status()).isEqualTo(200);
        }
        String validationArtifact=request("GET","/v1/tasks/"+validate.controlTaskId(),CALLER,null).field("$.artifactId");
        var join=claim();assertThat(join.capabilityId()).isEqualTo(GraphService.COMBINE);assertThat(finish(join,local(join)).status()).isEqualTo(200);
        assertThat(request("GET","/v1/tasks/"+root,CALLER,null).field("$.status")).isEqualTo("COMPLETED");
        assertThat(count("cp_inbox")).isEqualTo(1);
        assertThat(request("GET","/v1/plans/"+plan,CALLER,null).field("$.snapshot.facts.validation")).isEqualTo("UNKNOWN");
        var refs=List.of(evidence(preparedArtifact,1),evidence(validationArtifact,1));
        assertThat(propose("goal.combined",seed,refs,OTHER).status()).isEqualTo(404);
        assertThat(propose("goal.combined","artifact://other@v1",refs,CALLER).status()).isEqualTo(404);
        assertThat(propose("goal.combined",seed,List.of(evidence(validationArtifact,2)),CALLER).status()).isEqualTo(404);
        var reuse=propose("goal.combined",seed,refs,CALLER);
        assertThat(reuse.field("$.proposal.totalCost")).isEqualTo("3");
        assertThat(reuse.field("$.snapshot.facts.validation")).isEqualTo("TRUE");
        var second=admitPlan(reuse.field("$.planId"),"reuse",CALLER);
        assertThat(second.status()).withFailMessage(second.body()).isEqualTo(201);
        assertThat(json.readTree(second.body()).path("graph").path("nodes").size()).isEqualTo(2);
        var next=claim();assertThat(next.capabilityId()).isEqualTo(GraphService.ANALYZE);
        assertThat(next.graphWork().inputs().getFirst().artifactId()).isEqualTo(preparedArtifact);
        try(var a=new Peer(true)){assertThat(finish(next,client.execute(next,a.registration())).status()).isEqualTo(200);}
        var combine=claim();assertThat(combine.capabilityId()).isEqualTo(GraphService.COMBINE);
        assertThat(combine.graphWork().inputs().stream().filter(x->x.name().equals("validation")).findFirst().orElseThrow().artifactId()).isEqualTo(validationArtifact);
        assertThat(finish(combine,local(combine)).status()).isEqualTo(200);
        assertThat(count("cp_attempt")).isEqualTo(6);assertThat(count("cp_inbox")).isEqualTo(2);
        var satisfied=propose("goal.validation",seed,List.of(evidence(validationArtifact,1)),CALLER);
        assertThat(satisfied.field("$.proposal.outcome")).isEqualTo("ALREADY_SATISFIED");
        assertThat(admitPlan(satisfied.field("$.planId"),"satisfied",CALLER).status()).isEqualTo(422);
        assertThat(count("cp_attempt")).isEqualTo(6);
    }

    @Test void staleCatalogRequiresReplanAndLocalAlternativeIsActuallyExecutable()throws Exception{
        String seed="artifact://sample@v1";
        var first=propose("goal.analysis",seed,List.of(),CALLER);
        assertThat(first.field("$.proposal.totalCost")).isEqualTo("3");
        db.update("UPDATE cp_planning_catalog SET enabled=false,revision=revision+1 WHERE action_id='analyze'");
        assertThat(admitPlan(first.field("$.planId"),"stale",CALLER).status()).isEqualTo(409);
        assertThat(count("cp_task")).isZero();
        var alt=propose("goal.analysis",seed,List.of(),CALLER);
        assertThat(alt.field("$.proposal.totalCost")).isEqualTo("9");
        assertThat(alt.field("$.proposal.proposedSteps[1].capabilityId")).isEqualTo(GraphService.ANALYZE_LOCAL);
        var graph=admitPlan(alt.field("$.planId"),"local-route",CALLER);
        assertThat(graph.status()).isEqualTo(201);
        var p=claim();assertThat(finish(p,local(p)).status()).isEqualTo(200);
        var a=claim();assertThat(a.capabilityId()).isEqualTo(GraphService.ANALYZE_LOCAL);
        assertThat(finish(a,local(a)).status()).isEqualTo(200);
        assertThat(request("GET","/v1/tasks/"+graph.field("$.graph.rootTaskId"),CALLER,null).field("$.status")).isEqualTo("COMPLETED");
        assertThat(count("cp_a2a_interaction")).isZero();assertThat(count("cp_attempt")).isEqualTo(2);
        db.update("UPDATE cp_planning_catalog SET enabled=false,revision=revision+1 WHERE action_id='analyze-local'");
        var unreachable=propose("goal.analysis",seed,List.of(),CALLER);
        assertThat(unreachable.field("$.proposal.outcome")).isEqualTo("UNREACHABLE");
        assertThat(admitPlan(unreachable.field("$.planId"),"no-route",CALLER).status()).isEqualTo(422);
    }
    @Test void forgedProposalCannotInjectUnregisteredGovernedCapability()throws Exception{
        var plan=propose("goal.analysis","artifact://sample@v1",List.of(),CALLER);String id=plan.field("$.planId");
        String stored=db.queryForObject("SELECT proposal_json FROM cp_plan_proposal WHERE plan_id=?",String.class,id);
        db.update("UPDATE cp_plan_proposal SET proposal_json=? WHERE plan_id=?",stored.replace("cap.analyze","cap.fixture-update"),id);
        assertThat(admitPlan(id,"forged",CALLER).status()).isEqualTo(422);
        assertThat(count("cp_task")).isZero();assertThat(count("cp_dispatch")).isZero();assertThat(count("cp_governed_action")).isZero();
    }
    @Test void admittedCapabilityRevisionChangeFencesExistingNodeEvenIfReenabled()throws Exception{
        var plan=propose("goal.analysis","artifact://sample@v1",List.of(),CALLER);
        var graph=admitPlan(plan.field("$.planId"),"revocation",CALLER);
        var p=claim();assertThat(finish(p,local(p)).status()).isEqualTo(200);
        db.update("UPDATE cp_planning_catalog SET enabled=false,revision=revision+1 WHERE action_id='analyze'");
        assertThat(request("POST","/v1/worker-leases:acquire?profile=graph-v1",WORKER,null).status()).isEqualTo(204);
        db.update("UPDATE cp_planning_catalog SET enabled=true,revision=revision+1 WHERE action_id='analyze'");
        assertThat(request("POST","/v1/worker-leases:acquire?profile=graph-v1",WORKER,null).status()).isEqualTo(204);
        assertThat(count("cp_attempt")).isEqualTo(1);
        assertThat(request("GET","/v1/task-graphs/"+graph.field("$.graph.graphId"),CALLER,null).field("$.nodes[?(@.nodeId=='analyze')].blockedReason")).contains("CAPABILITY_REVISION_CHANGED");
        assertThat(request("GET","/v1/tasks/"+graph.field("$.graph.rootTaskId"),CALLER,null).field("$.status")).isEqualTo("RUNNING");
        // Fresh proposal can use verified output of old completed prepare, without repeating it.
        String artifact=request("GET","/v1/tasks/"+p.controlTaskId(),CALLER,null).field("$.artifactId");
        var fresh=propose("goal.analysis","artifact://sample@v1",List.of(evidence(artifact,1)),CALLER);
        assertThat(fresh.field("$.proposal.totalCost")).isEqualTo("2");
        assertThat(admitPlan(fresh.field("$.planId"),"fresh",CALLER).status()).isEqualTo(201);
        Lease lease=claim();assertThat(lease.capabilityId()).isEqualTo(GraphService.ANALYZE);
        try(var a=new Peer(true)){
            var completion=new A2AWorkerClient(json,URI.create("http://127.0.0.1:"+port),WORKER).execute(lease,a.registration());
            db.update("UPDATE cp_planning_catalog SET enabled=false,revision=revision+1 WHERE action_id='analyze'");
            assertThat(finish(lease,completion).status()).isEqualTo(403);
        }
        assertThat(count("cp_artifact")).isEqualTo(1);assertThat(count("cp_a2a_interaction")).isZero();assertThat(count("cp_inbox")).isZero();
    }

    @Test void concurrentPlanAdmissionCreatesExactlyOneGraphAndDispatch() throws Exception{
        var plan=propose("goal.prepared","artifact://sample@v1",List.of(),CALLER);String id=plan.field("$.planId");
        var gate=new CountDownLatch(1);
        try(var pool=Executors.newFixedThreadPool(4)){
            List<Future<Resp>> calls=new ArrayList<>();
            for(int i=0;i<4;i++)calls.add(pool.submit(()->{gate.await();return admitPlan(id,"same-plan",CALLER);}));
            gate.countDown();List<Resp> result=new ArrayList<>();
            for(var call:calls)result.add(call.get(30,TimeUnit.SECONDS));
            assertThat(result.stream().filter(x->x.status()==201).count()).isEqualTo(1);
            assertThat(result).allMatch(x->x.status()==200||x.status()==201);
            assertThat(result.stream().map(x->x.field("$.graph.graphId")).distinct()).hasSize(1);
            assertThat(result.getFirst().field("$.graph.planId")).isEqualTo(id);
            assertThat(result.getFirst().field("$.graph.terminalNodeId")).isEqualTo("prepare");
        }
        assertThat(count("cp_graph")).isEqualTo(1);assertThat(count("cp_task")).isEqualTo(2);assertThat(count("cp_dispatch")).isEqualTo(1);
        var p=claim();assertThat(finish(p,local(p)).status()).isEqualTo(200);
        assertThat(count("cp_inbox")).isEqualTo(1);
    }

    @Autowired TransactionTemplate tx;
    @Autowired PlanningCatalog planningCatalog;
    @Autowired ConditionProvider conditionProvider;
    @Autowired FixturePolicy fixturePolicy;
    @Autowired PlanGraphCompiler planCompiler;
    @Autowired GraphService graphs;
    @Test void modelNotEnabledAndModelFixtureProposalUsesSameControlPlaneGate()throws Exception{
        var disabled=request("POST","/v1/plans:propose",CALLER,json.writeValueAsString(Map.of("goalId","goal.prepared",
            "inputArtifactRef","artifact://sample@v1","plannerKind","OPENAI_DIRECT")));
        assertThat(disabled.status()).isEqualTo(503);assertThat(count("cp_plan_proposal")).isZero();assertThat(count("cp_task")).isZero();
        var actor=new Principal("tenant-01","agent-01",PrincipalType.AGENT);
        var bogus=new OpenAiPlanner(json,"fixture-model",body->{
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            return OpenAiPlannerTest.response(json,"FOUND",List.of("combine"));
        });
        var service=new PlanService(db,tx,json,List.of(bogus),planningCatalog,conditionProvider,fixturePolicy,planCompiler,graphs);
        var bogusPlan=service.propose(actor,new PlanService.Propose("goal.combined","artifact://sample@v1",List.of(),"OPENAI_DIRECT"));
        assertThat(bogusPlan.metrics().modelCalls()).isEqualTo(1);
        assertThat(admitPlan(bogusPlan.planId(),"invalid-model-plan",CALLER).status()).isEqualTo(422);
        assertThat(count("cp_task")).isZero();assertThat(count("cp_dispatch")).isZero();
        var valid=new OpenAiPlanner(json,"fixture-model",body->{
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            return OpenAiPlannerTest.response(json,"FOUND",List.of("prepare"));
        });
        var validService=new PlanService(db,tx,json,List.of(valid),planningCatalog,conditionProvider,fixturePolicy,planCompiler,graphs);
        var p=validService.propose(actor,new PlanService.Propose("goal.prepared","artifact://sample@v1",List.of(),"OPENAI_DIRECT"));
        var stored=request("GET","/v1/plans/"+p.planId(),CALLER,null);
        assertThat(stored.field("$.plannerKind")).isEqualTo("OPENAI_DIRECT");assertThat(stored.field("$.metrics.inputTokens")).isEqualTo("123");
        var a=admitPlan(p.planId(),"valid-model-plan",CALLER);assertThat(a.status()).isEqualTo(201);
        var lease=claim();assertThat(finish(lease,local(lease)).status()).isEqualTo(200);
        assertThat(request("GET","/v1/tasks/"+a.field("$.graph.rootTaskId"),CALLER,null).field("$.status")).isEqualTo("COMPLETED");
        assertThat(count("cp_inbox")).isEqualTo(1);
    }

    private Resp replan(String graph,long revision,String actor)throws Exception{
        return request("POST","/v1/task-graphs/"+graph+":propose-replan",actor,json.writeValueAsString(Map.of("expectedGraphRevision",revision)));
    }
    private Resp patch(String graph,String plan,long revision,String key,String actor)throws Exception{
        return request("POST","/v1/task-graphs/"+graph+":apply-replan",actor,json.writeValueAsString(
            Map.of("planId",plan,"expectedGraphRevision",revision,"patchKey",key)));
    }
    private Resp plannedGraph(String goal,String key)throws Exception{
        var p=propose(goal,"artifact://sample@v1",List.of(),CALLER);
        assertThat(p.status()).isEqualTo(201);var a=admitPlan(p.field("$.planId"),key,CALLER);
        assertThat(a.status()).isEqualTo(201);return a;
    }
    @Test void replanKeepsRootCompletedFactsAndRetiresOnlyUndispatchedCandidates()throws Exception{
        var initial=plannedGraph("goal.combined","patch-root");
        String graph=initial.field("$.graph.graphId"),root=initial.field("$.graph.rootTaskId");
        var prep=claim();assertThat(prep.capabilityId()).isEqualTo(GraphService.PREPARE);
        Completion pre=local(prep);assertThat(finish(prep,pre).status()).isEqualTo(200);
        String preparedArtifact=request("GET","/v1/tasks/"+prep.controlTaskId(),CALLER,null).field("$.artifactId");
        String oldAnalyze=db.queryForObject("SELECT control_task_id FROM cp_graph_node WHERE graph_id=? AND node_id='analyze'",String.class,graph);
        db.update("UPDATE cp_planning_catalog SET enabled=false,revision=revision+1 WHERE action_id='analyze'");
        var validation=claim();assertThat(validation.capabilityId()).isEqualTo(GraphService.VALIDATE);
        try(var b=new Peer(false)){assertThat(finish(validation,new A2AWorkerClient(json,URI.create("http://127.0.0.1:"+port),WORKER).execute(validation,b.registration())).status()).isEqualTo(200);}
        String validationArtifact=request("GET","/v1/tasks/"+validation.controlTaskId(),CALLER,null).field("$.artifactId");
        long before=count("cp_task");
        assertThat(replan(graph,1,OTHER).status()).isEqualTo(404);
        var p=replan(graph,1,CALLER);assertThat(p.status()).withFailMessage(p.body()).isEqualTo(201);
        String plan=p.field("$.plan.planId");
        assertThat(p.field("$.plan.snapshot.facts.prepared")).isEqualTo("TRUE");
        assertThat(p.field("$.plan.snapshot.facts.validation")).isEqualTo("TRUE");
        assertThat(p.field("$.plan.proposal.totalCost")).isEqualTo("9");
        assertThat(json.readTree(p.body()).path("plan").path("proposal").path("proposedSteps").size()).isEqualTo(2);
        assertThat(count("cp_task")).isEqualTo(before);assertThat(admitPlan(plan,"new-root-forbidden",CALLER).status()).isEqualTo(409);
        assertThat(patch(graph,plan,1,"patch-1",OTHER).status()).isEqualTo(404);
        var revised=patch(graph,plan,1,"patch-1",CALLER);
        assertThat(revised.status()).withFailMessage(revised.body()).isEqualTo(201);
        assertThat(revised.field("$.graph.rootTaskId")).isEqualTo(root);
        assertThat(revised.field("$.graph.graphId")).isEqualTo(graph);
        assertThat(revised.field("$.graph.graphRevision")).isEqualTo("2");
        assertThat(revised.field("$.graph.planId")).isEqualTo(plan);
        assertThat(json.readTree(revised.body()).path("graph").path("history").size()).isEqualTo(2);
        assertThat(json.readTree(revised.body()).path("graph").path("retiredNodes").size()).isEqualTo(2); // old analyze and combine
        assertThat(request("GET","/v1/tasks/"+oldAnalyze,CALLER,null).field("$.status")).isEqualTo("CANCELED");
        assertThat(db.queryForObject("SELECT count(*) FROM cp_attempt WHERE control_task_id=?",Long.class,oldAnalyze)).isZero();
        assertThat(count("cp_graph")).isEqualTo(1);assertThat(count("cp_attempt")).isEqualTo(2);
        assertThat(patch(graph,plan,1,"patch-1",CALLER).field("$.replayed")).isEqualTo("true");
        assertThat(patch(graph,plan,1,"other-key",CALLER).status()).isEqualTo(409);
        assertThat(replan(graph,1,CALLER).status()).isEqualTo(409);
        assertThat(finish(prep,pre).field("$.replayed")).isEqualTo("true");
        Lease localAnalyze=claim();assertThat(localAnalyze.capabilityId()).isEqualTo(GraphService.ANALYZE_LOCAL);
        assertThat(localAnalyze.graphWork().nodeId()).isEqualTo("r2-analyze-local");
        assertThat(localAnalyze.graphWork().inputs().getFirst().artifactId()).isEqualTo(preparedArtifact);
        assertThat(request("POST","/v1/worker-leases:acquire?profile=graph-v1",WORKER,null).status()).isEqualTo(204);
        assertThat(finish(localAnalyze,local(localAnalyze)).status()).isEqualTo(200);
        Lease combine=claim();assertThat(combine.graphWork().nodeId()).isEqualTo("r2-combine");
        assertThat(combine.graphWork().inputs().stream().filter(x->x.name().equals("validation")).findFirst().orElseThrow().artifactId()).isEqualTo(validationArtifact);
        assertThat(finish(combine,local(combine)).status()).isEqualTo(200);
        assertThat(request("GET","/v1/tasks/"+root,CALLER,null).field("$.status")).isEqualTo("COMPLETED");
        assertThat(request("GET","/v1/tasks/"+root,CALLER,null).field("$.revision")).isEqualTo("4");
        assertThat(count("cp_graph")).isEqualTo(1);assertThat(count("cp_attempt")).isEqualTo(4);assertThat(count("cp_inbox")).isEqualTo(1);
        assertThat(count("cp_a2a_interaction")).isEqualTo(1);
        assertThat(patch(graph,plan,1,"patch-1",CALLER).field("$.graph.status")).isEqualTo("COMPLETED");
        assertThat(replan(graph,2,CALLER).status()).isEqualTo(409);
        var trace=request("GET","/v1/tasks/"+root+"/trace",CALLER,null);
        assertThat(trace.status()).withFailMessage(trace.body()).isEqualTo(200);
        assertThat(trace.field("$.graph.graph_revision")).isEqualTo("2");
        assertThat(json.readTree(trace.body()).path("graphRevisions").size()).isEqualTo(2);
        assertThat(trace.field("$.graphRevisions[1].plan_id")).isEqualTo(plan);
        assertThat(trace.body()).contains(oldAnalyze,"retired_revision").doesNotContain("proposal_json","snapshot_json","evidence_json");
    }

    @Test void concurrentReplansHaveOneWinnerAndCanReplanAgainWithoutRepeatingPrepare()throws Exception{
        var initial=plannedGraph("goal.analysis","race-patch");String graph=initial.field("$.graph.graphId"),root=initial.field("$.graph.rootTaskId");
        Lease prepare=claim();assertThat(finish(prepare,local(prepare)).status()).isEqualTo(200);
        db.update("UPDATE cp_planning_catalog SET enabled=false,revision=revision+1 WHERE action_id='analyze'");
        String first=replan(graph,1,CALLER).field("$.plan.planId"),second=replan(graph,1,CALLER).field("$.plan.planId");
        var gate=new CountDownLatch(1);
        try(var pool=Executors.newFixedThreadPool(2)){
            var a=pool.submit(()->{gate.await();return patch(graph,first,1,"race-a",CALLER);});
            var b=pool.submit(()->{gate.await();return patch(graph,second,1,"race-b",CALLER);});
            gate.countDown();
            assertThat(Set.of(a.get(30,TimeUnit.SECONDS).status(),b.get(30,TimeUnit.SECONDS).status())).containsExactlyInAnyOrder(201,409);
        }
        assertThat(count("cp_graph")).isEqualTo(1);assertThat(count("cp_graph_revision_history")).isEqualTo(2);
        assertThat(count("cp_attempt")).isEqualTo(1);
        // Revision 3 can make a new explicit selection after the remote capability is re-enabled.
        db.update("UPDATE cp_planning_catalog SET enabled=true,revision=revision+1 WHERE action_id='analyze'");
        var next=replan(graph,2,CALLER);assertThat(next.field("$.plan.proposal.totalCost")).isEqualTo("2");
        var patched=patch(graph,next.field("$.plan.planId"),2,"third",CALLER);
        assertThat(patched.status()).isEqualTo(201);assertThat(patched.field("$.graph.graphRevision")).isEqualTo("3");
        assertThat(count("cp_graph_revision_history")).isEqualTo(3);assertThat(count("cp_attempt")).isEqualTo(1);
        var lease=claim();assertThat(lease.graphWork().nodeId()).isEqualTo("r3-analyze");
        try(var a=new Peer(true)){assertThat(finish(lease,new A2AWorkerClient(json,URI.create("http://127.0.0.1:"+port),WORKER).execute(lease,a.registration())).status()).isEqualTo(200);}
        assertThat(request("GET","/v1/tasks/"+root,CALLER,null).field("$.revision")).isEqualTo("5");
        assertThat(count("cp_attempt")).isEqualTo(2);assertThat(count("cp_inbox")).isEqualTo(1);
    }

    @Test void unchangedGraphRevisionDoesNotMeanUnchangedCompletedEvidence()throws Exception{
        var initial=plannedGraph("goal.analysis","new-evidence");String graph=initial.field("$.graph.graphId");
        Lease prepare=claim();
        String p=replan(graph,1,CALLER).field("$.plan.planId");
        assertThat(finish(prepare,local(prepare)).status()).isEqualTo(200);
        var stale=patch(graph,p,1,"stale-evidence",CALLER);
        assertThat(stale.status()).isEqualTo(409);
        assertThat(stale.body()).containsIgnoringCase("evidence changed");
        assertThat(count("cp_graph_revision_history")).isEqualTo(1);
        assertThat(db.queryForObject("SELECT count(*) FROM cp_task WHERE status='CANCELED'",Long.class)).isZero();
        assertThat(count("cp_attempt")).isEqualTo(1);
    }

    @Test void runningEvenExpiredAttemptCannotBeReplacedWithoutReconciliation()throws Exception{
        var initial=plannedGraph("goal.prepared","running");String graph=initial.field("$.graph.graphId");
        Lease running=claim();
        db.update("UPDATE cp_attempt SET expires_at=clock_timestamp()-interval '1 second' WHERE attempt_id=?",running.attemptId());
        var p=replan(graph,1,CALLER);
        assertThat(p.status()).isEqualTo(201);
        var rejected=patch(graph,p.field("$.plan.planId"),1,"running-denied",CALLER);
        assertThat(rejected.status()).isEqualTo(409);assertThat(rejected.body()).containsIgnoringCase("reconcile");
        assertThat(count("cp_graph_revision_history")).isEqualTo(1);
        assertThat(count("cp_attempt")).isEqualTo(1);
        assertThat(request("GET","/v1/tasks/"+running.controlTaskId(),CALLER,null).field("$.status")).isEqualTo("RUNNING");
    }

    @Test void patchDoesNotDeadlockWorkerDispatchRowLock()throws Exception{
        var initial=plannedGraph("goal.prepared","dispatch-race");String graph=initial.field("$.graph.graphId");
        String plan=replan(graph,1,CALLER).field("$.plan.planId");
        String pending=db.queryForObject("SELECT control_task_id FROM cp_graph_node WHERE graph_id=?",String.class,graph);
        var held=new CountDownLatch(1);var release=new CountDownLatch(1);
        try(var pool=Executors.newSingleThreadExecutor()){
            var locker=pool.submit(()->tx.executeWithoutResult(s->{
                db.queryForObject("SELECT consumed FROM cp_dispatch WHERE control_task_id=? FOR UPDATE",Boolean.class,pending);
                held.countDown();
                try{if(!release.await(10,TimeUnit.SECONDS))throw new IllegalStateException("test latch timed out");}
                catch(InterruptedException e){Thread.currentThread().interrupt();throw new IllegalStateException(e);}
            }));
            assertThat(held.await(5,TimeUnit.SECONDS)).isTrue();
            try{
                var rejected=patch(graph,plan,1,"busy",CALLER);
                assertThat(rejected.status()).withFailMessage(rejected.body()).isEqualTo(409);
                assertThat(rejected.body()).containsIgnoringCase("worker transition");
            }finally{release.countDown();}
            locker.get(10,TimeUnit.SECONDS);
        }
        assertThat(count("cp_graph_revision_history")).isEqualTo(1);
        assertThat(request("GET","/v1/tasks/"+pending,CALLER,null).field("$.status")).isEqualTo("ACCEPTED");
        // Same plan can now be safely applied, no prior operation committed.
        assertThat(patch(graph,plan,1,"busy",CALLER).status()).isEqualTo(201);
        assertThat(request("GET","/v1/tasks/"+pending,CALLER,null).field("$.status")).isEqualTo("CANCELED");
    }

    @Test void replanCannotApplyWithChangedCatalogOrTamperedCapability()throws Exception{
        var initial=plannedGraph("goal.analysis","patch-catalog");String graph=initial.field("$.graph.graphId");
        var prep=claim();assertThat(finish(prep,local(prep)).status()).isEqualTo(200);
        var p=replan(graph,1,CALLER);String id=p.field("$.plan.planId");
        db.update("UPDATE cp_planning_catalog SET enabled=false,revision=revision+1 WHERE action_id='analyze'");
        assertThat(patch(graph,id,1,"stale-catalog",CALLER).status()).isEqualTo(409);
        var fresh=replan(graph,1,CALLER);String altered=fresh.field("$.plan.planId");
        String raw=db.queryForObject("SELECT proposal_json FROM cp_plan_proposal WHERE plan_id=?",String.class,altered);
        db.update("UPDATE cp_plan_proposal SET proposal_json=? WHERE plan_id=?",raw.replace("cap.analyze-local","cap.fixture-update"),altered);
        assertThat(patch(graph,altered,1,"tamper",CALLER).status()).isEqualTo(422);
        assertThat(count("cp_graph_revision_history")).isEqualTo(1);
        assertThat(db.queryForObject("SELECT count(*) FROM cp_graph_node WHERE retired_revision IS NOT NULL",Long.class)).isZero();
        assertThat(count("cp_attempt")).isEqualTo(1);assertThat(count("cp_governed_action")).isZero();
    }
}
