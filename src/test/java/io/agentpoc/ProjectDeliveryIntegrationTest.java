package io.agentpoc;

import io.agentpoc.domain.Contracts.CreateTask;
import io.agentpoc.project.ProjectDeliveryService;
import io.agentpoc.project.ProjectDeliveryService.*;
import io.agentpoc.worker.InProcessToolRuntime;
import io.agentpoc.worker.WorkerGateway;
import io.agentpoc.worker.WorkerGateway.*;
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import static org.assertj.core.api.Assertions.assertThat;

class ProjectDeliveryIntegrationTest {
    static final String MANAGER="m20-manager",PRODUCT="m20-product",ARCH="m20-architect",DEV="m20-dev",QA="m20-qa",
        OTHER="m20-outside",WORKER="m20-worker",DENIED="m20-denied";
    static final String BASE="/v1/projects",WORKER_BASE="/v1/worker-gateway/registrations";
    final HttpClient http=HttpClient.newHttpClient();
    private ConfigurableApplicationContext start(EmbeddedPostgres pg,boolean roles){
        var options=new ArrayList<>(List.of("--server.port=0","--server.address=127.0.0.1","--spring.main.banner-mode=off",
            "--spring.datasource.url="+pg.getJdbcUrl("postgres","postgres"),"--spring.datasource.username=postgres","--spring.datasource.password=",
            "--poc.caller-token="+MANAGER,"--poc.other-token="+OTHER,"--poc.denied-token="+DENIED,
            "--poc.worker-token="+WORKER,"--poc.worker-gateway.required=true","--poc.openai.enabled=false"));
        options.addAll(List.of("--poc.project-product-token="+(roles?PRODUCT:""),"--poc.project-architect-token="+(roles?ARCH:""),
            "--poc.project-developer-token="+(roles?DEV:""),"--poc.project-qa-token="+(roles?QA:"")));
        return SpringApplication.run(ControlPlaneApplication.class,options.toArray(String[]::new));
    }
    record Resp(int status,JsonNode body){}
    private Resp call(ConfigurableApplicationContext ctx,String verb,String path,String token,Object value)throws Exception{
        var json=ctx.getBean(ObjectMapper.class);
        String body=value==null?null:json.writeValueAsString(value);
        var request=HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+ctx.getEnvironment().getRequiredProperty("local.server.port")+path))
            .timeout(Duration.ofSeconds(20)).header("Content-Type","application/json");
        if(token!=null)request.header("Authorization","Bearer "+token);
        var response=http.send(request.method(verb,body==null?HttpRequest.BodyPublishers.noBody():HttpRequest.BodyPublishers.ofString(body)).build(),
            HttpResponse.BodyHandlers.ofString());
        return new Resp(response.statusCode(),response.body().isBlank()?null:json.readTree(response.body()));
    }
    private JsonNode expect(Resp r,int code){assertThat(r.status()).withFailMessage(String.valueOf(r.body())).isEqualTo(code);return r.body();}
    private Resp post(ConfigurableApplicationContext c,String p,String t,Object b)throws Exception{return call(c,"POST",p,t,b);}
    private JsonNode get(ConfigurableApplicationContext c,String p,String t)throws Exception{return expect(call(c,"GET",p,t,null),200);}
    private String path(String id,String node){return BASE+"/"+id+"/work-items/"+node;}
    private JsonNode item(JsonNode project,String id){
        for(JsonNode row:project.path("workItems"))if(row.path("nodeId").asText().equals(id))return row;
        throw new AssertionError("No work item "+id);
    }
    private String project(ConfigurableApplicationContext c,String key)throws Exception{
        return expect(post(c,BASE,MANAGER,new Create(key,ProjectDeliveryService.GOAL)),201).path("project").path("projectId").asText();
    }
    private Registration register(ConfigurableApplicationContext c)throws Exception{
        var response=expect(post(c,WORKER_BASE,WORKER,new Register("project-worker",WorkerGateway.DIRECT,WorkerGateway.VERSION)),200);
        return c.getBean(ObjectMapper.class).readValue(response.toString(),Registration.class);
    }
    private JsonNode accept(ConfigurableApplicationContext c,String p,String n,String actor,String v)throws Exception{
        return expect(post(c,path(p,n)+":accept",actor,new Accept(v)),201).path("workItem");
    }
    private void complete(ConfigurableApplicationContext c,Registration reg,JsonNode work,String key)throws Exception{
        var prefix=WORKER_BASE+"/"+reg.registrationId()+"/leases";
        var r=expect(post(c,prefix+":acquire",WORKER,new Claim(key)),200);
        var lease=c.getBean(ObjectMapper.class).readValue(r.toString(),ManagedLease.class);
        assertThat(lease.lease().controlTaskId()).isEqualTo(work.path("controlTaskId").asText());
        assertThat(lease.lease().inputArtifactRef()).isEqualTo("artifact://project-"+work.path("deliverableDigest").asText()+"@v1");
        var completion=new InProcessToolRuntime().execute(lease);
        expect(post(c,prefix+"/"+lease.lease().attemptId()+"/events",WORKER,completion),200);
    }
    private JsonNode publish(ConfigurableApplicationContext c,String id,String node,String actor,JsonNode work)throws Exception{
        return expect(post(c,path(id,node)+":publish",actor,new Publish(work.path("deliverableDigest").asText())),200).path("project");
    }
    private JsonNode deliver(ConfigurableApplicationContext c,Registration r,String p,String n,String actor,String v)throws Exception{
        var w=accept(c,p,n,actor,v);complete(c,r,w,p+"-"+n);return publish(c,p,n,actor,w);
    }
    private void assertCounts(ConfigurableApplicationContext c,long expected){
        var db=c.getBean(JdbcTemplate.class);
        for(String table:List.of("cp_project_work_item","cp_task","cp_artifact","cp_runtime_event","cp_inbox"))
            assertThat(db.queryForObject("SELECT count(*) FROM "+table,Long.class)).as(table).isEqualTo(expected);
    }

    @Test @Timeout(60) void projectRoleGraphRevisesOnActualFailedCandidateAndClosesOnlyPassingLatestEvidenceAcrossRestart()throws Exception{
        try(var pg=EmbeddedPostgres.builder().setServerConfig("unix_socket_directories","").start()){
            String p,failedHash;
            try(var first=start(pg,true)){
                p=project(first,"registry-project");String projectPath=BASE+"/"+p;
                var initial=get(first,projectPath,MANAGER);
                assertThat(initial.path("assignments").size()).isEqualTo(5);
                assertThat(initial.path("workItems").size()).isEqualTo(4);
                assertThat(initial.path("revisions").get(0).path("plannerKind").asText()).isEqualTo("BOUNDED_GOAP");
                assertThat(initial.path("revisions").get(0).path("proposal").path("proposedSteps").size()).isEqualTo(4);
                assertThat(item(initial,"prd").path("state").asText()).isEqualTo("READY");
                assertThat(item(initial,"adr").path("state").asText()).isEqualTo("WAITING");
                assertThat(expect(post(first,BASE,MANAGER,new Create("registry-project",ProjectDeliveryService.GOAL)),200)
                    .path("project").path("projectId").asText()).isEqualTo(p);
                expect(call(first,"GET",projectPath,OTHER,null),404);
                expect(call(first,"GET",projectPath,null,null),401);
                expect(call(first,"GET",projectPath,WORKER,null),403);
                expect(post(first,BASE,PRODUCT,new Create("unauthorized",ProjectDeliveryService.GOAL)),403);
                expect(post(first,path(p,"prd")+":accept",MANAGER,new Accept("REQUIRE_DISABLE_GUARD")),403);
                expect(post(first,path(p,"prd")+":accept",QA,new Accept("REQUIRE_DISABLE_GUARD")),403);
                expect(post(first,path(p,"adr")+":accept",ARCH,new Accept("VERSIONED_RESOLUTION_GUARD")),409);
                expect(post(first,"/v1/tasks",PRODUCT,new CreateTask("cap.validate-artifact","1.0.0","artifact://fake@v1",
                    "internal:project:"+p+":prd")),400);
                Registration reg=register(first);
                // Two concurrent role accepts must create exactly one Control Task and draft.
                JsonNode prd;
                try(var pool=Executors.newFixedThreadPool(2)){
                    var gate=new CountDownLatch(1);
                    var a=pool.submit(()->{gate.await();return post(first,path(p,"prd")+":accept",PRODUCT,new Accept("REQUIRE_DISABLE_GUARD"));});
                    var b=pool.submit(()->{gate.await();return post(first,path(p,"prd")+":accept",PRODUCT,new Accept("REQUIRE_DISABLE_GUARD"));});
                    gate.countDown();var x=a.get(10,TimeUnit.SECONDS);var y=b.get(10,TimeUnit.SECONDS);
                    assertThat(Set.of(x.status(),y.status())).containsExactlyInAnyOrder(200,201);
                    prd=x.body().path("workItem");
                    assertThat(prd.path("controlTaskId").asText()).isEqualTo(y.body().path("workItem").path("controlTaskId").asText());
                }
                assertThat(first.getBean(JdbcTemplate.class).queryForObject("SELECT count(*) FROM cp_task",Long.class)).isEqualTo(1);
                assertThat(item(get(first,projectPath,MANAGER),"prd").path("deliverable").isNull()).isTrue();
                assertThat(item(get(first,projectPath,ARCH),"prd").path("deliverableDigest").isNull()).isTrue();
                String prdTask=prd.path("controlTaskId").asText();
                expect(call(first,"GET","/v1/tasks/"+prdTask+"/trace",MANAGER,null),404);
                expect(call(first,"GET","/v1/tasks/"+prdTask+"/trace",ARCH,null),404);
                expect(post(first,path(p,"prd")+":publish",PRODUCT,new Publish(prd.path("deliverableDigest").asText())),409);
                complete(first,reg,prd,"prd");
                expect(post(first,path(p,"adr")+":accept",ARCH,new Accept("VERSIONED_RESOLUTION_GUARD")),409);
                expect(post(first,path(p,"prd")+":publish",PRODUCT,new Publish("0".repeat(64))),409);
                var afterPrd=publish(first,p,"prd",PRODUCT,prd);
                assertThat(item(afterPrd,"adr").path("state").asText()).isEqualTo("READY");
                assertThat(item(get(first,projectPath,ARCH),"prd").path("deliverable").path("acceptanceCriteria").size()).isEqualTo(3);
                assertThat(get(first,"/v1/tasks/"+prdTask+"/trace",PRODUCT).path("sections").path("tasks").get(0).path("status").asText()).isEqualTo("COMPLETED");
                deliver(first,reg,p,"adr",ARCH,"VERSIONED_RESOLUTION_GUARD");
                var candidate=accept(first,p,"implement-r1",DEV,"IGNORE_DISABLED");
                expect(post(first,path(p,"implement-r1")+":accept",DEV,new Accept("ENFORCE_ENABLED")),409);
                complete(first,reg,candidate,"candidate-r1");publish(first,p,"implement-r1",DEV,candidate);
                expect(post(first,path(p,"test-r1")+":accept",DEV,new Accept("VERIFY_CANDIDATE")),403);
                expect(post(first,path(p,"test-r1")+":accept",QA,new Accept("PASS")),400);
                var test=accept(first,p,"test-r1",QA,"VERIFY_CANDIDATE");
                assertThat(test.path("deliverable").path("outcome").asText()).isEqualTo("FAIL");
                assertThat(test.path("deliverable").path("checks").path("DISABLED_BLOCKS_NEW_RESOLUTION").asBoolean()).isFalse();
                assertThat(test.path("deliverable").path("candidateDigest").asText()).isEqualTo(candidate.path("deliverableDigest").asText());
                failedHash=test.path("deliverableDigest").asText();
                complete(first,reg,test,"test-r1");var revised=publish(first,p,"test-r1",QA,test);
                assertThat(revised.path("graphRevision").asLong()).isEqualTo(2);
                assertThat(revised.path("workItems").size()).isEqualTo(6);
                assertThat(revised.path("revisions").get(1).path("sourceDigest").asText()).isEqualTo(failedHash);
                assertThat(revised.path("revisions").get(1).path("proposal").path("proposedSteps").size()).isEqualTo(2);
                assertThat(revised.path("revisions").get(1).path("proposal").path("snapshotId").asText()).contains(failedHash);
                assertThat(item(revised,"implement-r2").path("state").asText()).isEqualTo("READY");
                assertThat(item(revised,"test-r2").path("state").asText()).isEqualTo("WAITING");
                assertThat(expect(post(first,path(p,"test-r1")+":publish",QA,new Publish(failedHash)),200).path("replayed").asBoolean()).isTrue();
                expect(post(first,projectPath+":close",MANAGER,new Close("attempt-close",1,failedHash)),409);
                assertThat(first.getBean(JdbcTemplate.class).queryForObject("SELECT count(*) FROM cp_task",Long.class)).isEqualTo(4);
            }
            // Reopen the same persisted PostgreSQL project while old work, QA finding and graph revision remain.
            try(var second=start(pg,true)){
                String projectPath=BASE+"/"+p;Registration reg=register(second);
                var resumed=get(second,projectPath,MANAGER);
                assertThat(resumed.path("graphRevision").asLong()).isEqualTo(2);
                assertThat(item(resumed,"test-r1").path("deliverableDigest").asText()).isEqualTo(failedHash);
                expect(post(second,path(p,"test-r2")+":accept",QA,new Accept("VERIFY_CANDIDATE")),409);
                var corrected=deliver(second,reg,p,"implement-r2",DEV,"ENFORCE_ENABLED");
                assertThat(item(corrected,"implement-r2").path("deliverable").path("inputDigests").path("test-r1").asText()).isEqualTo(failedHash);
                var passing=deliver(second,reg,p,"test-r2",QA,"VERIFY_CANDIDATE");
                assertThat(passing.path("status").asText()).isEqualTo("READY_FOR_REVIEW");
                var qa=item(passing,"test-r2");String passed=qa.path("deliverableDigest").asText();
                assertThat(qa.path("deliverable").path("outcome").asText()).isEqualTo("PASS");
                assertThat(qa.path("deliverable").path("checks").path("DISABLED_BLOCKS_NEW_RESOLUTION").asBoolean()).isTrue();
                assertThat(item(passing,"test-r1").path("deliverable").path("outcome").asText()).isEqualTo("FAIL");
                expect(post(second,projectPath+":close",DEV,new Close("close",2,passed)),403);
                expect(post(second,projectPath+":close",MANAGER,new Close("close",2,failedHash)),409);
                expect(post(second,projectPath+":close",MANAGER,new Close("close",1,passed)),409);
                var closure=expect(post(second,projectPath+":close",MANAGER,new Close("close",2,passed)),200).path("project");
                assertThat(closure.path("status").asText()).isEqualTo("COMPLETED");
                assertThat(closure.path("closure").path("testDigest").asText()).isEqualTo(passed);
                assertThat(expect(post(second,projectPath+":close",MANAGER,new Close("close",2,passed)),200).path("replayed").asBoolean()).isTrue();
                expect(post(second,projectPath+":close",MANAGER,new Close("different",2,passed)),409);
                assertThat(get(second,projectPath,MANAGER).path("events").toString()).contains("GRAPH_REVISED","REVIEW_READY","PROJECT_CLOSED");
                assertCounts(second,6);
                assertThat(second.getBean(JdbcTemplate.class).queryForObject("SELECT count(*) FROM cp_project_closure",Long.class)).isEqualTo(1);
                expect(post(second,WORKER_BASE+"/"+reg.registrationId()+"/leases:acquire",WORKER,new Claim("no-extra")),204);
                System.out.println("M20 project: 5 assigned principals, 6 independently owned Control Tasks, graph r1->r2, actual FAIL->PASS, exact manager close, restart and idempotency.");
            }
        }
    }

    @Test @Timeout(45) void passingFirstCandidateDoesNotCreatePreplannedRemediation()throws Exception{
        try(var pg=EmbeddedPostgres.builder().setServerConfig("unix_socket_directories","").start();var c=start(pg,true)){
            String p=project(c,"first-pass");var r=register(c);
            deliver(c,r,p,"prd",PRODUCT,"REQUIRE_DISABLE_GUARD");deliver(c,r,p,"adr",ARCH,"VERSIONED_RESOLUTION_GUARD");
            deliver(c,r,p,"implement-r1",DEV,"ENFORCE_ENABLED");
            var pass=deliver(c,r,p,"test-r1",QA,"VERIFY_CANDIDATE");
            assertThat(pass.path("status").asText()).isEqualTo("READY_FOR_REVIEW");
            assertThat(pass.path("graphRevision").asLong()).isEqualTo(1);assertThat(pass.path("workItems").size()).isEqualTo(4);
            assertThat(pass.path("revisions").size()).isEqualTo(1);
            String hash=item(pass,"test-r1").path("deliverableDigest").asText();
            assertThat(expect(post(c,BASE+"/"+p+":close",MANAGER,new Close("close",1,hash)),200).path("project").path("status").asText()).isEqualTo("COMPLETED");
            assertCounts(c,4);
        }
    }

    @Test @Timeout(45) void repeatedFailuresReachBoundedBlockedStateWithoutFalseClosure()throws Exception{
        try(var pg=EmbeddedPostgres.builder().setServerConfig("unix_socket_directories","").start();var c=start(pg,true)){
            String p=project(c,"blocked");var r=register(c);
            deliver(c,r,p,"prd",PRODUCT,"REQUIRE_DISABLE_GUARD");deliver(c,r,p,"adr",ARCH,"VERSIONED_RESOLUTION_GUARD");
            JsonNode last=null;
            for(int i=1;i<=3;i++){
                deliver(c,r,p,"implement-r"+i,DEV,"IGNORE_DISABLED");
                last=deliver(c,r,p,"test-r"+i,QA,"VERIFY_CANDIDATE");
                assertThat(item(last,"test-r"+i).path("deliverable").path("outcome").asText()).isEqualTo("FAIL");
            }
            assertThat(last.path("graphRevision").asLong()).isEqualTo(3);assertThat(last.path("status").asText()).isEqualTo("BLOCKED");
            assertThat(last.path("workItems").size()).isEqualTo(8);assertThat(last.path("closure").isNull()).isTrue();
            expect(post(c,BASE+"/"+p+":close",MANAGER,new Close("bad-close",3,item(last,"test-r3").path("deliverableDigest").asText())),409);
            assertCounts(c,8);
        }
    }

    @Test void missingRoleConfigurationRejectsProjectRatherThanAssigningUnavailablePrincipals()throws Exception{
        try(var pg=EmbeddedPostgres.builder().setServerConfig("unix_socket_directories","").start();var c=start(pg,false)){
            assertThat(expect(post(c,BASE,MANAGER,new Create("no-roles",ProjectDeliveryService.GOAL)),422).path("code").asText())
                .isEqualTo("PROJECT_ROLES_NOT_CONFIGURED");
            assertThat(c.getBean(JdbcTemplate.class).queryForObject("SELECT count(*) FROM cp_project",Long.class)).isZero();
        }
    }
}
