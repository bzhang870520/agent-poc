package io.agentpoc;

import com.jayway.jsonpath.JsonPath;
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import io.agentpoc.domain.Contracts.Lease;
import io.agentpoc.lifecycle.LifecycleSweepService;
import tools.jackson.databind.ObjectMapper;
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
import java.time.Instant;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;

import static org.assertj.core.api.Assertions.assertThat;
@SpringBootTest(webEnvironment=SpringBootTest.WebEnvironment.RANDOM_PORT)
class GovernanceIntegrationTest {
    private static final EmbeddedPostgres PG=start();
    private static final String A="fixture-agent-a",B="fixture-agent-b",W1="fixture-worker-a",W2="fixture-worker-b",
        H="fixture-employee",P="fixture-approver",DENIED="fixture-denied";
    private static EmbeddedPostgres start(){try{return EmbeddedPostgres.builder().setServerConfig("unix_socket_directories","").start();}catch(IOException e){throw new ExceptionInInitializerError(e);}}
    @DynamicPropertySource static void props(DynamicPropertyRegistry r){
        r.add("spring.datasource.url",()->PG.getJdbcUrl("postgres","postgres"));r.add("spring.datasource.username",()->"postgres");
        r.add("spring.datasource.password",()->"");r.add("poc.caller-token",()->A);r.add("poc.other-token",()->B);
        r.add("poc.worker-token",()->W1);r.add("poc.worker-b-token",()->W2);r.add("poc.employee-token",()->H);
        r.add("poc.approver-token",()->P);r.add("poc.denied-token",()->DENIED);
    }
    @Autowired ObjectMapper json;@Autowired JdbcTemplate db;@Autowired LifecycleSweepService sweeps;@LocalServerPort int port;
    private final HttpClient http=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    @BeforeEach void clean(){
        db.execute("TRUNCATE cp_task,cp_delegation,cp_governance_audit CASCADE");
        db.update("UPDATE cp_permission_epoch SET permission_epoch=1 WHERE tenant_id='tenant-01'");
        db.update("UPDATE fixture_target SET version=1,contents='initial' WHERE target_ref='fixture-record'");
    }
    @AfterAll static void stop()throws IOException{PG.close();}
    record Resp(int code,String body){String field(String p){return JsonPath.read(body,p).toString();}}
    Resp request(String method,String path,String token,Object body)throws Exception{
        var b=HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+port+path)).timeout(Duration.ofSeconds(15));
        if(token!=null)b.header("Authorization","Bearer "+token);
        if(body!=null)b.header("Content-Type","application/json");
        var r=http.send(b.method(method,body==null?HttpRequest.BodyPublishers.noBody():HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body))).build(),
                HttpResponse.BodyHandlers.ofString());
        return new Resp(r.statusCode(),r.body());
    }
    Resp post(String path,String token,Object body)throws Exception{return request("POST",path,token,body);}
    Resp get(String path,String token)throws Exception{return request("GET",path,token,null);}
    Map<String,Object> delegation(String delegate,String parent,String target,String action,Instant expires,boolean redelegate){
        var m=new HashMap<String,Object>();
        m.put("delegateId",delegate);if(parent!=null)m.put("parentDelegationId",parent);m.put("targetRef",target);m.put("actionType",action);
        m.put("validUntil",expires.toString());m.put("canRedelegate",redelegate);return m;
    }
    record Chain(String root,String leaf,Instant expiry){}
    Chain grant()throws Exception{
        Instant expiry=Instant.now().plusSeconds(600);
        var root=post("/v1/delegations",H,delegation("agent-01",null,"fixture-record","UPDATE",expiry,true));
        assertThat(root.code()).isEqualTo(201);
        String parent=root.field("$.delegationId");
        var child=post("/v1/delegations",A,delegation("agent-02",parent,"fixture-record","UPDATE",expiry.minusSeconds(60),false));
        assertThat(child.code()).isEqualTo(201);
        return new Chain(parent,child.field("$.delegationId"),expiry);
    }
    Map<String,Object> submitBody(String key,String leaf,long version,String value){
        return Map.of("submissionKey",key,"executionMode","ON_BEHALF_OF","delegationId",leaf,"targetRef","fixture-record","expectedVersion",version,"payload",value);
    }
    record Action(String task,String action,String approval,String hash){}
    Action submit(Chain c,String key,long version,String value)throws Exception{
        var r=post("/v1/governed-tasks",B,submitBody(key,c.leaf(),version,value));
        assertThat(r.code()).withFailMessage(r.body()).isEqualTo(201);
        assertThat(r.field("$.action.taskStatus")).isEqualTo("WAITING_APPROVAL");
        return new Action(r.field("$.action.taskId"),r.field("$.action.actionId"),r.field("$.action.approvalId"),r.field("$.action.payloadHash"));
    }
    Resp decide(Action a,String token,String decision,String hash)throws Exception{
        return post("/v1/approvals/"+a.approval()+":decide",token,Map.of("decision",decision,"payloadHash",hash));
    }
    void approve(Action a)throws Exception{
        var approval=get("/v1/approvals/"+a.approval(),P);
        assertThat(approval.code()).isEqualTo(200);assertThat(approval.field("$.payloadHash")).isEqualTo(a.hash());
        assertThat(decide(a,P,"APPROVED",a.hash()).field("$.taskStatus")).isEqualTo("ACCEPTED");
    }
    Lease claim(String worker)throws Exception{
        var r=post("/v1/worker-leases:acquire?profile=governed-v1",worker,null);
        assertThat(r.code()).withFailMessage(r.body()).isEqualTo(200);
        return json.readValue(r.body(),Lease.class);
    }
    Resp apply(Lease l,String worker,boolean loss)throws Exception{
        return post("/v1/governed-executions/"+l.attemptId()+":apply",worker,Map.of("leaseEpoch",l.leaseEpoch(),"simulateLostReceipt",loss));
    }
    void expire(Lease l){db.update("UPDATE cp_attempt SET expires_at=clock_timestamp()-interval '1 second' WHERE attempt_id=?",l.attemptId());}
    long count(String table){return db.queryForObject("SELECT count(*) FROM "+table,Long.class);}
    long version(){return db.queryForObject("SELECT version FROM fixture_target WHERE target_ref='fixture-record'",Long.class);}
    String contents(){return db.queryForObject("SELECT contents FROM fixture_target WHERE target_ref='fixture-record'",String.class);}

    @Test void narrowingApprovalAndIdentityIsolation()throws Exception{
        Chain c=grant();
        assertThat(post("/v1/delegations",A,delegation("agent-02",c.root(),"fixture-record","UPDATE",c.expiry().plusSeconds(10),false)).code()).isEqualTo(403);
        assertThat(post("/v1/delegations",A,delegation("agent-02",c.root(),"forbidden-record","UPDATE",c.expiry().minusSeconds(10),false)).code()).isEqualTo(400);
        assertThat(post("/v1/delegations",B,delegation("agent-01",c.leaf(),"fixture-record","UPDATE",c.expiry().minusSeconds(120),false)).code()).isEqualTo(403);
        assertThat(count("cp_delegation")).isEqualTo(2);
        assertThat(post("/v1/governed-tasks",A,submitBody("wrong-owner",c.leaf(),1,"changed")).code()).isEqualTo(403);
        Map<String,Object> wrongMode=new HashMap<>(submitBody("self",c.leaf(),1,"changed"));wrongMode.put("executionMode","AS_SELF");
        assertThat(post("/v1/governed-tasks",B,wrongMode).code()).isEqualTo(400);
        Action a=submit(c,"approval",1,"approved value");
        var replay=post("/v1/governed-tasks",B,submitBody("approval",c.leaf(),1,"approved value"));
        assertThat(replay.code()).isEqualTo(200);assertThat(replay.field("$.action.taskId")).isEqualTo(a.task());
        assertThat(post("/v1/governed-tasks",B,submitBody("approval",c.leaf(),1,"different")).code()).isEqualTo(409);
        assertThat(get("/v1/governed-tasks/"+a.task(),A).code()).isEqualTo(404);
        assertThat(post("/v1/worker-leases:acquire?profile=governed-v1",W1,null).code()).isEqualTo(204);
        assertThat(decide(a,B,"APPROVED",a.hash()).code()).isEqualTo(403);
        assertThat(decide(a,H,"APPROVED",a.hash()).code()).isEqualTo(403);
        assertThat(decide(a,P,"APPROVED","wrong").code()).isEqualTo(409);
        assertThat(get("/v1/approvals/"+a.approval(),P).field("$.payload")).isEqualTo("approved value");
        assertThat(decide(a,P,"DENIED",a.hash()).field("$.taskStatus")).isEqualTo("FAILED");
        assertThat(decide(a,P,"APPROVED",a.hash()).code()).isEqualTo(409);
        assertThat(count("cp_dispatch")).isZero();assertThat(count("fixture_target_receipt")).isZero();
        assertThat(version()).isEqualTo(1);
    }
    @Test void approvedR1CannotWriteChangedR2()throws Exception{
        var a=submit(grant(),"r1",1,"approved R1");approve(a);
        db.update("UPDATE fixture_target SET version=2,contents='external R2' WHERE target_ref='fixture-record'");
        Lease l=claim(W1);
        assertThat(apply(l,W1,false).code()).isEqualTo(409);
        assertThat(version()).isEqualTo(2);assertThat(contents()).isEqualTo("external R2");
        assertThat(count("fixture_target_receipt")).isZero();
        assertThat(get("/v1/governed-tasks/"+a.task(),B).field("$.taskStatus")).isEqualTo("FAILED");
        assertThat(count("cp_inbox")).isZero();
    }
    @Test void revokedAncestorBlocksPreviouslyApprovedLiveLease()throws Exception{
        var c=grant();var a=submit(c,"revoke",1,"no longer authorized");approve(a);Lease l=claim(W1);
        assertThat(post("/v1/delegations/"+c.root()+":revoke",B,null).code()).isEqualTo(403);
        assertThat(post("/v1/delegations/"+c.root()+":revoke",H,null).code()).isEqualTo(200);
        assertThat(db.queryForObject("SELECT permission_epoch FROM cp_permission_epoch",Long.class)).isEqualTo(2);
        assertThat(apply(l,W1,false).code()).isEqualTo(403);assertThat(count("fixture_target_receipt")).isZero();
        assertThat(db.queryForObject("SELECT count(*) FROM cp_governance_audit WHERE event_type='PolicyDeniedAtDispatch'",Long.class)).isEqualTo(1);
        assertThat(get("/v1/governed-tasks/"+a.task(),B).field("$.taskStatus")).isEqualTo("FAILED");
        expire(l);assertThat(post("/v1/governed-tasks/"+a.task()+":rebind",B,null).code()).isEqualTo(409);
        assertThat(version()).isEqualTo(1);
    }
    @Test void expiredLeaseRebindToSecondWorkerAndFenceOldWorker()throws Exception{
        var a=submit(grant(),"rebind",1,"only one update");approve(a);
        Lease old=claim(W1);
        assertThat(post("/v1/governed-tasks/"+a.task()+":rebind",B,null).code()).isEqualTo(409);
        expire(old);assertThat(post("/v1/governed-tasks/"+a.task()+":rebind",B,null).field("$.taskStatus")).isEqualTo("ACCEPTED");
        Lease fresh=claim(W2);
        assertThat(fresh.controlTaskId()).isEqualTo(old.controlTaskId());
        assertThat(fresh.attemptId()).isNotEqualTo(old.attemptId());assertThat(fresh.leaseEpoch()).isEqualTo(old.leaseEpoch()+1);
        assertThat(apply(old,W1,false).code()).isEqualTo(409);
        assertThat(apply(fresh,W1,false).code()).isEqualTo(404);
        assertThat(post("/v1/executions/"+fresh.attemptId()+"/events",W2,
            Map.of("eventId","bypass","leaseEpoch",fresh.leaseEpoch(),"producerSequence",1,"result","fake")).code()).isEqualTo(403);
        assertThat(version()).isEqualTo(1);
        Resp done=apply(fresh,W2,false);assertThat(done.code()).withFailMessage(done.body()).isEqualTo(200);
        assertThat(done.field("$.taskStatus")).isEqualTo("COMPLETED");
        assertThat(apply(fresh,W2,false).code()).isEqualTo(409);
        assertThat(version()).isEqualTo(2);assertThat(contents()).isEqualTo("only one update");
        assertThat(count("cp_attempt")).isEqualTo(2);assertThat(count("fixture_target_receipt")).isEqualTo(1);assertThat(count("cp_inbox")).isEqualTo(1);
        assertThat(db.queryForList("SELECT status FROM cp_attempt ORDER BY lease_epoch",String.class)).containsExactly("EXPIRED","SUCCEEDED");
    }
    @Test void lostAcknowledgmentReconcilesActualTargetLedgerWithoutSecondWrite()throws Exception{
        Chain c=grant();Action a=submit(c,"unknown",1,"committed once");approve(a);Lease l=claim(W1);
        Resp unknown=apply(l,W1,true);
        assertThat(unknown.code()).withFailMessage(unknown.body()).isEqualTo(202);
        assertThat(unknown.field("$.taskStatus")).isEqualTo("RECONCILING");
        sweeps.sweepOnce();
        assertThat(get("/v1/tasks/"+a.task()+"/lifecycle-finding",B).field("$.classification")).isEqualTo("GOVERNED_RECONCILIATION_REQUIRED");
        assertThat(get("/v1/tasks/"+a.task()+"/lifecycle-finding",B).field("$.state")).isEqualTo("ACTIVE");
        long taskRevision=db.queryForObject("SELECT revision FROM cp_task WHERE control_task_id=?",Long.class,a.task());
        assertThat(post("/v1/tasks/"+a.task()+":cancel",B,Map.of("operationKey","not-an-undo","expectedRevision",taskRevision)).code()).isEqualTo(409);
        assertThat(db.queryForObject("SELECT status FROM cp_task WHERE control_task_id=?",String.class,a.task())).isEqualTo("RECONCILING");
        assertThat(count("cp_task_termination")).isZero();
        assertThat(version()).isEqualTo(2);assertThat(count("fixture_target_receipt")).isEqualTo(1);
        assertThat(count("cp_inbox")).isZero();assertThat(apply(l,W1,false).code()).isEqualTo(409);
        assertThat(post("/v1/governed-tasks/"+a.task()+":rebind",B,null).code()).isEqualTo(409);
        assertThat(post("/v1/governed-tasks/"+a.task()+":reconcile",A,null).code()).isEqualTo(404);
        expire(l);
        assertThat(post("/v1/delegations/"+c.root()+":revoke",H,null).code()).isEqualTo(200);
        var done=post("/v1/governed-tasks/"+a.task()+":reconcile",B,null);
        assertThat(done.code()).withFailMessage(done.body()).isEqualTo(200);
        assertThat(done.field("$.taskStatus")).isEqualTo("COMPLETED");
        sweeps.sweepOnce();
        assertThat(get("/v1/tasks/"+a.task()+"/lifecycle-finding",B).field("$.state")).isEqualTo("RESOLVED");
        String receipt=done.field("$.targetReceiptId");
        assertThat(post("/v1/governed-tasks/"+a.task()+":reconcile",B,null).field("$.targetReceiptId")).isEqualTo(receipt);
        assertThat(count("fixture_target_receipt")).isEqualTo(1);
        assertThat(count("cp_inbox")).isEqualTo(1);assertThat(version()).isEqualTo(2);assertThat(contents()).isEqualTo("committed once");
        var trace=get("/v1/tasks/"+a.task()+"/trace",B);
        assertThat(trace.code()).withFailMessage(trace.body()).isEqualTo(200);
        assertThat(trace.field("$.sections.targetReceipts[0].receipt_id")).isEqualTo(receipt);
        assertThat(trace.field("$.sections.approvals[0].decision")).isEqualTo("APPROVED");
        assertThat(trace.field("$.sections.governedActions[0].status")).isEqualTo("CONFIRMED");
        assertThat(trace.field("$.sections.lifecycleFindings[0].state")).isEqualTo("RESOLVED");
        assertThat(trace.body()).contains("OutcomeUnknown","TargetConfirmed").doesNotContain("committed once",
            "DelegationIssued","DelegationRevoked","payload_hash","target_ref");
        assertThat(get("/v1/tasks/"+a.task()+"/trace",A).code()).isEqualTo(404);

    }
    @Test void expiredApprovalBlocksExecutionEvenWithLiveWorker()throws Exception{
        var a=submit(grant(),"expired-approval",1,"not allowed");approve(a);var l=claim(W1);
        db.update("UPDATE cp_approval SET expires_at=clock_timestamp()-interval '1 second' WHERE approval_id=?",a.approval());
        assertThat(apply(l,W1,false).code()).isEqualTo(403);
        assertThat(get("/v1/governed-tasks/"+a.task(),B).field("$.taskStatus")).isEqualTo("FAILED");
        assertThat(count("fixture_target_receipt")).isZero();assertThat(version()).isEqualTo(1);
    }

    @Test void provenNoEffectRequeuesSameActionAndFencesOldDispatch()throws Exception{
        var a=submit(grant(),"no-effect",1,"after no effect");approve(a);var old=claim(W1);
        var unknown=post("/v1/governed-executions/"+old.attemptId()+":apply",W1,
                Map.of("leaseEpoch",old.leaseEpoch(),"simulateLostBeforeTarget",true));
        assertThat(unknown.code()).isEqualTo(202);assertThat(version()).isEqualTo(1);
        assertThat(count("fixture_target_receipt")).isZero();
        assertThat(post("/v1/governed-tasks/"+a.task()+":rebind",B,null).code()).isEqualTo(409);
        var recovered=post("/v1/governed-tasks/"+a.task()+":reconcile",B,null);
        assertThat(recovered.field("$.taskStatus")).isEqualTo("ACCEPTED");
        assertThat(recovered.field("$.actionId")).isEqualTo(a.action());
        var fresh=claim(W2);
        assertThat(fresh.leaseEpoch()).isEqualTo(old.leaseEpoch()+1);
        assertThat(apply(old,W1,false).code()).isEqualTo(409);
        assertThat(apply(fresh,W2,false).field("$.taskStatus")).isEqualTo("COMPLETED");
        assertThat(count("fixture_target_receipt")).isEqualTo(1);assertThat(version()).isEqualTo(2);
    }
    @Test void concurrentApplyCannotWriteTwice()throws Exception{
        var a=submit(grant(),"concurrent",1,"once");approve(a);var l=claim(W1);
        try(var pool=Executors.newFixedThreadPool(2)){
            var go=new CountDownLatch(1);
            var first=pool.submit(()->{go.await();return apply(l,W1,false);});
            var second=pool.submit(()->{go.await();return apply(l,W1,false);});
            go.countDown();
            assertThat(Set.of(first.get(20,TimeUnit.SECONDS).code(),second.get(20,TimeUnit.SECONDS).code())).containsExactlyInAnyOrder(200,409);
        }
        assertThat(version()).isEqualTo(2);assertThat(count("fixture_target_receipt")).isEqualTo(1);
        assertThat(count("cp_inbox")).isEqualTo(1);
    }

    @Test void sweepDoesNotTreatLiveDispatchedGovernedAttemptAsUnknownUntilLeaseExpires()throws Exception{
        Chain c=grant();Action a=submit(c,"dispatched-sweep",1,"fixture");approve(a);Lease l=claim(W1);
        // Model the journal's dispatched-but-not-yet-acknowledged interval, without sending an external write.
        db.update("UPDATE cp_governed_action SET status='DISPATCHED',dispatched_attempt_id=? WHERE task_id=?",l.attemptId(),a.task());
        assertThat(sweeps.sweepOnce().changed()).isZero();
        assertThat(get("/v1/tasks/"+a.task()+"/lifecycle-finding",B).code()).isEqualTo(404);
        expire(l);
        assertThat(sweeps.sweepOnce().changed()).isEqualTo(1);
        assertThat(get("/v1/tasks/"+a.task()+"/lifecycle-finding",B).field("$.classification")).isEqualTo("GOVERNED_RECONCILIATION_REQUIRED");
        assertThat(version()).isEqualTo(1);assertThat(count("fixture_target_receipt")).isZero();
    }
}
