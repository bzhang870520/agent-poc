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
import io.agentpoc.worker.WorkspaceContract.*;
import io.agentpoc.worker.WorkspaceDelegationContract.*;
import io.agentpoc.task.TaskLifecycleService.*;
import io.agentpoc.lifecycle.LifecycleSweepService;
import io.agentpoc.lifecycle.LifecycleSweepService.*;
import java.util.concurrent.atomic.AtomicReference;
import java.nio.file.Files;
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
    @Autowired JdbcTemplate db;@Autowired ObjectMapper json;@Autowired LifecycleSweepService sweeps;@LocalServerPort int port;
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
            sweeps.sweepOnce();
            assertThat(read(call("GET","/v1/tasks/"+first.lease().controlTaskId()+"/lifecycle-finding",CALLER,null),Finding.class).classification()).isEqualTo("REMOTE_OBSERVE_CANDIDATE");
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
            expireReg(remote);
            sweeps.sweepOnce();
            assertThat(read(call("GET","/v1/tasks/"+attempt.lease().controlTaskId()+"/lifecycle-finding",CALLER,null),Finding.class).classification()).isEqualTo("REMOTE_RECONCILIATION_REQUIRED");
            var next=register(W4,"after-unknown",REMOTE);
            assertThat(post(path(next)+"/leases:reclaim",W4,new Reclaim("unsafe",attempt.lease().attemptId(),1)).status()).isEqualTo(409);
            assertThat(count("cp_attempt")).isEqualTo(2);assertThat(count("cp_a2a_interaction")).isZero();
            String root=db.queryForObject("SELECT root_task_id FROM cp_graph",String.class);
            assertThat(post("/v1/tasks/"+root+":cancel",CALLER,new Cancel("must-reconcile",revision(root))).status()).isEqualTo(409);
            assertThat(post("/tasks/"+aid+":cancel",CALLER,null).status()).isEqualTo(400);
            assertThat(db.queryForObject("SELECT state FROM cp_a2a_dispatch",String.class)).isEqualTo("UNKNOWN");
            assertThat(count("cp_task_termination")).isZero();
            assertThat(count("cp_inbox")).isZero();assertThat(peer.sends).hasValue(1);
            assertThat(call("GET","/tasks/"+aid,CALLER,null).field("$.status.state")).isEqualTo("TASK_STATE_WORKING");
        }
    }


    private static final String OUTPUT="outputs/shared.txt";
    private String ownerFile(ManagedLease l,String path){return "/v1/workspaces/"+l.binding().workspaceId()+"/files?path="+path;}
    private String grants(ManagedLease l){return "/v1/workspaces/"+l.binding().workspaceId()+"/write-grants";}
    private String workspace(Registration r,ManagedLease l){return attemptPath(r,l)+"/workspace";}
    private GrantRequest grantRequest(ManagedLease l,String path){
        return new GrantRequest(l.lease().attemptId(),l.lease().leaseEpoch(),l.binding().workspaceRevision(),path);
    }
    private Grant grant(ManagedLease l,String path)throws Exception{
        return read(post(grants(l),CALLER,grantRequest(l,path)),Grant.class);
    }
    private Snapshot snapshot(Registration r,ManagedLease l,String worker,String path)throws Exception{
        return read(call("GET",workspace(r,l)+"/files?leaseEpoch="+l.lease().leaseEpoch()+"&path="+path,worker,null),Snapshot.class);
    }
    private static byte[] bytes(String s){return s.getBytes(StandardCharsets.UTF_8);}
    private static String contents(Snapshot s){return new String(WorkspaceContract.decode(s.contentBase64(),s.artifact().contentDigest()),StandardCharsets.UTF_8);}
    private static Promote promotion(Grant g,StageRequest s){return new Promote(g.leaseEpoch(),g.grantId(),g.baseRevision(),s.contentDigest());}
    @Test @Timeout(30) void sharedSnapshotPrivateFileLayersAndConcurrentPromotionUseCompareAndSwap()throws Exception{
        task(CALLER,"workspace-a");task(CALLER,"workspace-b");
        var a=register(W1,"workspace-a",DIRECT);var b=register(W2,"workspace-b",PROCESS);
        var left=acquire(a,W1,"a");var right=acquire(b,W2,"b");
        assertThat(left.binding().workspaceId()).isEqualTo(right.binding().workspaceId());
        assertThat(left.binding().sessionId()).isNotEqualTo(right.binding().sessionId());
        assertThat(left.binding().workspaceRevision()).isEqualTo(1);
        assertThat(right.binding().workspaceRevision()).isEqualTo(1);
        var baseA=snapshot(a,left,W1,WorkspaceContract.SEED);var baseB=snapshot(b,right,W2,WorkspaceContract.SEED);
        assertThat(baseA).isEqualTo(baseB);
        assertThat(contents(baseA)).isEqualTo("artifact://sample@v1");
        assertThat(call("GET",ownerFile(left,WorkspaceContract.SEED),OTHER,null).status()).isEqualTo(404);
        assertThat(post(grants(left),OTHER,grantRequest(left,OUTPUT)).status()).isEqualTo(404);
        assertThat(post(grants(left),CALLER,grantRequest(left,"inputs/seed.txt")).status()).isEqualTo(400);
        assertThat(post(grants(left),CALLER,grantRequest(left,"outputs/../escape.txt")).status()).isEqualTo(400);
        assertThat(post(grants(left),W1,grantRequest(left,OUTPUT)).status()).isEqualTo(403);
        var ga=grant(left,OUTPUT);var gb=grant(right,OUTPUT);
        assertThat(grant(left,OUTPUT)).isEqualTo(ga);
        assertThat(post(grants(left),CALLER,grantRequest(left,"outputs/other.txt")).status()).isEqualTo(409);
        try(var layerA=new WorkspaceFileLayer(left);var layerB=new WorkspaceFileLayer(right)){
            var fileA=layerA.materialize(baseA);var fileB=layerB.materialize(baseB);
            assertThat(fileA).isNotEqualTo(fileB);
            assertThat(Files.readAllBytes(fileA)).isEqualTo(Files.readAllBytes(fileB));
            var sa=layerA.stage(ga,bytes("candidate from worker A"));
            var sb=layerB.stage(gb,bytes("candidate from worker B"));
            assertThat(layerA.stagedFile(ga)).isEqualTo(bytes("candidate from worker A"));
            assertThat(layerB.stagedFile(gb)).isEqualTo(bytes("candidate from worker B"));
            Assertions.assertThrows(IOException.class,()->layerA.stagedFile(gb));
            assertThat(post(workspace(a,left)+"/stage",W1,new StageRequest(1,gb.grantId(),sb.contentDigest(),sb.contentBase64())).status()).isEqualTo(404);
            assertThat(post(workspace(a,left)+"/stage",W1,new StageRequest(1,ga.grantId(),"0".repeat(64),sa.contentBase64())).status()).isEqualTo(400);
            var committedStageA=read(post(workspace(a,left)+"/stage",W1,sa),Stage.class);
            assertThat(read(post(workspace(a,left)+"/stage",W1,sa),Stage.class)).isEqualTo(committedStageA);
            assertThat(post(workspace(a,left)+"/stage",W1,new StageRequest(1,ga.grantId(),sb.contentDigest(),sb.contentBase64())).status()).isEqualTo(409);
            read(post(workspace(b,right)+"/stage",W2,sb),Stage.class);
            assertThat(call("GET",ownerFile(left,OUTPUT),CALLER,null).status()).isEqualTo(404);
            assertThat(call("GET",workspace(b,right)+"/files?leaseEpoch=1&path="+OUTPUT,W2,null).status()).isEqualTo(404);
            assertThat(count("cp_workspace_stage")).isEqualTo(2);
            assertThat(count("cp_workspace_artifact")).isEqualTo(1);
            Response ra,rb;
            try(var pool=Executors.newFixedThreadPool(2)){
                var gate=new CountDownLatch(1);
                var fa=pool.submit(()->{gate.await();return post(workspace(a,left)+"/promote",W1,promotion(ga,sa));});
                var fb=pool.submit(()->{gate.await();return post(workspace(b,right)+"/promote",W2,promotion(gb,sb));});
                gate.countDown();ra=fa.get(20,TimeUnit.SECONDS);rb=fb.get(20,TimeUnit.SECONDS);
            }
            assertThat(List.of(ra.status(),rb.status())).containsExactlyInAnyOrder(200,409);
            boolean wonA=ra.status()==200;var winner=read(wonA?ra:rb,Promotion.class);
            var winnerGrant=wonA?ga:gb;var winnerStage=wonA?sa:sb;
            var loserGrant=wonA?gb:ga;var loserStage=wonA?sb:sa;
            String winnerRoute=wonA?workspace(a,left):workspace(b,right),loserRoute=wonA?workspace(b,right):workspace(a,left);
            String winnerToken=wonA?W1:W2,loserToken=wonA?W2:W1;
            assertThat(winner.artifact().revision()).isEqualTo(2);
            assertThat(winner.artifact().contentDigest()).isEqualTo(winnerStage.contentDigest());
            assertThat(read(post(winnerRoute+"/promote",winnerToken,promotion(winnerGrant,winnerStage)),Promotion.class).replayed()).isTrue();
            assertThat(post(loserRoute+"/promote",loserToken,new Promote(1,loserGrant.grantId(),2,loserStage.contentDigest())).status()).isEqualTo(409);
            assertThat(post(loserRoute+"/promote",loserToken,promotion(loserGrant,loserStage)).status()).isEqualTo(409);
            assertThat(count("cp_workspace_artifact")).isEqualTo(2);
            var v2=read(call("GET",ownerFile(left,OUTPUT),CALLER,null),Snapshot.class);
            assertThat(v2.artifact()).isEqualTo(winner.artifact());
            assertThat(contents(v2)).isEqualTo(wonA?"candidate from worker A":"candidate from worker B");
            // Both current workers remain bound to the older immutable snapshot.
            assertThat(call("GET",workspace(a,left)+"/files?leaseEpoch=1&path="+OUTPUT,W1,null).status()).isEqualTo(404);
            assertThat(call("GET",workspace(b,right)+"/files?leaseEpoch=1&path="+OUTPUT,W2,null).status()).isEqualTo(404);
            assertThat(count("cp_artifact")).isZero();assertThat(count("cp_inbox")).isZero();
            complete(a,W1,left,new InProcessToolRuntime().execute(left));
            complete(b,W2,right,new JavaSubprocessRuntime().execute(right));
            assertThat(post(winnerRoute+"/promote",winnerToken,promotion(winnerGrant,winnerStage)).status()).isEqualTo(409);
            task(CALLER,"workspace-c");var next=acquire(a,W1,"next");
            assertThat(next.binding().workspaceId()).isEqualTo(left.binding().workspaceId());
            assertThat(next.binding().workspaceRevision()).isEqualTo(2);
            assertThat(snapshot(a,next,W1,OUTPUT)).isEqualTo(v2);
            var g3=grant(next,OUTPUT);
            try(var layerC=new WorkspaceFileLayer(next)){
                assertThat(Files.readString(layerC.materialize(v2))).isEqualTo(contents(v2));
                var s3=layerC.stage(g3,bytes("next revision"));
                read(post(workspace(a,next)+"/stage",W1,s3),Stage.class);
                var v3=read(post(workspace(a,next)+"/promote",W1,promotion(g3,s3)),Promotion.class);
                assertThat(v3.artifact().revision()).isEqualTo(3);
                assertThat(v3.artifact().artifactId()).isNotEqualTo(v2.artifact().artifactId());
            }
            assertThat(contents(read(call("GET",ownerFile(left,OUTPUT),CALLER,null),Snapshot.class))).isEqualTo("next revision");
            assertThat(read(call("GET",ownerFile(left,OUTPUT)+"&revision=2",CALLER,null),Snapshot.class)).isEqualTo(v2);
            assertThat(count("cp_workspace_artifact")).isEqualTo(3);
            assertThat(count("cp_artifact")).isEqualTo(2);assertThat(count("cp_inbox")).isEqualTo(2);
            System.out.println("M13 simultaneous CAS: shared seed/v1; independent stages; 1 promotion accepted, 1 conflict; new session reads v2 and promotes v3; v2 preserved.");
        }
    }
    @Test void expiredWriterCannotPromoteAndReclaimDoesNotInheritWriteGrant()throws Exception{
        task(CALLER,"expired-writer");
        var a=register(W1,"old-writer",DIRECT);var b=register(W2,"new-writer",PROCESS);
        var old=acquire(a,W1,"old");var g=grant(old,OUTPUT);
        StageRequest stage;
        try(var layer=new WorkspaceFileLayer(old)){stage=layer.stage(g,bytes("old bytes"));read(post(workspace(a,old)+"/stage",W1,stage),Stage.class);}
        expireLease(old);var next=reclaim(b,W2,"new",old);
        assertThat(next.binding().sessionId()).isEqualTo(old.binding().sessionId());
        assertThat(next.binding().workspaceId()).isEqualTo(old.binding().workspaceId());
        assertThat(next.lease().leaseEpoch()).isEqualTo(2);
        assertThat(post(workspace(a,old)+"/promote",W1,promotion(g,stage)).status()).isEqualTo(409);
        assertThat(post(workspace(a,old)+"/stage",W1,stage).status()).isEqualTo(409);
        assertThat(post(workspace(b,next)+"/promote",W2,new Promote(2,g.grantId(),1,stage.contentDigest())).status()).isEqualTo(404);
        assertThat(call("GET",ownerFile(old,OUTPUT),CALLER,null).status()).isEqualTo(404);
        var newGrant=grant(next,OUTPUT);assertThat(newGrant.grantId()).isNotEqualTo(g.grantId());
        try(var layer=new WorkspaceFileLayer(next)){
            var newStage=layer.stage(newGrant,bytes("replacement bytes"));
            assertThat(post(workspace(b,next)+"/promote",W2,promotion(newGrant,newStage)).status()).isEqualTo(404);
            read(post(workspace(b,next)+"/stage",W2,newStage),Stage.class);
            assertThat(read(post(workspace(b,next)+"/promote",W2,promotion(newGrant,newStage)),Promotion.class).artifact().revision()).isEqualTo(2);
        }
        assertThat(contents(read(call("GET",ownerFile(next,OUTPUT),CALLER,null),Snapshot.class))).isEqualTo("replacement bytes");
        assertThat(count("cp_workspace_stage")).isEqualTo(2);assertThat(count("cp_workspace_artifact")).isEqualTo(2);
        assertThat(count("cp_artifact")).isZero();assertThat(count("cp_inbox")).isZero();
    }

    private static final String DELEGATED_OUTPUT="outputs/delegated.txt";
    private String workspaceBase(ManagedLease l){return "/v1/workspaces/"+l.binding().workspaceId();}
    private String delegationRoute(ManagedLease l,Delegation d){return workspaceBase(l)+"/delegations/"+d.delegationId();}
    private Delegation delegate(ManagedLease owner,String key,long revision,String read,String write)throws Exception{
        return read(post(workspaceBase(owner)+"/delegations",CALLER,new Issue(key,"agent-02",revision,read,write,600)),Delegation.class);
    }
    private DelegatedTaskRequest delegatedRequest(Delegation d,String key){
        return new DelegatedTaskRequest(d.delegationId(),new CreateTask("cap.validate-artifact","1.0.0","artifact://sample@v1",key));
    }
    private DelegatedTask admitDelegate(ManagedLease owner,Delegation d,String key)throws Exception{
        var response=post(workspaceBase(owner)+"/delegated-tasks",OTHER,delegatedRequest(d,key));
        assertThat(response.status()).withFailMessage(response.body()).isEqualTo(201);return json.readValue(response.body(),DelegatedTask.class);
    }
    @Test @Timeout(30) void crossAgentDelegationPinsRevisionAndPathWithoutImpersonatingOwner()throws Exception{
        task(CALLER,"owner-workspace");var a=register(W1,"owner",DIRECT);var b=register(W2,"delegate",PROCESS);
        var owned=acquire(a,W1,"owner");
        var privateGrant=grant(owned,"outputs/private.txt");
        try(var layer=new WorkspaceFileLayer(owned)){
            var stage=layer.stage(privateGrant,bytes("owner-only synthetic bytes"));
            read(post(workspace(a,owned)+"/stage",W1,stage),Stage.class);
            assertThat(read(post(workspace(a,owned)+"/promote",W1,promotion(privateGrant,stage)),Promotion.class).artifact().revision()).isEqualTo(2);
        }
        complete(a,W1,owned,new InProcessToolRuntime().execute(owned));
        assertThat(call("GET",ownerFile(owned,"outputs/private.txt"),OTHER,null).status()).isEqualTo(404);
        var issue=new Issue("cross-agent","agent-02",2,WorkspaceContract.SEED,DELEGATED_OUTPUT,600);
        var d=read(post(workspaceBase(owned)+"/delegations",CALLER,issue),Delegation.class);
        assertThat(d.state()).isEqualTo("ACTIVE");
        assertThat(read(post(workspaceBase(owned)+"/delegations",CALLER,issue),Delegation.class)).isEqualTo(d);
        assertThat(post(workspaceBase(owned)+"/delegations",CALLER,new Issue("cross-agent","agent-02",2,WorkspaceContract.SEED,OUTPUT,600)).status()).isEqualTo(409);
        assertThat(post(workspaceBase(owned)+"/delegations",OTHER,new Issue("onward","agent-01",2,WorkspaceContract.SEED,OUTPUT,600)).status()).isEqualTo(404);
        assertThat(post(delegationRoute(owned,d)+":revoke",OTHER,null).status()).isEqualTo(404);
        assertThat(call("GET",delegationRoute(owned,d)+"/files?path=outputs/private.txt",OTHER,null).status()).isEqualTo(403);
        assertThat(contents(read(call("GET",delegationRoute(owned,d)+"/files?path="+WorkspaceContract.SEED,OTHER,null),Snapshot.class))).isEqualTo("artifact://sample@v1");
        assertThat(post(workspaceBase(owned)+"/delegated-tasks",CALLER,delegatedRequest(d,"wrong-agent")).status()).isEqualTo(404);
        assertThat(post(workspaceBase(owned)+"/delegated-tasks",OTHER,new DelegatedTaskRequest(d.delegationId(),
            new CreateTask("cap.validate-artifact","1.0.0","artifact://different@v1","wrong-seed"))).status()).isEqualTo(403);
        var admitted=admitDelegate(owned,d,"delegate-task");
        assertThat(post(workspaceBase(owned)+"/delegated-tasks",OTHER,delegatedRequest(d,"delegate-task")).status()).isEqualTo(200);
        var delegated=acquire(b,W2,"delegate-task");
        assertThat(delegated.lease().controlTaskId()).isEqualTo(admitted.admission().task().controlTaskId());
        assertThat(delegated.binding().workspaceDelegationId()).isEqualTo(d.delegationId());
        assertThat(delegated.binding().workspaceId()).isEqualTo(owned.binding().workspaceId());
        assertThat(delegated.binding().sessionId()).isNotEqualTo(owned.binding().sessionId());
        assertThat(delegated.binding().workspaceRevision()).isEqualTo(2);
        assertThat(count("cp_workspace")).isEqualTo(1);
        assertThat(call("GET","/v1/tasks/"+delegated.lease().controlTaskId(),CALLER,null).status()).isEqualTo(404);
        assertThat(call("GET","/v1/tasks/"+delegated.lease().controlTaskId(),OTHER,null).status()).isEqualTo(200);
        var seed=snapshot(b,delegated,W2,WorkspaceContract.SEED);
        assertThat(seed.snapshotRevision()).isEqualTo(2);
        assertThat(call("GET",workspace(b,delegated)+"/files?leaseEpoch=1&path=outputs/private.txt",W2,null).status()).isEqualTo(403);
        assertThat(post(grants(delegated),CALLER,grantRequest(delegated,DELEGATED_OUTPUT)).status()).isEqualTo(404);
        assertThat(post(grants(delegated),OTHER,grantRequest(delegated,"outputs/private.txt")).status()).isEqualTo(403);
        var scoped=read(post(grants(delegated),OTHER,grantRequest(delegated,DELEGATED_OUTPUT)),Grant.class);
        try(var layer=new WorkspaceFileLayer(delegated)){
            assertThat(Files.readString(layer.materialize(seed))).isEqualTo("artifact://sample@v1");
            var stage=layer.stage(scoped,bytes("organization agent generated synthetic output"));
            read(post(workspace(b,delegated)+"/stage",W2,stage),Stage.class);
            var published=read(post(workspace(b,delegated)+"/promote",W2,promotion(scoped,stage)),Promotion.class);
            assertThat(published.artifact().revision()).isEqualTo(3);
            assertThat(read(post(workspace(b,delegated)+"/promote",W2,promotion(scoped,stage)),Promotion.class).replayed()).isTrue();
        }
        assertThat(contents(read(call("GET",ownerFile(owned,DELEGATED_OUTPUT),CALLER,null),Snapshot.class))).isEqualTo("organization agent generated synthetic output");
        assertThat(call("GET",delegationRoute(owned,d)+"/files?path="+DELEGATED_OUTPUT,OTHER,null).status()).isEqualTo(403);
        assertThat(call("GET",ownerFile(owned,DELEGATED_OUTPUT),OTHER,null).status()).isEqualTo(404);
        assertThat(snapshot(b,delegated,W2,WorkspaceContract.SEED).snapshotRevision()).isEqualTo(2);
        var completed=new JavaSubprocessRuntime().execute(delegated);
        complete(b,W2,delegated,completed);
        assertThat(read(post(delegationRoute(owned,d)+":revoke",CALLER,null),Delegation.class).state()).isEqualTo("REVOKED");
        assertThat(call("GET",delegationRoute(owned,d)+"/files?path="+WorkspaceContract.SEED,OTHER,null).status()).isEqualTo(403);
        assertThat(contents(read(call("GET",ownerFile(owned,DELEGATED_OUTPUT),CALLER,null),Snapshot.class))).isEqualTo("organization agent generated synthetic output");
        assertThat(complete(b,W2,delegated,completed).replayed()).isTrue(); // receipt only; no new result after revoke
        assertThat(count("cp_artifact")).isEqualTo(2);assertThat(count("cp_inbox")).isEqualTo(2);
        var trace=call("GET","/v1/tasks/"+delegated.lease().controlTaskId()+"/trace",OTHER,null);
        assertThat(trace.status()).withFailMessage(trace.body()).isEqualTo(200);
        assertThat(trace.field("$.sections.sessions[0].workspace_id")).isEqualTo(owned.binding().workspaceId());
        assertThat(trace.field("$.sections.sessions[0].session_id")).isEqualTo(delegated.binding().sessionId());
        assertThat(trace.field("$.sections.workspaceDelegations[0].delegation_id")).isEqualTo(d.delegationId());
        assertThat(trace.field("$.sections.workspaceDelegations[0].snapshot_revision")).isEqualTo("2");
        assertThat(trace.field("$.sections.workspacePromotions[0].revision")).isEqualTo("3");
        assertThat(trace.field("$.sections.workspaceGrants[0].state")).isEqualTo("PUBLISHED");
        assertThat(trace.body()).doesNotContain(owned.binding().sessionId(),privateGrant.grantId(),"private.txt",
            "owner-only synthetic bytes","organization agent generated synthetic output","artifact://sample@v1");
        assertThat(call("GET","/v1/tasks/"+delegated.lease().controlTaskId()+"/trace",CALLER,null).status()).isEqualTo(404);
        assertThat(call("GET","/v1/tasks/"+owned.lease().controlTaskId()+"/trace",OTHER,null).status()).isEqualTo(404);
        System.out.println("M14 cross-agent: separate principal and Task, shared v2 scoped seed read, denied private path and onward grant; delegated output v3 owner-visible only.");
    }
    @Test @Timeout(30) void revocationAfterStagingBlocksReadPromotionCompletionAndReclaim()throws Exception{
        task(CALLER,"revocable-owner");var a=register(W1,"owner",DIRECT);var b=register(W2,"delegate",PROCESS);
        var owned=acquire(a,W1,"owner");complete(a,W1,owned,new InProcessToolRuntime().execute(owned));
        var d=delegate(owned,"revoke-me",1,WorkspaceContract.SEED,DELEGATED_OUTPUT);
        admitDelegate(owned,d,"revocable-task");var leased=acquire(b,W2,"revocable");
        var g=read(post(grants(leased),OTHER,grantRequest(leased,DELEGATED_OUTPUT)),Grant.class);
        StageRequest stage;try(var layer=new WorkspaceFileLayer(leased)){stage=layer.stage(g,bytes("never publish after revoke"));read(post(workspace(b,leased)+"/stage",W2,stage),Stage.class);}
        var revoked=read(post(delegationRoute(owned,d)+":revoke",CALLER,null),Delegation.class);
        assertThat(revoked.state()).isEqualTo("REVOKED");
        assertThat(read(post(delegationRoute(owned,d)+":revoke",CALLER,null),Delegation.class)).isEqualTo(revoked);
        assertThat(delegate(owned,"revoke-me",1,WorkspaceContract.SEED,DELEGATED_OUTPUT)).isEqualTo(revoked);
        assertThat(call("GET",delegationRoute(owned,d)+"/files?path="+WorkspaceContract.SEED,OTHER,null).status()).isEqualTo(403);
        assertThat(call("GET",workspace(b,leased)+"/files?leaseEpoch=1&path="+WorkspaceContract.SEED,W2,null).status()).isEqualTo(403);
        assertThat(post(grants(leased),OTHER,grantRequest(leased,DELEGATED_OUTPUT)).status()).isEqualTo(403);
        assertThat(post(workspace(b,leased)+"/stage",W2,stage).status()).isEqualTo(403);
        assertThat(post(workspace(b,leased)+"/promote",W2,promotion(g,stage)).status()).isEqualTo(403);
        assertThat(post(attemptPath(b,leased)+":heartbeat",W2,new LeaseHeartbeat(1,1)).status()).isEqualTo(403);
        assertThat(post(attemptPath(b,leased)+"/events",W2,new JavaSubprocessRuntime().execute(leased)).status()).isEqualTo(403);
        assertThat(post(path(b)+"/leases:acquire",W2,new Claim("revocable")).status()).isEqualTo(403);
        assertThat(post(workspaceBase(owned)+"/delegated-tasks",OTHER,delegatedRequest(d,"after-revocation")).status()).isEqualTo(403);
        assertThat(read(post(attemptPath(b,leased)+":release",W2,new Release(1)),LeaseStatus.class).state()).isEqualTo("EXPIRED");
        assertThat(post(path(a)+"/leases:reclaim",W1,new Reclaim("revoked-reclaim",leased.lease().attemptId(),1)).status()).isEqualTo(403);
        assertThat(call("GET",ownerFile(owned,DELEGATED_OUTPUT),CALLER,null).status()).isEqualTo(404);
        assertThat(count("cp_workspace_artifact")).isEqualTo(1);assertThat(count("cp_workspace_stage")).isEqualTo(1);
        assertThat(count("cp_artifact")).isEqualTo(1);assertThat(count("cp_inbox")).isEqualTo(1);
    }
    @Test void expiredQueuedDelegationIsSkippedAndReadOnlyGrantCannotWrite()throws Exception{
        task(CALLER,"expiry-owner");var a=register(W1,"owner",DIRECT);var b=register(W2,"delegate",PROCESS);
        var owned=acquire(a,W1,"owner");complete(a,W1,owned,new InProcessToolRuntime().execute(owned));
        var d=delegate(owned,"read-only",1,WorkspaceContract.SEED,null);
        var admitted=admitDelegate(owned,d,"read-only-task");var leased=acquire(b,W2,"read-only");
        assertThat(snapshot(b,leased,W2,WorkspaceContract.SEED).snapshotRevision()).isEqualTo(1);
        assertThat(post(grants(leased),OTHER,grantRequest(leased,DELEGATED_OUTPUT)).status()).isEqualTo(403);
        complete(b,W2,leased,new JavaSubprocessRuntime().execute(leased));
        var pending=admitDelegate(owned,d,"pending-expired");
        // Deterministic database clock expiry: do not sleep or renew the grant.
        db.update("UPDATE cp_workspace_delegation SET expires_at=clock_timestamp()-interval '1 second' WHERE delegation_id=?",d.delegationId());
        assertThat(delegate(owned,"read-only",1,WorkspaceContract.SEED,null).state()).isEqualTo("EXPIRED");
        assertThat(call("GET",delegationRoute(owned,d)+"/files?path="+WorkspaceContract.SEED,OTHER,null).status()).isEqualTo(403);
        assertThat(post(workspaceBase(owned)+"/delegated-tasks",OTHER,delegatedRequest(d,"expired-new")).status()).isEqualTo(403);
        task(OTHER,"unrelated-owner-task");
        var own=acquire(b,W2,"unrelated");
        assertThat(own.lease().controlTaskId()).isNotEqualTo(pending.admission().task().controlTaskId());
        assertThat(own.binding().workspaceDelegationId()).isNull();
        assertThat(own.binding().workspaceId()).isNotEqualTo(owned.binding().workspaceId());
        assertThat(call("GET","/v1/tasks/"+pending.admission().task().controlTaskId(),OTHER,null).field("$.status")).isEqualTo("ACCEPTED");
        assertThat(post(workspaceBase(owned)+"/delegated-tasks",OTHER,delegatedRequest(d,"unrelated-owner-task")).status()).isEqualTo(403);
        assertThat(count("cp_workspace")).isEqualTo(2);assertThat(count("cp_workspace_task_delegation")).isEqualTo(2);
    }
    @Test @Timeout(30) void concurrentRevocationAndPromotionSerializeOnDelegationRow()throws Exception{
        task(CALLER,"race-owner");var a=register(W1,"owner",DIRECT);var b=register(W2,"delegate",PROCESS);
        var owned=acquire(a,W1,"owner");complete(a,W1,owned,new InProcessToolRuntime().execute(owned));
        var d=delegate(owned,"race",1,WorkspaceContract.SEED,DELEGATED_OUTPUT);
        admitDelegate(owned,d,"race-task");var leased=acquire(b,W2,"race");
        var g=read(post(grants(leased),OTHER,grantRequest(leased,DELEGATED_OUTPUT)),Grant.class);
        StageRequest stage;try(var layer=new WorkspaceFileLayer(leased)){stage=layer.stage(g,bytes("race candidate"));read(post(workspace(b,leased)+"/stage",W2,stage),Stage.class);}
        Response promoted,revoked;
        try(var pool=Executors.newFixedThreadPool(2)){
            var gate=new CountDownLatch(1);
            var left=pool.submit(()->{gate.await();return post(workspace(b,leased)+"/promote",W2,promotion(g,stage));});
            var right=pool.submit(()->{gate.await();return post(delegationRoute(owned,d)+":revoke",CALLER,null);});
            gate.countDown();promoted=left.get(20,TimeUnit.SECONDS);revoked=right.get(20,TimeUnit.SECONDS);
        }
        assertThat(revoked.status()).isEqualTo(200);
        assertThat(promoted.status()).isIn(200,403);
        assertThat(count("cp_workspace_artifact")).isEqualTo(promoted.status()==200?2:1);
        assertThat(post(workspace(b,leased)+"/promote",W2,promotion(g,stage)).status()).isEqualTo(403);
        assertThat(call("GET",delegationRoute(owned,d)+"/files?path="+WorkspaceContract.SEED,OTHER,null).status()).isEqualTo(403);
        assertThat(count("cp_artifact")).isEqualTo(1);assertThat(count("cp_inbox")).isEqualTo(1);
        System.out.println("M14 revoke/promotion race: promotion status="+promoted.status()+", revoke committed; no post-revoke publication.");
    }

    private Receipt cancelTask(String task,String who,String key,long rev)throws Exception{
        return read(post("/v1/tasks/"+task+":cancel",who,new Cancel(key,rev)),Receipt.class);
    }
    private long revision(String task){return db.queryForObject("SELECT revision FROM cp_task WHERE control_task_id=?",Long.class,task);}
    private String executionStatusPath(Registration r,ManagedLease l){return attemptPath(r,l)+"/status?leaseEpoch="+l.lease().leaseEpoch();}
    @Test @Timeout(30) void cancelQueuedAndRunningFencesStageAndActuallyStopsChildProcess()throws Exception{
        String queued=task(CALLER,"cancel-queued");
        assertThat(post("/v1/tasks/"+queued+":cancel",OTHER,new Cancel("wrong",1)).status()).isEqualTo(404);
        var canceled=cancelTask(queued,CALLER,"queued",1);assertThat(canceled.status()).isEqualTo("CANCELED");
        assertThat(canceled.fencedAttempts()).isZero();assertThat(cancelTask(queued,CALLER,"queued",1).replayed()).isTrue();
        assertThat(post("/v1/tasks/"+queued+":cancel",CALLER,new Cancel("other",2)).status()).isEqualTo(409);
        var b=register(W2,"cancel-worker",PROCESS);
        assertThat(post(path(b)+"/leases:acquire",W2,new Claim("nothing")).status()).isEqualTo(204);
        String running=task(CALLER,"cancel-running");var lease=acquire(b,W2,"cancel-running");
        var g=grant(lease,OUTPUT);StageRequest stage;
        try(var layer=new WorkspaceFileLayer(lease)){stage=layer.stage(g,bytes("private canceled stage"));read(post(workspace(b,lease)+"/stage",W2,stage),Stage.class);}
        var child=new AtomicReference<ProcessHandle>();var launch=new CountDownLatch(1);
        try(var pool=Executors.newSingleThreadExecutor()){
            var work=pool.submit(()->new JavaSubprocessRuntime().runMonitoredFixture(lease.lease().inputArtifactRef(),()->{
                try{return call("GET",executionStatusPath(b,lease),W2,null).field("$.state").equals("RUNNING");}
                catch(Exception e){return false;}
            },h->{child.set(h);launch.countDown();}));
            assertThat(launch.await(5,TimeUnit.SECONDS)).isTrue();assertThat(child.get().isAlive()).isTrue();
            assertThat(post("/v1/tasks/"+running+":cancel",CALLER,new Cancel("stale",1)).status()).isEqualTo(409);
            var stopped=cancelTask(running,CALLER,"stop",2);
            assertThat(stopped.fencedAttempts()).isEqualTo(1);assertThat(stopped.status()).isEqualTo("CANCELED");
            try{work.get(5,TimeUnit.SECONDS);Assertions.fail("Fenced process returned a usable result");}
            catch(ExecutionException e){assertThat(e.getCause()).isInstanceOf(IOException.class);}
            assertThat(child.get().isAlive()).isFalse();
            var state=read(call("GET",executionStatusPath(b,lease),W2,null),LeaseStatus.class);
            assertThat(state.state()).isEqualTo("CANCELED");assertThat(state.heartbeatSequence()).isZero();
            assertThat(cancelTask(running,CALLER,"stop",2).replayed()).isTrue();
        }
        assertThat(post(workspace(b,lease)+"/promote",W2,promotion(g,stage)).status()).isEqualTo(409);
        assertThat(post(attemptPath(b,lease)+"/events",W2,new JavaSubprocessRuntime().execute(lease)).status()).isEqualTo(409);
        assertThat(post(attemptPath(b,lease)+":heartbeat",W2,new LeaseHeartbeat(1,1)).status()).isEqualTo(409);
        assertThat(count("cp_artifact")).isZero();assertThat(count("cp_inbox")).isZero();assertThat(count("cp_workspace_stage")).isEqualTo(1);
        assertThat(call("GET",ownerFile(lease,OUTPUT),CALLER,null).status()).isEqualTo(404);
        task(CALLER,"after-cancel");assertThat(acquire(b,W2,"next").lease().controlTaskId()).isNotEqualTo(running);
        assertThat(count("cp_task_termination")).isEqualTo(2);
        System.out.println("M15 cancellation: real fixture child stopped (ProcessHandle no longer alive), staged output fenced, capacity immediately reusable.");
    }
    @Test @Timeout(30) void completionAndCancellationRaceProducesOneTerminalTransition()throws Exception{
        String task=task(CALLER,"race-cancel");var a=register(W1,"race-cancel",DIRECT);var l=acquire(a,W1,"race");
        var done=new InProcessToolRuntime().execute(l);Response complete,cancel;
        try(var pool=Executors.newFixedThreadPool(2)){
            var gate=new CountDownLatch(1);
            var f1=pool.submit(()->{gate.await();return post(attemptPath(a,l)+"/events",W1,done);});
            var f2=pool.submit(()->{gate.await();return post("/v1/tasks/"+task+":cancel",CALLER,new Cancel("compete",2));});
            gate.countDown();complete=f1.get(20,TimeUnit.SECONDS);cancel=f2.get(20,TimeUnit.SECONDS);
        }
        assertThat(List.of(complete.status(),cancel.status())).containsExactlyInAnyOrder(200,409);
        assertThat(count("cp_artifact")).isEqualTo(complete.status()==200?1:0);
        assertThat(count("cp_inbox")).isEqualTo(complete.status()==200?1:0);
        assertThat(count("cp_task_termination")).isEqualTo(cancel.status()==200?1:0);
        assertThat(db.queryForObject("SELECT count(*) FROM cp_task_event WHERE event_type IN ('TaskCompleted','TaskCanceled')",Long.class)).isEqualTo(1);
    }
    @Test void ownerDisposesRevokedQueuedAndRunningOrExpiredLease()throws Exception{
        task(CALLER,"owner-disposal");var a=register(W1,"owner",DIRECT);var b=register(W2,"delegate",PROCESS);
        var owner=acquire(a,W1,"owner");complete(a,W1,owner,new InProcessToolRuntime().execute(owner));
        var d=delegate(owner,"dispose",1,WorkspaceContract.SEED,DELEGATED_OUTPUT);
        var running=admitDelegate(owner,d,"running-dispose");var l=acquire(b,W2,"running");
        var queued=admitDelegate(owner,d,"queued-dispose");
        String runningId=running.admission().task().controlTaskId(),queuedId=queued.admission().task().controlTaskId();
        assertThat(post("/v1/tasks/"+runningId+":dispose",OTHER,new Dispose("premature",2,"WORKSPACE_AUTHORITY_LOST")).status()).isEqualTo(409);
        read(post(delegationRoute(owner,d)+":revoke",CALLER,null),Delegation.class);
        assertThat(read(call("GET",executionStatusPath(b,l),W2,null),LeaseStatus.class).state()).isEqualTo("AUTHORITY_LOST");
        assertThat(post("/v1/tasks/"+runningId+":dispose",CALLER,new Dispose("wrong",2,"WORKSPACE_AUTHORITY_LOST")).status()).isEqualTo(404);
        var stopped=read(post("/v1/tasks/"+runningId+":dispose",OTHER,new Dispose("dispose-running",2,"WORKSPACE_AUTHORITY_LOST")),Receipt.class);
        assertThat(stopped.status()).isEqualTo("FAILED");assertThat(stopped.fencedAttempts()).isEqualTo(1);
        var pending=read(post("/v1/tasks/"+queuedId+":dispose",OTHER,new Dispose("dispose-queued",1,"WORKSPACE_AUTHORITY_LOST")),Receipt.class);
        assertThat(pending.status()).isEqualTo("FAILED");assertThat(pending.fencedAttempts()).isZero();
        assertThat(read(call("GET",executionStatusPath(b,l),W2,null),LeaseStatus.class).state()).isEqualTo("FAILED");
        assertThat(post(attemptPath(b,l)+"/events",W2,new JavaSubprocessRuntime().execute(l)).status()).isEqualTo(409);
        assertThat(post(path(a)+"/leases:reclaim",W1,new Reclaim("failed",l.lease().attemptId(),1)).status()).isEqualTo(409);
        String expired=task(OTHER,"unrecovered");var e=acquire(b,W2,"lease-expiry");
        assertThat(post("/v1/tasks/"+expired+":dispose",OTHER,new Dispose("early",2,"LEASE_EXPIRED")).status()).isEqualTo(409);
        expireLease(e);
        var failure=read(post("/v1/tasks/"+expired+":dispose",OTHER,new Dispose("expire",2,"LEASE_EXPIRED")),Receipt.class);
        assertThat(failure.status()).isEqualTo("FAILED");assertThat(failure.fencedAttempts()).isEqualTo(1);
        assertThat(read(post("/v1/tasks/"+expired+":dispose",OTHER,new Dispose("expire",2,"LEASE_EXPIRED")),Receipt.class).replayed()).isTrue();
        assertThat(post(path(b)+"/leases:acquire",W2,new Claim("empty")).status()).isEqualTo(204);
        assertThat(count("cp_artifact")).isEqualTo(1);assertThat(count("cp_inbox")).isEqualTo(1);
    }
    @Test @Timeout(30) void a2aCancelTerminatesExistingSseWithoutArtifact()throws Exception{
        Map<String,Object> body=Map.of("message",Map.of("messageId","cancel-stream","role","ROLE_USER",
            "parts",List.of(Map.of("text","artifact://sample@v1"))),"configuration",Map.of("returnImmediately",true));
        var admitted=post("/message:send",CALLER,body);assertThat(admitted.status()).isEqualTo(200);String aid=admitted.field("$.task.id");
        var a=register(W1,"a2a-cancel",DIRECT);var l=acquire(a,W1,"a2a-running");
        var stream=http.send(req("POST","/tasks/"+aid+":subscribe",CALLER,null,"text/event-stream"),HttpResponse.BodyHandlers.ofInputStream());
        assertThat(stream.statusCode()).isEqualTo(200);
        try(var reader=new BufferedReader(new InputStreamReader(stream.body()))){
            assertThat(next(reader).path("task").path("status").path("state").asText()).isEqualTo("TASK_STATE_WORKING");
            var cancel=post("/tasks/"+aid+":cancel",CALLER,null);assertThat(cancel.status()).isEqualTo(200);
            assertThat(cancel.field("$.status.state")).isEqualTo("TASK_STATE_CANCELED");
            var terminal=next(reader);assertThat(terminal.path("statusUpdate").path("status").path("state").asText()).isEqualTo("TASK_STATE_CANCELED");
            assertThat(terminal.has("artifactUpdate")).isFalse();assertThat(next(reader)).isNull();
        }
        assertThat(call("GET","/tasks/"+aid,CALLER,null).field("$.status.state")).isEqualTo("TASK_STATE_CANCELED");
        assertThat(post("/message:send",CALLER,body).field("$.task.id")).isEqualTo(aid);
        assertThat(post("/message:send",CALLER,body).field("$.task.status.state")).isEqualTo("TASK_STATE_CANCELED");
        assertThat(post("/tasks/"+aid+":cancel",CALLER,null).status()).isEqualTo(400);
        assertThat(http.send(req("POST","/tasks/"+aid+":subscribe",CALLER,null,"text/event-stream"),HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(400);
        assertThat(post(attemptPath(a,l)+"/events",W1,new InProcessToolRuntime().execute(l)).status()).isEqualTo(409);
        assertThat(count("cp_artifact")).isZero();assertThat(count("cp_inbox")).isZero();
    }
    @Test void graphCancelBeforeExternalDispatchPreservesCompletedNodesAndPreventsRelease()throws Exception{
        var admitted=post("/v1/task-graphs",CALLER,Map.of("submissionKey","cancel-graph","inputArtifactRef","artifact://sample@v1"));
        assertThat(admitted.status()).isEqualTo(201);String root=admitted.field("$.graph.rootTaskId"),graph=admitted.field("$.graph.graphId");
        var local=register(W1,"local-graph-cancel",DIRECT);var remote=register(W4,"remote-graph-cancel",REMOTE);
        var prep=acquireProfile(local,W1,"prepare",LOCAL_GRAPH);complete(local,W1,prep,new InProcessToolRuntime().execute(prep));
        var result=cancelTask(root,CALLER,"graph-cancel",revision(root));
        assertThat(result.canceledChildren()).isEqualTo(2);assertThat(result.fencedAttempts()).isZero();assertThat(result.status()).isEqualTo("CANCELED");
        assertThat(call("GET","/v1/task-graphs/"+graph,CALLER,null).field("$.status")).isEqualTo("CANCELED");
        assertThat(call("GET","/v1/task-graphs/"+graph,CALLER,null).field("$.nodes[?(@.nodeId == 'combine')].status")).contains("CANCELED");
        assertThat(post(path(remote)+"/leases:acquire",W4,new Claim("no-remote",REMOTE_GRAPH)).status()).isEqualTo(204);
        assertThat(count("cp_a2a_dispatch")).isZero();assertThat(count("cp_artifact")).isEqualTo(1);assertThat(count("cp_inbox")).isZero();
        assertThat(db.queryForObject("SELECT count(*) FROM cp_task WHERE status='CANCELED'",Long.class)).isEqualTo(3);
    }

    @Test void runningGraphChildIsFencedAndBusyChildTransitionConflictsWithoutDeadlock()throws Exception{
        var admitted=post("/v1/task-graphs",CALLER,Map.of("submissionKey","running-graph-cancel","inputArtifactRef","artifact://sample@v1"));
        String root=admitted.field("$.graph.rootTaskId");var a=register(W1,"running-graph",DIRECT);
        var l=acquireProfile(a,W1,"prepare-running",LOCAL_GRAPH);
        try(var conn=db.getDataSource().getConnection()){
            conn.setAutoCommit(false);
            try(var statement=conn.prepareStatement("SELECT attempt_id FROM cp_attempt WHERE attempt_id=? FOR UPDATE")){
                statement.setString(1,l.lease().attemptId());statement.executeQuery();
                assertThat(post("/v1/tasks/"+root+":cancel",CALLER,new Cancel("busy",revision(root))).status()).isEqualTo(409);
            }finally{conn.rollback();}
        }
        assertThat(count("cp_task_termination")).isZero();
        var result=cancelTask(root,CALLER,"busy",revision(root));
        assertThat(result.fencedAttempts()).isEqualTo(1);assertThat(result.canceledChildren()).isEqualTo(1);
        assertThat(post(attemptPath(a,l)+"/events",W1,new InProcessToolRuntime().execute(l)).status()).isEqualTo(409);
        assertThat(count("cp_artifact")).isZero();assertThat(count("cp_inbox")).isZero();
    }

    private Finding finding(String task,String caller)throws Exception{
        return read(call("GET","/v1/tasks/"+task+"/lifecycle-finding",caller,null),Finding.class);
    }
    @Test void sweepRecordsRecoverableLeaseWithoutChangingTaskThenResolvesAfterExplicitRecovery()throws Exception{
        String task=task(CALLER,"sweep-local");var a=register(W1,"sweep-local",DIRECT);var b=register(W2,"sweep-next",PROCESS);
        var l=acquire(a,W1,"sweep");expireReg(a);
        long rev=revision(task);
        var first=sweeps.sweepOnce();assertThat(first.changed()).isEqualTo(1);
        var observed=finding(task,CALLER);
        assertThat(observed.classification()).isEqualTo("LOCAL_RECOVERY_CANDIDATE");assertThat(observed.state()).isEqualTo("ACTIVE");
        assertThat(observed.attemptId()).isEqualTo(l.lease().attemptId());assertThat(observed.taskRevision()).isEqualTo(rev);
        assertThat(call("GET","/v1/tasks/"+task+"/lifecycle-finding",OTHER,null).status()).isEqualTo(404);
        assertThat(revision(task)).isEqualTo(rev);assertThat(count("cp_attempt")).isEqualTo(1);
        assertThat(db.queryForObject("SELECT status FROM cp_attempt WHERE attempt_id=?",String.class,l.lease().attemptId())).isEqualTo("RUNNING");
        assertThat(sweeps.sweepOnce().changed()).isZero();assertThat(count("cp_lifecycle_finding")).isEqualTo(1);
        var next=reclaim(b,W2,"sweep-recover",l);assertThat(next.lease().leaseEpoch()).isEqualTo(2);
        assertThat(sweeps.sweepOnce().resolved()).isEqualTo(1);
        assertThat(finding(task,CALLER).state()).isEqualTo("RESOLVED");
        assertThat(count("cp_task_termination")).isZero();
        var trace=call("GET","/v1/tasks/"+task+"/trace",CALLER,null);
        assertThat(trace.status()).withFailMessage(trace.body()).isEqualTo(200);
        assertThat(trace.field("$.sections.lifecycleFindings[0].state")).isEqualTo("RESOLVED");
        assertThat(trace.field("$.sections.lifecycleFindings[0].attempt_id")).isEqualTo(l.lease().attemptId());
        assertThat(trace.field("$.sections.attempts[1].lease_epoch")).isEqualTo("2");
        assertThat(trace.body()).contains(l.lease().attemptId(),next.lease().attemptId(),next.binding().sessionId());

    }
    @Test void sweepReportsRevokedQueuedAndRunningWithoutTerminatingThem()throws Exception{
        task(CALLER,"sweep-owner");var a=register(W1,"owner",DIRECT);var b=register(W2,"delegate",PROCESS);
        var owner=acquire(a,W1,"owner");complete(a,W1,owner,new InProcessToolRuntime().execute(owner));
        var d=delegate(owner,"sweep-revoke",1,WorkspaceContract.SEED,DELEGATED_OUTPUT);
        var running=admitDelegate(owner,d,"sweep-running");var l=acquire(b,W2,"running");
        var queued=admitDelegate(owner,d,"sweep-queued");
        String t1=running.admission().task().controlTaskId(),t2=queued.admission().task().controlTaskId();
        read(post(delegationRoute(owner,d)+":revoke",CALLER,null),Delegation.class);
        assertThat(sweeps.sweepOnce().changed()).isEqualTo(2);
        assertThat(finding(t1,OTHER).classification()).isEqualTo("WORKSPACE_AUTHORITY_LOST");
        assertThat(finding(t2,OTHER).attemptId()).isNull();
        assertThat(finding(t2,OTHER).classification()).isEqualTo("WORKSPACE_AUTHORITY_LOST");
        assertThat(call("GET","/v1/tasks/"+t1,CALLER,null).status()).isEqualTo(404);
        assertThat(call("GET","/v1/tasks/"+t1,OTHER,null).field("$.status")).isEqualTo("RUNNING");
        assertThat(call("GET","/v1/tasks/"+t2,OTHER,null).field("$.status")).isEqualTo("ACCEPTED");
        assertThat(count("cp_task_termination")).isZero();
        read(post("/v1/tasks/"+t1+":dispose",OTHER,new Dispose("dispose-live",2,"WORKSPACE_AUTHORITY_LOST")),Receipt.class);
        read(post("/v1/tasks/"+t2+":dispose",OTHER,new Dispose("dispose-queued",1,"WORKSPACE_AUTHORITY_LOST")),Receipt.class);
        assertThat(sweeps.sweepOnce().resolved()).isEqualTo(2);
        assertThat(finding(t1,OTHER).state()).isEqualTo("RESOLVED");
    }
    private void ageStage(Grant g,boolean terminal){
        db.update("UPDATE cp_workspace_stage SET created_at=clock_timestamp()-interval '2 days' WHERE grant_id=?",g.grantId());
        if(terminal)db.update("UPDATE cp_task_event SET accepted_at=clock_timestamp()-interval '2 days' WHERE control_task_id=? AND task_revision=(SELECT revision FROM cp_task WHERE control_task_id=?)",g.controlTaskId(),g.controlTaskId());
    }
    @Test @Timeout(30) void referenceAwareGcWaitsForTerminalGraceSkipsBusyAndCollectsExactlyOnce()throws Exception{
        String first=task(CALLER,"gc-unpublished");var a=register(W1,"gc-a",DIRECT);var b=register(W2,"gc-b",PROCESS);
        var l=acquire(a,W1,"unpublished");var g=grant(l,OUTPUT);
        StageRequest stage;
        try(var layer=new WorkspaceFileLayer(l)){stage=layer.stage(g,bytes("unpublished candidate"));read(post(workspace(a,l)+"/stage",W1,stage),Stage.class);}
        ageStage(g,false);
        assertThat(sweeps.sweepOnce().reclaimedStages()).isZero(); // even old live stage
        cancelTask(first,CALLER,"cancel-stage",2);
        assertThat(sweeps.sweepOnce().reclaimedStages()).isZero(); // terminal grace still running
        ageStage(g,true);
        // Hold the source attempt row across scan: collector must not block or guess.
        try(var conn=db.getDataSource().getConnection()){
            conn.setAutoCommit(false);
            try(var stmt=conn.prepareStatement("SELECT attempt_id FROM cp_attempt WHERE attempt_id=? FOR UPDATE")){
                stmt.setString(1,l.lease().attemptId());stmt.executeQuery();
                assertThat(sweeps.sweepOnce().busy()).isPositive();
                assertThat(count("cp_workspace_stage_gc")).isZero();
            }finally{conn.rollback();}
        }
        // Published stage, even after aging, must be retained as evidence.
        String publishedTask=task(CALLER,"gc-published");var p=acquire(a,W1,"published");var pg=grant(p,OUTPUT);
        try(var layer=new WorkspaceFileLayer(p)){
            var ps=layer.stage(pg,bytes("published retained"));read(post(workspace(a,p)+"/stage",W1,ps),Stage.class);
            assertThat(read(post(workspace(a,p)+"/promote",W1,promotion(pg,ps)),Promotion.class).artifact().revision()).isEqualTo(2);
        }
        complete(a,W1,p,new InProcessToolRuntime().execute(p));ageStage(pg,true);
        // An expired/superseded private stage whose logical Task remains RUNNING is also retained.
        task(CALLER,"gc-recovery");var old=acquire(a,W1,"recovery-old");var og=grant(old,"outputs/recovery.txt");
        try(var layer=new WorkspaceFileLayer(old)){read(post(workspace(a,old)+"/stage",W1,layer.stage(og,bytes("recovery stage"))),Stage.class);}
        expireLease(old);var replacement=reclaim(b,W2,"recovery-new",old);ageStage(og,true);
        assertThat(replacement.binding().sessionId()).isEqualTo(old.binding().sessionId());
        SweepResult x,y;
        try(var pool=Executors.newFixedThreadPool(2)){
            var gate=new CountDownLatch(1);
            var f1=pool.submit(()->{gate.await();return sweeps.sweepOnce();});
            var f2=pool.submit(()->{gate.await();return sweeps.sweepOnce();});
            gate.countDown();x=f1.get(15,TimeUnit.SECONDS);y=f2.get(15,TimeUnit.SECONDS);
        }
        assertThat(x.reclaimedStages()+y.reclaimedStages()).isEqualTo(1);
        assertThat(count("cp_workspace_stage_gc")).isEqualTo(1);
        assertThat(db.queryForObject("SELECT content_digest FROM cp_workspace_stage_gc WHERE grant_id=?",String.class,g.grantId())).isEqualTo(stage.contentDigest());
        assertThat(db.queryForObject("SELECT byte_length FROM cp_workspace_stage_gc WHERE grant_id=?",Integer.class,g.grantId())).isEqualTo(bytes("unpublished candidate").length);
        assertThat(db.queryForObject("SELECT count(*) FROM cp_workspace_stage WHERE grant_id=?",Long.class,g.grantId())).isZero();
        assertThat(count("cp_workspace_stage")).isEqualTo(2);assertThat(count("cp_workspace_write_grant")).isEqualTo(3);
        assertThat(count("cp_workspace_artifact")).isEqualTo(2);assertThat(count("cp_runtime_session")).isEqualTo(3);
        assertThat(count("cp_workspace")).isEqualTo(1);assertThat(count("cp_artifact")).isEqualTo(1);assertThat(count("cp_inbox")).isEqualTo(1);
        assertThat(post(workspace(a,l)+"/stage",W1,stage).status()).isEqualTo(409);
        assertThat(sweeps.sweepOnce().reclaimedStages()).isZero();
        assertThat(contents(read(call("GET",ownerFile(p,OUTPUT),CALLER,null),Snapshot.class))).isEqualTo("published retained");
        assertThat(db.queryForObject("SELECT status FROM cp_task WHERE control_task_id=?",String.class,publishedTask)).isEqualTo("COMPLETED");
        var trace=call("GET","/v1/tasks/"+first+"/trace",CALLER,null);
        assertThat(trace.status()).withFailMessage(trace.body()).isEqualTo(200);
        assertThat(trace.field("$.sections.terminations[0].terminal_status")).isEqualTo("CANCELED");
        assertThat(trace.field("$.sections.workspaceGrants[0].state")).isEqualTo("RECLAIMED");
        assertThat(trace.field("$.sections.stageGcReceipts[0].grant_id")).isEqualTo(g.grantId());
        assertThat(trace.field("$.sections.stageGcReceipts[0].byte_length")).isEqualTo(String.valueOf(bytes("unpublished candidate").length));
        assertThat(trace.body()).doesNotContain(pg.grantId(),og.grantId(),"unpublished candidate","published retained");
        System.out.println("M16 GC: old terminal unreferenced payload reclaimed once; live/recovery and published stages protected; grace period and busy lock respected.");
    }
}
