package io.agentpoc;

import com.jayway.jsonpath.JsonPath;
import io.agentpoc.domain.Contracts.*;
import io.agentpoc.worker.*;
import io.agentpoc.a2a.A2AWorkerClient;
import io.agentpoc.a2a.A2ADispatchService;
import io.agentpoc.graph.GraphService;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;
import io.agentpoc.worker.WorkerGateway.*;
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.ObjectMapper;
import java.io.*;
import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import static org.assertj.core.api.Assertions.assertThat;
import static io.agentpoc.worker.WorkerGateway.*;

@SpringBootTest(webEnvironment=SpringBootTest.WebEnvironment.RANDOM_PORT)
class WorkerGatewayIntegrationTest {
    static final String W1="m9-worker-a",W2="m9-worker-b",W4="m10-worker-remote",CALLER="m9-agent-a",OTHER="m9-agent-b";
    static final String BASE="/v1/worker-gateway/registrations";
    private static final EmbeddedPostgres PG=startPg();
    private static EmbeddedPostgres startPg(){try{return EmbeddedPostgres.builder().setServerConfig("unix_socket_directories","").start();}catch(IOException e){throw new ExceptionInInitializerError(e);}}
    @DynamicPropertySource static void props(DynamicPropertyRegistry r){
        r.add("spring.datasource.url",()->PG.getJdbcUrl("postgres","postgres"));
        r.add("spring.datasource.username",()->"postgres");r.add("spring.datasource.password",()->"");
        r.add("poc.caller-token",()->CALLER);r.add("poc.other-token",()->OTHER);r.add("poc.denied-token",()->"m9-denied");
        r.add("poc.worker-remote-token",()->W4);r.add("poc.worker-token",()->W1);r.add("poc.worker-b-token",()->W2);r.add("poc.openai.enabled",()->false);
        r.add("poc.worker-gateway.required",()->true);
    }
    @Autowired JdbcTemplate db;@Autowired ObjectMapper json;@LocalServerPort int port;
    final HttpClient http=HttpClient.newHttpClient();
    @BeforeEach void clear(){db.execute("TRUNCATE cp_task,cp_plan_proposal,cp_workspace,cp_worker_slot CASCADE");}
    @AfterAll static void close()throws IOException{PG.close();}
    record Response(int status,String body){String field(String path){return JsonPath.read(body,path).toString();}}
    private HttpRequest req(String method,String path,String token,Object payload,String accept){
        var b=HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+port+path)).timeout(Duration.ofSeconds(25))
            .header("Authorization","Bearer "+token).header("Accept",accept);
        if(path.startsWith("/message:")||path.startsWith("/tasks/"))b.header("A2A-Version","1.0");
        if(payload!=null)b.header("Content-Type","application/json");
        return b.method(method,payload==null?HttpRequest.BodyPublishers.noBody():HttpRequest.BodyPublishers.ofString(json.writeValueAsString(payload))).build();
    }
    Response call(String method,String path,String token,Object payload)throws Exception{
        var r=http.send(req(method,path,token,payload,"application/json"),HttpResponse.BodyHandlers.ofString());return new Response(r.statusCode(),r.body());
    }
    Response post(String path,String token,Object body)throws Exception{return call("POST",path,token,body);}
    <T>T read(Response response,Class<T> type)throws Exception{assertThat(response.status()).withFailMessage(response.body()).isEqualTo(200);return json.readValue(response.body(),type);}
    Registration register(String token,String instance,String kind)throws Exception{return read(post(BASE,token,new Register(instance,kind,VERSION)),Registration.class);}
    String path(Registration r){return BASE+"/"+r.registrationId();}
    String attemptPath(Registration r,ManagedLease l){return path(r)+"/leases/"+l.lease().attemptId();}
    ManagedLease acquire(Registration r,String token,String key)throws Exception{return read(post(path(r)+"/leases:acquire",token,new Claim(key)),ManagedLease.class);}
    ManagedLease reclaim(Registration r,String token,String key,ManagedLease old)throws Exception{
        return read(post(path(r)+"/leases:reclaim",token,new Reclaim(key,old.lease().attemptId(),old.lease().leaseEpoch())),ManagedLease.class);
    }
    CompletionReceipt complete(Registration r,String token,ManagedLease l,Completion c)throws Exception{
        return read(post(attemptPath(r,l)+"/events",token,c),CompletionReceipt.class);
    }
    String task(String token,String key)throws Exception{
        var r=post("/v1/tasks",token,new CreateTask("cap.validate-artifact","1.0.0","artifact://sample@v1",key));
        assertThat(r.status()).isEqualTo(201);return r.field("$.task.controlTaskId");
    }
    long count(String table){return db.queryForObject("SELECT count(*) FROM "+table,Long.class);}
    void expireReg(Registration r){db.update("UPDATE cp_worker_registration SET expires_at=clock_timestamp()-interval '1 second' WHERE registration_id=?",r.registrationId());}
    void expireLease(ManagedLease l){db.update("UPDATE cp_attempt SET expires_at=clock_timestamp()-interval '1 second' WHERE attempt_id=?",l.lease().attemptId());}

    @Test void registrationTrustAndConnectionGenerationFencing()throws Exception{
        assertThat(post(BASE,CALLER,new Register("a",DIRECT,VERSION)).status()).isEqualTo(403);
        assertThat(post(BASE,W1,new Register("a",PROCESS,VERSION)).status()).isEqualTo(403);
        assertThat(post(BASE,W1,new Register("a",DIRECT,"999")).status()).isEqualTo(400);
        Registration a=register(W1,"instance-a",DIRECT);
        assertThat(register(W1,"instance-a",DIRECT)).isEqualTo(a);
        assertThat(a.generation()).isEqualTo(1);
        assertThat(post(BASE,W1,new Register("instance-new",DIRECT,VERSION)).status()).isEqualTo(409);
        Registration b=register(W2,"instance-b",PROCESS);
        assertThat(post(path(a)+":heartbeat",W2,new Heartbeat(1)).status()).isEqualTo(404);
        Registration beat=read(post(path(a)+":heartbeat",W1,new Heartbeat(1)),Registration.class);
        assertThat(beat.expiresAt()).isAfterOrEqualTo(a.expiresAt());
        Registration heartbeatReplay=read(post(path(a)+":heartbeat",W1,new Heartbeat(1)),Registration.class);assertThat(heartbeatReplay).isEqualTo(beat);
        assertThat(post(path(a)+":heartbeat",W1,new Heartbeat(3)).status()).isEqualTo(409);
        expireReg(a);assertThat(post(path(a)+":heartbeat",W1,new Heartbeat(2)).status()).isEqualTo(409);
        assertThat(post(BASE,W1,new Register("instance-a",DIRECT,VERSION)).status()).isEqualTo(409);
        Registration replacement=register(W1,"instance-new",DIRECT);
        assertThat(replacement.generation()).isEqualTo(2);
        assertThat(replacement.registrationId()).isNotEqualTo(a.registrationId());
        assertThat(post(path(a)+"/leases:acquire",W1,new Claim("old")).status()).isEqualTo(409);
        assertThat(count("cp_worker_registration")).isEqualTo(3);
        assertThat(count("cp_task")).isZero();
        assertThat(b.runtimeKind()).isEqualTo(PROCESS);
    }

    @Test void concurrentClaimCapacityAndTwoSessionsShareScopedWorkspace()throws Exception{
        task(CALLER,"one");task(CALLER,"two");
        Registration a=register(W1,"instance-a",DIRECT);
        assertThat(post("/v1/worker-leases:acquire",W1,null).status()).isEqualTo(403);
        ManagedLease first;
        try(var pool=Executors.newFixedThreadPool(4)){
            var gate=new CountDownLatch(1);var jobs=new ArrayList<Future<ManagedLease>>();
            for(int i=0;i<4;i++)jobs.add(pool.submit(()->{gate.await();return acquire(a,W1,"same-claim");}));
            gate.countDown();var results=new ArrayList<ManagedLease>();for(var j:jobs)results.add(j.get(25,TimeUnit.SECONDS));
            assertThat(results.stream().filter(x->!x.replayed()).count()).isEqualTo(1);
            assertThat(results.stream().map(x->x.lease().attemptId()).distinct()).hasSize(1);
            assertThat(results.stream().map(x->x.binding().bindingId()).distinct()).hasSize(1);
            first=results.getFirst();
        }
        assertThat(count("cp_attempt")).isEqualTo(1);assertThat(count("cp_runtime_session")).isEqualTo(1);
        assertThat(post(path(a)+"/leases:acquire",W1,new Claim("capacity")).status()).isEqualTo(409);
        assertThat((Long)db.queryForObject("SELECT count(*) FROM cp_task WHERE status='ACCEPTED'",Long.class)).isEqualTo(1);
        Completion c=new InProcessToolRuntime().execute(first);
        assertThat(post("/v1/executions/"+first.lease().attemptId()+"/events",W1,c).status()).isEqualTo(403);
        assertThat(post(attemptPath(a,first)+"/events",W2,c).status()).isEqualTo(404);
        assertThat(complete(a,W1,first,c).taskRevision()).isEqualTo(3);
        assertThat(complete(a,W1,first,c).replayed()).isTrue();
        var second=acquire(a,W1,"next-claim");
        assertThat(second.binding().sessionId()).isNotEqualTo(first.binding().sessionId());
        assertThat(second.binding().workspaceId()).isEqualTo(first.binding().workspaceId());
        assertThat(second.binding().workspaceAccess()).isEqualTo("READ_ONLY");
        complete(a,W1,second,new InProcessToolRuntime().execute(second));
        task(OTHER,"different-owner");
        var third=acquire(a,W1,"other-claim");
        assertThat(third.binding().workspaceId()).isNotEqualTo(first.binding().workspaceId());
        complete(a,W1,third,new InProcessToolRuntime().execute(third));
        assertThat(count("cp_runtime_session")).isEqualTo(3);assertThat(count("cp_workspace")).isEqualTo(2);
        assertThat(count("cp_artifact")).isEqualTo(3);assertThat(count("cp_inbox")).isEqualTo(3);
        assertThat(post(path(a)+"/leases:acquire",W1,new Claim("no-task")).status()).isEqualTo(204);
    }

    @Test @Timeout(30) void a2aTaskSurvivesWorkerLossAndSwitchesToRealSubprocessRuntime()throws Exception{
        var send=post("/message:send",CALLER,Map.of("message",Map.of("messageId","runtime-rebind","role","ROLE_USER",
            "parts",List.of(Map.of("text","artifact://sample@v1"))),"configuration",Map.of("returnImmediately",true)));
        assertThat(send.status()).isEqualTo(200);String aid=send.field("$.task.id");
        var a=register(W1,"instance-a",DIRECT);var b=register(W2,"instance-b",PROCESS);
        var first=acquire(a,W1,"first");
        assertThat(post(path(b)+"/leases:reclaim",W2,new Reclaim("replace",first.lease().attemptId(),1)).status()).isEqualTo(409);
        var stream=http.send(req("POST","/tasks/"+aid+":subscribe",CALLER,null,"text/event-stream"),HttpResponse.BodyHandlers.ofInputStream());
        assertThat(stream.statusCode()).isEqualTo(200);
        try(var reader=new BufferedReader(new InputStreamReader(stream.body()))){
            assertThat(next(reader).path("task").path("status").path("state").asText()).isEqualTo("TASK_STATE_WORKING");
            var late=new InProcessToolRuntime().execute(first); // computed read-only result, not yet accepted
            expireReg(a); // attempt lease remains unexpired
            assertThat((Boolean)db.queryForObject("SELECT expires_at>clock_timestamp() FROM cp_attempt WHERE attempt_id=?",Boolean.class,first.lease().attemptId())).isTrue();
            assertThat(post(attemptPath(a,first)+"/events",W1,late).status()).isEqualTo(409);
            ManagedLease second=reclaim(b,W2,"replace",first);
            assertThat(second.lease().controlTaskId()).isEqualTo(first.lease().controlTaskId());
            assertThat(second.lease().leaseEpoch()).isEqualTo(2);
            assertThat(second.binding().runtimeKind()).isEqualTo(PROCESS);
            assertThat(second.binding().sessionId()).isEqualTo(first.binding().sessionId());
            assertThat(second.binding().workspaceId()).isEqualTo(first.binding().workspaceId());
            assertThat(second.binding().recoveryMode()).isEqualTo("REBUILD_FROM_IMMUTABLE_INPUT");
            var replay=reclaim(b,W2,"replace",first);
            assertThat(replay.lease().attemptId()).isEqualTo(second.lease().attemptId());assertThat(replay.replayed()).isTrue();
            assertThat(post(attemptPath(a,first)+"/events",W1,late).status()).isEqualTo(409);
            assertThat(post(attemptPath(a,first)+":heartbeat",W1,new LeaseHeartbeat(1,1)).status()).isEqualTo(409);
            Assertions.assertThrows(IOException.class,()->new InProcessToolRuntime().execute(second));
            var c=new JavaSubprocessRuntime().execute(second);
            assertThat(c.result()).isEqualTo(late.result());
            assertThat(complete(b,W2,second,c).taskRevision()).isEqualTo(4);
            assertThat(next(reader).path("statusUpdate").path("status").path("state").asText()).isEqualTo("TASK_STATE_WORKING");
            assertThat(next(reader).path("artifactUpdate").path("taskId").asText()).isEqualTo(aid);
            assertThat(next(reader).path("statusUpdate").path("status").path("state").asText()).isEqualTo("TASK_STATE_COMPLETED");
            assertThat(next(reader)).isNull();
            assertThat(complete(b,W2,second,c).replayed()).isTrue();
        }
        assertThat(count("cp_task")).isEqualTo(1);assertThat(count("cp_attempt")).isEqualTo(2);
        assertThat(count("cp_worker_execution_binding")).isEqualTo(2);assertThat(count("cp_runtime_session")).isEqualTo(1);
        assertThat(count("cp_workspace")).isEqualTo(1);assertThat(count("cp_artifact")).isEqualTo(1);assertThat(count("cp_inbox")).isEqualTo(1);
        assertThat(call("GET","/tasks/"+aid,CALLER,null).field("$.status.state")).isEqualTo("TASK_STATE_COMPLETED");
        assertThat(call("GET","/v1/agent-messages/inbox",CALLER,null).field("$[0].a2aTaskId")).isEqualTo(aid);
    }
    private tools.jackson.databind.JsonNode next(BufferedReader r)throws Exception{
        for(String line;(line=r.readLine())!=null;)if(line.startsWith("data:"))return json.readTree(line.substring(5).strip());
        return null;
    }

    @Test void independentLeaseHeartbeatReleaseAndReclaimNeverRevivesOldEpoch()throws Exception{
        String task=task(CALLER,"release");
        var a=register(W1,"instance-a",DIRECT);var b=register(W2,"instance-b",PROCESS);
        var first=acquire(a,W1,"one");
        var heart=read(post(attemptPath(a,first)+":heartbeat",W1,new LeaseHeartbeat(1,1)),LeaseStatus.class);
        assertThat(heart.heartbeatSequence()).isEqualTo(1);
        assertThat(heart.expiresAt()).isAfterOrEqualTo(first.lease().expiresAt());
        LeaseStatus leaseReplay=read(post(attemptPath(a,first)+":heartbeat",W1,new LeaseHeartbeat(1,1)),LeaseStatus.class);assertThat(leaseReplay).isEqualTo(heart);
        assertThat(post(attemptPath(a,first)+":heartbeat",W1,new LeaseHeartbeat(2,2)).status()).isEqualTo(409);
        assertThat(post(attemptPath(a,first)+":heartbeat",W1,new LeaseHeartbeat(1,3)).status()).isEqualTo(409);
        var reg=read(post(path(a)+":heartbeat",W1,new Heartbeat(1)),Registration.class);
        assertThat(reg.heartbeatSequence()).isEqualTo(1);
        assertThat((Long)db.queryForObject("SELECT heartbeat_seq FROM cp_worker_execution_binding WHERE attempt_id=?",Long.class,first.lease().attemptId())).isEqualTo(1);
        // Lease expiry is independent of the still-live Worker registration.
        expireLease(first);
        assertThat(post(attemptPath(a,first)+":heartbeat",W1,new LeaseHeartbeat(1,2)).status()).isEqualTo(409);
        var second=reclaim(b,W2,"two",first);
        assertThat(read(post(attemptPath(b,second)+":release",W2,new Release(2)),LeaseStatus.class).state()).isEqualTo("EXPIRED");
        assertThat(post(attemptPath(b,second)+":heartbeat",W2,new LeaseHeartbeat(2,1)).status()).isEqualTo(409);
        var third=reclaim(a,W1,"three",second);
        assertThat(third.lease().leaseEpoch()).isEqualTo(3);
        assertThat(third.binding().sessionId()).isEqualTo(first.binding().sessionId());
        assertThat(third.binding().workspaceId()).isEqualTo(first.binding().workspaceId());
        assertThat(post(attemptPath(b,second)+"/events",W2,new JavaSubprocessRuntime().execute(second)).status()).isEqualTo(409);
        assertThat(complete(a,W1,third,new InProcessToolRuntime().execute(third)).taskRevision()).isEqualTo(5);
        assertThat(call("GET","/v1/tasks/"+task,CALLER,null).field("$.status")).isEqualTo("COMPLETED");
        assertThat(count("cp_attempt")).isEqualTo(3);assertThat(count("cp_workspace")).isEqualTo(1);
        assertThat(count("cp_artifact")).isEqualTo(1);assertThat(count("cp_inbox")).isEqualTo(1);
    }

    @Test void concurrentReclaimOnlyOneEpochAndLegacyGraphCannotUseGenericRecovery()throws Exception{
        task(CALLER,"contended");var a=register(W1,"instance-a",DIRECT);var b=register(W2,"instance-b",PROCESS);
        var first=acquire(a,W1,"first");expireReg(a);
        var newer=register(W1,"instance-a-restarted",DIRECT);
        try(var pool=Executors.newFixedThreadPool(2)){
            var gate=new CountDownLatch(1);
            var left=pool.submit(()->{gate.await();return post(path(newer)+"/leases:reclaim",W1,new Reclaim("left",first.lease().attemptId(),1));});
            var right=pool.submit(()->{gate.await();return post(path(b)+"/leases:reclaim",W2,new Reclaim("right",first.lease().attemptId(),1));});
            gate.countDown();
            assertThat(List.of(left.get(25,TimeUnit.SECONDS).status(),right.get(25,TimeUnit.SECONDS).status())).containsExactlyInAnyOrder(200,409);
        }
        assertThat(count("cp_attempt")).isEqualTo(2);assertThat(count("cp_worker_execution_binding")).isEqualTo(2);
        assertThat((Long)db.queryForObject("SELECT count(*) FROM cp_attempt WHERE status='RUNNING'",Long.class)).isEqualTo(1);
        // Legacy graph has its own specialized recovery policy; no generic managed takeover.
        assertThat(post("/v1/task-graphs",CALLER,Map.of("submissionKey","graph","inputArtifactRef","artifact://sample@v1")).status()).isEqualTo(201);
        assertThat(post("/v1/worker-leases:acquire?profile=graph-v1",W2,null).status()).isEqualTo(403);
        assertThat(post(path(b)+"/leases:acquire",W2,new Claim("unsupported",LOCAL_GRAPH)).status()).isEqualTo(403);
        assertThat(count("cp_worker_execution_binding")).isEqualTo(2);
    }
    private ManagedLease acquireProfile(Registration r,String token,String key,String profile)throws Exception{
        return read(post(path(r)+"/leases:acquire",token,new Claim(key,profile)),ManagedLease.class);
    }
    private String inboundGraph(String key)throws Exception{
        var send=post("/message:send",CALLER,Map.of("message",Map.of("messageId",key,"role","ROLE_USER",
            "parts",List.of(Map.of("text","graph artifact://sample@v1"))),"configuration",Map.of("returnImmediately",true)));
        assertThat(send.status()).isEqualTo(200);return send.field("$.task.id");
    }
    private class Peer implements AutoCloseable{
        final HttpServer server;final String endpoint;final String capability,agent,skill;final AtomicInteger sends=new AtomicInteger(),gets=new AtomicInteger();
        volatile boolean failSend,failGet;
        Peer(String cap,boolean task)throws IOException{
            capability=cap;agent=GraphService.peer(capability);skill=GraphService.skill(capability);
            server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);endpoint="http://127.0.0.1:"+server.getAddress().getPort();
            String result=(GraphService.ANALYZE.equals(capability)?"analyzed:":"checked:")+"prepared:artifact://sample@v1";
            server.createContext("/.well-known/agent-card.json",x->respond(x,Map.of("version","1.0.0",
                "supportedInterfaces",List.of(Map.of("url",endpoint,"protocolVersion","1.0","protocolBinding","HTTP+JSON")),
                "skills",List.of(Map.of("id",skill,"inputModes",List.of("text/plain"),"outputModes",List.of("text/plain"))))));
            server.createContext("/message:send",x->{sends.incrementAndGet();
                x.getRequestBody().readAllBytes();
                if(failSend){x.sendResponseHeaders(503,-1);x.close();return;}
                if(task)respond(x,Map.of("task",Map.of("id","peer-task","contextId","peer-context","status",Map.of("state","TASK_STATE_WORKING"))));
                else respond(x,Map.of("message",Map.of("messageId","peer-message","role","ROLE_AGENT","contextId","peer-context","parts",List.of(Map.of("text",result)))));
            });
            server.createContext("/tasks/peer-task",x->{gets.incrementAndGet();
                if(failGet){x.sendResponseHeaders(503,-1);x.close();return;}
                respond(x,Map.of("id","peer-task","contextId","peer-context","status",Map.of("state","TASK_STATE_COMPLETED"),
                    "artifacts",List.of(Map.of("artifactId","fixture-result","parts",List.of(Map.of("text",result))))));
            });server.start();
        }
        void respond(com.sun.net.httpserver.HttpExchange x,Object body)throws IOException{
            byte[] bytes=json.writeValueAsBytes(body);x.getResponseHeaders().set("Content-Type","application/json");x.sendResponseHeaders(200,bytes.length);
            try(var out=x.getResponseBody()){out.write(bytes);}
        }
        A2AWorkerClient.RegisteredPeer peer(){return new A2AWorkerClient.RegisteredPeer(agent,URI.create(endpoint),capability,"1.0.0",skill,"1.0.0");}
        public void close(){server.stop(0);}
    }
    private A2AWorkerClient remoteClient(Registration r){return new A2AWorkerClient(json,URI.create("http://127.0.0.1:"+port),W4,r.registrationId());}
    @Test @Timeout(30) void managedGraphLocalAndRemoteProfilesPreserveKnownRemoteTaskOnRebind()throws Exception{
        String aid=inboundGraph("managed-graph");
        var local=register(W1,"local",DIRECT);var remote=register(W4,"remote",REMOTE);
        assertThat(post(path(remote)+"/leases:acquire",W4,new Claim("no-remote",REMOTE_GRAPH)).status()).isEqualTo(204);
        var prep=acquireProfile(local,W1,"prep",LOCAL_GRAPH);
        assertThat(prep.lease().capabilityId()).isEqualTo(GraphService.PREPARE);
        complete(local,W1,prep,new InProcessToolRuntime().execute(prep));
        assertThat(post(path(local)+"/leases:acquire",W1,new Claim("no-local",LOCAL_GRAPH)).status()).isEqualTo(204);
        var first=acquireProfile(remote,W4,"first-remote",REMOTE_GRAPH);
        try(var peer=new Peer(first.lease().capabilityId(),true)){
            peer.failGet=true;
            Assertions.assertThrows(IOException.class,()->remoteClient(remote).advance(first.lease(),peer.peer()));
            assertThat(peer.sends).hasValue(1);assertThat(peer.gets).hasValue(1);
            String legacy="/v1/executions/"+first.lease().attemptId()+"/a2a";
            assertThat(call("GET",legacy+"?leaseEpoch=1",W4,null).status()).isEqualTo(403);
            assertThat(post(legacy+":recover",W4,new A2ADispatchService.Recover(1)).status()).isEqualTo(403);
            expireReg(remote);
            var next=register(W4,"remote-restart",REMOTE);
            var rebound=reclaim(next,W4,"recover-remote",first);
            assertThat(rebound.binding().recoveryMode()).isEqualTo("REMOTE_OBSERVE_ONLY");
            assertThat(rebound.binding().sessionId()).isEqualTo(first.binding().sessionId());
            assertThat(rebound.binding().workspaceId()).isEqualTo(first.binding().workspaceId());
            assertThat(rebound.lease().controlTaskId()).isEqualTo(first.lease().controlTaskId());assertThat(rebound.lease().leaseEpoch()).isEqualTo(2);
            peer.failGet=false;
            Assertions.assertThrows(IOException.class,()->remoteClient(remote).advance(first.lease(),peer.peer()));
            Completion c=remoteClient(next).execute(rebound.lease(),peer.peer());
            assertThat(peer.sends).hasValue(1);assertThat(peer.gets).hasValue(2);
            complete(next,W4,rebound,c);
            var sibling=acquireProfile(next,W4,"other-remote",REMOTE_GRAPH);
            try(var p2=new Peer(sibling.lease().capabilityId(),false)){
                complete(next,W4,sibling,remoteClient(next).execute(sibling.lease(),p2.peer()));
                assertThat(p2.sends).hasValue(1);
            }
        }
        var join=acquireProfile(local,W1,"join",LOCAL_GRAPH);
        assertThat(join.lease().capabilityId()).isEqualTo(GraphService.COMBINE);
        assertThat(join.binding().workspaceId()).isEqualTo(prep.binding().workspaceId());
        assertThat(join.binding().sessionId()).isNotEqualTo(prep.binding().sessionId());
        complete(local,W1,join,new InProcessToolRuntime().execute(join));
        assertThat(call("GET","/tasks/"+aid,CALLER,null).field("$.status.state")).isEqualTo("TASK_STATE_COMPLETED");
        assertThat(count("cp_task")).isEqualTo(5);assertThat(count("cp_attempt")).isEqualTo(5);
        assertThat(count("cp_worker_execution_binding")).isEqualTo(5);assertThat(count("cp_runtime_session")).isEqualTo(4);
        assertThat(count("cp_workspace")).isEqualTo(1);assertThat(count("cp_a2a_interaction")).isEqualTo(2);assertThat(count("cp_inbox")).isEqualTo(1);
    }

    @Test void managedUnknownRemoteSendIsNotReclaimedOrRepeated()throws Exception{
        String aid=inboundGraph("unknown-graph");var local=register(W1,"local",DIRECT);var remote=register(W4,"remote",REMOTE);
        var prep=acquireProfile(local,W1,"prep",LOCAL_GRAPH);complete(local,W1,prep,new InProcessToolRuntime().execute(prep));
        var attempt=acquireProfile(remote,W4,"unknown",REMOTE_GRAPH);
        try(var peer=new Peer(attempt.lease().capabilityId(),true)){
            peer.failSend=true;
            Assertions.assertThrows(IOException.class,()->remoteClient(remote).advance(attempt.lease(),peer.peer()));
            assertThat(peer.sends).hasValue(1);
            assertThat(remoteClient(remote).advance(attempt.lease(),peer.peer())).isEmpty();assertThat(peer.sends).hasValue(1);
            expireReg(remote);var next=register(W4,"after-unknown",REMOTE);
            assertThat(post(path(next)+"/leases:reclaim",W4,new Reclaim("unsafe",attempt.lease().attemptId(),1)).status()).isEqualTo(409);
            assertThat(count("cp_attempt")).isEqualTo(2);assertThat(count("cp_a2a_interaction")).isZero();
            assertThat(count("cp_inbox")).isZero();assertThat(peer.sends).hasValue(1);
            assertThat(call("GET","/tasks/"+aid,CALLER,null).field("$.status.state")).isEqualTo("TASK_STATE_WORKING");
        }
    }

}
