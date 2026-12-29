package io.agentpoc;

import com.jayway.jsonpath.JsonPath;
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
}
