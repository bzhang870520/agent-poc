package io.agentpoc;

import com.jayway.jsonpath.JsonPath;
import com.sun.net.httpserver.HttpServer;
import io.agentpoc.a2a.A2AWorkerClient;
import io.agentpoc.a2a.A2AWorkerClient.RegisteredPeer;
import io.agentpoc.domain.Contracts.*;
import io.agentpoc.graph.GraphService;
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
import java.net.URI;
import java.net.http.*;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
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
        try { return EmbeddedPostgres.builder().start(); }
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
        r.add("poc.denied-token",()->DENIED);
    }
    @BeforeEach void clean(){
        db.execute("TRUNCATE cp_task CASCADE");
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
        volatile boolean wrongContext;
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
                assertThat(input.path("message").path("messageId").asText()).isNotBlank();
                String prepared=input.path("message").path("parts").get(0).path("text").asText();
                assertThat(prepared).isEqualTo("prepared:artifact://sample@v1");
                if(taskResponse) respond(x,Map.of("task",Map.of("id","peer-task-1","contextId","peer-context-1",
                       "status",Map.of("state","TASK_STATE_WORKING"))));
                else respond(x,Map.of("message",Map.of("messageId","peer-message-1","contextId","peer-context-1","role","ROLE_AGENT",
                       "parts",List.of(Map.of("text","checked:"+prepared)))));
            });
            server.createContext("/tasks/peer-task-1",x->{
                gets.incrementAndGet();assertThat(x.getRequestMethod()).isEqualTo("GET");
                respond(x,Map.of("id","peer-task-1","contextId",wrongContext?"wrong":"peer-context-1","status",Map.of("state","TASK_STATE_COMPLETED"),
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
        var client=new A2AWorkerClient(json);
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
        var client=new A2AWorkerClient(json);
        try(var invalid=new Peer(true)){
            invalid.wrongContext=true;
            org.junit.jupiter.api.Assertions.assertThrows(IOException.class,()->client.execute(analysis,invalid.registration()));
            assertThat(count("cp_a2a_interaction")).isZero();
        }
        // Independent healthy endpoint fixture, not a production retry of an unknown outcome.
        try(var a=new Peer(true);var b=new Peer(false);var pool=Executors.newFixedThreadPool(2)){
            Completion ar=client.execute(analysis,a.registration()),br=client.execute(validation,b.registration());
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
}
