package io.agentpoc.demo;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.agentpoc.ControlPlaneApplication;
import io.agentpoc.a2a.A2AWorkerClient;
import io.agentpoc.a2a.A2AWorkerClient.RegisteredPeer;
import io.agentpoc.domain.Contracts.Completion;
import io.agentpoc.graph.GraphService;
import io.agentpoc.worker.AgentScopeHarnessRuntime;
import io.agentpoc.worker.DshHarnessRuntime;
import io.agentpoc.worker.WorkerGateway;
import io.agentpoc.worker.WorkerGateway.*;
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ConfigurableApplicationContext;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.*;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Standalone black-box synthetic demonstration, not a JUnit test or production server.
 * The only direct DB use is starting and closing an isolated embedded database.
 * All logical Task, Worker, Planner, A2A and delivery operations use HTTP.
 */
public final class DemoMain {
    private static final String BASE="/v1/worker-gateway/registrations";
    private static final String SEED="artifact://sample@v1";
    private final ObjectMapper json;
    private final URI cp;
    private final Path node;
    private final String caller,other,asToken,dshToken,remoteToken;
    private final HttpClient http=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3))
        .followRedirects(HttpClient.Redirect.NEVER).build();

    private DemoMain(ConfigurableApplicationContext ctx,Path node,String caller,String other,String asToken,String dshToken,String remoteToken){
        this.json=ctx.getBean(ObjectMapper.class);
        this.cp=URI.create("http://127.0.0.1:"+ctx.getEnvironment().getRequiredProperty("local.server.port"));
        this.node=node;this.caller=caller;this.other=other;this.asToken=asToken;this.dshToken=dshToken;this.remoteToken=remoteToken;
    }
    private static void check(boolean ok,String message){if(!ok)throw new IllegalStateException(message);}
    private static String token(){return UUID.randomUUID().toString();}
    public static void main(String[] args)throws Exception{
        if(args.length!=2||!Set.of("both","a2a","plan","project").contains(args[0]))
            throw new IllegalArgumentException("Usage through scripts/run-demo.sh [both|a2a|plan|project]");
        if("project".equals(args[0])){ProjectDemo.run();return;}
        Path node=Path.of(args[1]).toAbsolutePath();
        check(Files.isExecutable(node),"Verified Node executable required");
        check(Files.isRegularFile(Path.of("dsh-worker/run.mjs")),"Run from repository root");
        // Separate DB and identities for each entry mode and every invocation, never an ambient DB.
        for(String mode:args[0].equals("both")?List.of("a2a","plan"):List.of(args[0])){
            String caller=token(),other=token(),as=token(),dsh=token(),remote=token();
            try(var pg=EmbeddedPostgres.builder().setServerConfig("unix_socket_directories","").start();
                var context=SpringApplication.run(ControlPlaneApplication.class,
                    "--server.address=127.0.0.1","--server.port=0","--spring.main.banner-mode=off",
                    "--spring.config.location=classpath:/application.properties",
                    "--spring.datasource.url="+pg.getJdbcUrl("postgres","postgres"),
                    "--spring.datasource.username=postgres","--spring.datasource.password=",
                    "--spring.sql.init.mode=always","--poc.caller-token="+caller,"--poc.other-token="+other,
                    "--poc.denied-token="+token(),"--poc.worker-token="+token(),
                    "--poc.worker-harness-token="+as,"--poc.worker-dsh-token="+dsh,
                    "--poc.worker-remote-token="+remote,"--poc.worker-gateway.required=true",
                    "--poc.employee-token=","--poc.approver-token=","--poc.worker-b-token=",
                    "--poc.openai.enabled=false","--poc.openai.api-key=","--poc.openai.model=",
                    "--poc.lifecycle.sweep.enabled=false")){
                new DemoMain(context,node,caller,other,as,dsh,remote).run(mode);
            }
        }
    }
    private record Response(int status,JsonNode body){}
    private Response call(String verb,String path,String auth,Object body)throws Exception{
        var request=HttpRequest.newBuilder(URI.create(cp+path)).timeout(Duration.ofSeconds(20))
            .header("Authorization","Bearer "+auth).header("Accept","application/json").header("A2A-Version","1.0");
        String value=body==null?null:json.writeValueAsString(body);
        if(value!=null)request.header("Content-Type","application/json");
        var result=http.send(request.method(verb,value==null?HttpRequest.BodyPublishers.noBody():HttpRequest.BodyPublishers.ofString(value)).build(),
            HttpResponse.BodyHandlers.ofString());
        check(result.body().length()<=2_000_000,"Unexpectedly large demo response");
        return new Response(result.statusCode(),result.body().isBlank()?null:json.readTree(result.body()));
    }
    private JsonNode expect(Response r,int status,String operation){
        check(r.status()==status,operation+" HTTP "+r.status()+" (expected "+status+")");return r.body();
    }
    private JsonNode get(String path,String auth)throws Exception{return expect(call("GET",path,auth,null),200,path);}
    private JsonNode post(String path,String auth,Object body,int code)throws Exception{return expect(call("POST",path,auth,body),code,path);}
    private <T>T decode(JsonNode value,Class<T> type)throws IOException{return json.readValue(value.toString(),type);}
    private String id(JsonNode row,String key){
        String value=row.path(key).asText("");
        check(!value.isBlank()&&value.matches("[A-Za-z0-9._:-]{1,128}"),"Missing or malformed "+key);return value;
    }
    private String path(Registration r){return BASE+"/"+r.registrationId();}
    private Registration register(String auth,String key,String kind)throws Exception{
        return decode(post(BASE,auth,new Register(key,kind,WorkerGateway.runtimeVersion(kind)),200),Registration.class);
    }
    private ManagedLease claim(Registration r,String auth,String key,String profile)throws Exception{
        return decode(post(path(r)+"/leases:acquire",auth,new Claim(key,profile),200),ManagedLease.class);
    }
    private String attemptPath(Registration r,ManagedLease lease){return path(r)+"/leases/"+lease.lease().attemptId();}
    private JsonNode finish(Registration r,String auth,ManagedLease lease,Completion completed)throws Exception{
        return post(attemptPath(r,lease)+"/events",auth,completed,200);
    }
    private Completion localResult(ManagedLease lease,String result){
        return new Completion("demo-"+lease.lease().attemptId(),lease.lease().leaseEpoch(),1,result,null);
    }
    private A2AWorkerClient remote(Registration r){return new A2AWorkerClient(json,cp,remoteToken,r.registrationId());}
    private JsonNode unique(JsonNode array,String field,String value){
        check(array.isArray(),"Expected array");JsonNode found=null;
        for(JsonNode row:array)if(row.path(field).asText("").equals(value)){
            check(found==null,"Duplicate correlation on "+field);found=row;
        }
        check(found!=null,"Missing correlation on "+field);return found;
    }

    private void run(String mode)throws Exception{
        boolean inbound="a2a".equals(mode);
        String protocol=null,contextId=null,root=null,planId=null;
        JsonNode admission;
        String key="demo-"+UUID.randomUUID();
        var message=Map.of("message",Map.of("messageId",key,"role","ROLE_USER",
            "parts",List.of(Map.of("text","graph "+SEED))),"configuration",Map.of("returnImmediately",true));
        Map<String,String> admitPlan=null;
        var planner=new LinkedHashMap<String,Object>();
        if(inbound){
            admission=post("/message:send",caller,message,200);
            protocol=id(admission.path("task"),"id");contextId=id(admission.path("task"),"contextId");
            check(post("/message:send",caller,message,200).path("task").path("id").asText().equals(protocol),"Inbound replay created another task");
            planner.put("executed",false);planner.put("reason","A2A fixture selects the fixed registered diamond; no implicit planner call");
        }else{
            var proposed=post("/v1/plans:propose",caller,Map.of("goalId","goal.combined",
                "inputArtifactRef",SEED,"plannerKind","EMBABEL_GOAP"),201);
            planId=id(proposed,"planId");
            check("EMBABEL_GOAP".equals(proposed.path("plannerKind").asText())&&
                "FOUND".equals(proposed.path("proposal").path("outcome").asText()),"Embabel did not propose a valid candidate");
            admitPlan=Map.of("planId",planId,"submissionKey",key);
            admission=post("/v1/task-graphs:admit-plan",caller,admitPlan,201);
            root=id(admission.path("graph"),"rootTaskId");
            check(post("/v1/task-graphs:admit-plan",caller,admitPlan,200).path("graph").path("rootTaskId").asText().equals(root),
                "Plan replay created another root");
            planner.put("executed",true);planner.put("kind","EMBABEL_GOAP");planner.put("planId",planId);
            planner.put("proposedSteps",proposed.path("proposal").path("proposedSteps"));
            planner.put("totalCost",proposed.path("proposal").path("totalCost"));
        }
        var as=register(asToken,"demo-agentscope",WorkerGateway.HARNESS);
        var dsh=register(dshToken,"demo-dsh",WorkerGateway.DSH);
        var remote=register(remoteToken,"demo-outbound-a2a",WorkerGateway.REMOTE);
        List<Map<String,Object>> harnesses=new ArrayList<>();
        var prep=claim(as,asToken,"prepare",WorkerGateway.LOCAL_GRAPH);
        check(GraphService.PREPARE.equals(prep.lease().capabilityId()),"Prepare capability missing");
        var asEvidence=new AgentScopeHarnessRuntime().runWithEvidence(prep);
        check(asEvidence.modelCalls()==2&&asEvidence.toolCalls()==1,"AgentScope loop evidence missing");
        var prepResult=localResult(prep,asEvidence.result());
        finish(as,asToken,prep,prepResult);
        harnesses.add(Map.of("runtime",WorkerGateway.HARNESS,"version",WorkerGateway.HARNESS_VERSION,
            "capability",prep.lease().capabilityId(),"attemptId",prep.lease().attemptId(),
            "sessionId",asEvidence.sessionId(),"scriptedModelCalls",asEvidence.modelCalls(),"toolCalls",asEvidence.toolCalls()));

        Map<String,Object> recovery=new LinkedHashMap<>();
        recovery.put("injected",inbound);
        List<Map<String,Object>> peers=new ArrayList<>();
        try(var analysis=new Peer(json,GraphService.ANALYZE);var validation=new Peer(json,GraphService.VALIDATE)){
            for(int index=0;index<2;index++){
                var lease=claim(remote,remoteToken,"remote-"+index,WorkerGateway.REMOTE_GRAPH);
                var peer=GraphService.ANALYZE.equals(lease.lease().capabilityId())?analysis:validation;
                check(peer.registration.capabilityId().equals(lease.lease().capabilityId()),"Unexpected remote capability");
                if(inbound&&index==0){
                    // Real HTTP 503 after known remote task ID, then explicit release through Worker Gateway.
                    // No SQL, artificial database timestamps, or claim of physical machine failure.
                    peer.failNextGet=true;
                    boolean saw503=false;
                    try{remote(remote).advance(lease.lease(),peer.registration);}catch(IOException ex){
                        if(!ex.getMessage().contains("503"))throw ex;saw503=true;
                    }
                    check(saw503&&peer.sends.get()==1&&peer.gets.get()==1,"Expected first GET failure after exactly one send");
                    var dead=lease;
                    var release=post(attemptPath(remote,dead)+":release",remoteToken,new Release(dead.lease().leaseEpoch()),200);
                    check("EXPIRED".equals(release.path("state").asText()),"Release did not fence attempt");
                    lease=decode(post(path(remote)+"/leases:reclaim",remoteToken,
                        new Reclaim("recover",dead.lease().attemptId(),dead.lease().leaseEpoch()),200),ManagedLease.class);
                    check(lease.lease().leaseEpoch()==dead.lease().leaseEpoch()+1&&"REMOTE_OBSERVE_ONLY".equals(lease.binding().recoveryMode()),
                        "Known remote operation did not rebind observation-only");
                    check(lease.lease().controlTaskId().equals(dead.lease().controlTaskId())&&
                        lease.binding().sessionId().equals(dead.binding().sessionId())&&lease.binding().workspaceId().equals(dead.binding().workspaceId()),
                        "Recovery changed logical identities");
                    boolean rejected=false;
                    try{remote(remote).advance(dead.lease(),peer.registration);}catch(IOException ex){
                        if(!ex.getMessage().contains("409"))throw ex;rejected=true;
                    }
                    check(rejected,"Old lease still permitted");
                    recovery.put("reason","HTTP_503_THEN_EXPLICIT_RELEASE");recovery.put("mode",lease.binding().recoveryMode());
                    recovery.put("previousAttemptId",dead.lease().attemptId());recovery.put("attemptId",lease.lease().attemptId());
                    recovery.put("oldLeaseEpoch",dead.lease().leaseEpoch());recovery.put("newLeaseEpoch",lease.lease().leaseEpoch());
                }
                Completion completed=remote(remote).execute(lease.lease(),peer.registration);
                check(completed.a2aReceipt().messageId().equals(peer.message.get()),"Remote receipt message mismatch");
                finish(remote,remoteToken,lease,completed);
                peers.add(Map.of("capability",lease.lease().capabilityId(),"remoteTaskId",completed.a2aReceipt().remoteTaskId(),
                    "messageId",peer.message.get(),"sends",peer.sends.get(),"gets",peer.gets.get()));
            }
            check(analysis.sends.get()==1&&validation.sends.get()==1,"Duplicate remote send");
            check(analysis.gets.get()+validation.gets.get()==(inbound?3:2),"Unexpected remote GET count");
            check(get("/v1/inbox",caller).isEmpty(),"Root delivery emitted before Join");
        }

        var join=claim(dsh,dshToken,"join",WorkerGateway.LOCAL_GRAPH);
        check(GraphService.COMBINE.equals(join.lease().capabilityId()),"Join capability missing");
        check(join.binding().workspaceId().equals(prep.binding().workspaceId())&&!join.binding().sessionId().equals(prep.binding().sessionId()),
            "Shared workspace or independent sessions lost");
        var dshEvidence=new DshHarnessRuntime(json,node,Path.of("dsh-worker")).runWithEvidence(join);
        var joinResult=localResult(join,dshEvidence.result());
        finish(dsh,dshToken,join,joinResult);
        check(finish(dsh,dshToken,join,joinResult).path("replayed").asBoolean(),"Completion replay was not idempotent");
        harnesses.add(Map.of("runtime",WorkerGateway.DSH,"version",dshEvidence.runtimeVersion(),
            "capability",join.lease().capabilityId(),"attemptId",join.lease().attemptId(),
            "sessionId",dshEvidence.sessionId(),"scriptedModelCalls",dshEvidence.modelCalls(),"toolCalls",dshEvidence.toolCalls(),
            "sessionEventCount",dshEvidence.sessionEventCount()));

        String delivery;
        var controlInbox=get("/v1/inbox",caller);
        check(controlInbox.isArray()&&controlInbox.size()==1,"Expected exactly one logical root delivery");
        if(inbound){
            var task=get("/tasks/"+protocol,caller);
            check("TASK_STATE_COMPLETED".equals(task.path("status").path("state").asText()),"A2A task not completed");
            check(task.path("artifacts").path(0).path("parts").path(0).path("text").asText().equals(dshEvidence.result()),"A2A result differs from actual Join");
            var a2aInbox=get("/v1/agent-messages/inbox",caller);
            check(a2aInbox.size()==1,"Expected one A2A delivery");
            var a2aDelivery=unique(a2aInbox,"a2aTaskId",protocol);
            delivery=id(a2aDelivery,"deliveryId");
            root=id(unique(controlInbox,"deliveryId",delivery),"controlTaskId"); // exact owner-specific ID bridge
            check(!root.equals(protocol),"Protocol/control IDs were conflated");
            var replay=post("/message:send",caller,message,200);
            check(protocol.equals(replay.path("task").path("id").asText())&&contextId.equals(replay.path("task").path("contextId").asText()),"Replay changed protocol identity");
            check(get("/v1/agent-messages/inbox",caller).size()==1,"Replay duplicated inbound delivery");
        }else{
            delivery=id(unique(controlInbox,"controlTaskId",root),"deliveryId");
            check(get("/v1/agent-messages/inbox",caller).isEmpty(),"Plan route must not invent inbound A2A mapping");
            check(post("/v1/task-graphs:admit-plan",caller,admitPlan,200).path("graph").path("rootTaskId").asText().equals(root),"Plan replay changed root");
        }
        var initialDelivery=unique(controlInbox,"deliveryId",delivery);
        check(!initialDelivery.path("acknowledged").asBoolean(),"Delivery implicitly acknowledged");
        String artifact=id(initialDelivery,"artifactId");
        check(get("/v1/artifacts/"+artifact,caller).path("contents").asText().equals(dshEvidence.result()),"Root artifact differs from actual Join");
        String tracePath="/v1/tasks/"+root+"/trace";
        expect(call("GET",tracePath,other,null),404,"Other agent trace");
        var trace=get(tracePath,caller);
        check("GRAPH_ROOT".equals(trace.path("scope").asText())&&trace.path("graphNodes").size()==4,"Missing root graph");
        var sections=trace.path("sections");
        check(sections.path("tasks").size()==5&&sections.path("attempts").size()==(inbound?5:4)&&
            sections.path("sessions").size()==4&&sections.path("remoteInteractions").size()==2&&
            sections.path("inboxDeliveries").size()==1,"Trace facts do not match execution");
        for(JsonNode task:sections.path("tasks"))check("COMPLETED".equals(task.path("status").asText()),"Unclosed graph task");
        Set<String> variants=new HashSet<>(),workspaces=new HashSet<>();
        for(JsonNode row:sections.path("workerBindings"))variants.add(row.path("runtime_kind").asText());
        for(JsonNode row:sections.path("sessions"))workspaces.add(row.path("workspace_id").asText());
        check(variants.equals(Set.of(WorkerGateway.HARNESS,WorkerGateway.DSH,WorkerGateway.REMOTE))&&workspaces.size()==1,
            "Runtime/workspace lineage mismatch");
        if(inbound)check(sections.path("agentMessages").size()==1&&trace.path("graphRevisions").isEmpty(),
            "Fixed graph trace mislabeled as planner-built");
        else check(sections.path("agentMessages").isEmpty()&&trace.path("graphRevisions").size()==1&&
            "EMBABEL_GOAP".equals(trace.path("graphRevisions").path(0).path("planner_kind").asText())&&
            Objects.equals(planId,trace.path("graphRevisions").path(0).path("plan_id").asText()),"Plan lineage missing");

        String ackPath=(inbound?"/v1/agent-messages/inbox/":"/v1/inbox/")+delivery+":ack";
        check(post(ackPath,caller,null,200).path("acknowledged").asBoolean(),"Explicit ACK failed");
        check(post(ackPath,caller,null,200).path("acknowledged").asBoolean(),"ACK replay failed");
        if(inbound)check(get("/v1/agent-messages/inbox",caller).isEmpty(),"Acknowledged delivery still pending");
        var finalTrace=get(tracePath,caller);
        check(unique(finalTrace.path("sections").path("inboxDeliveries"),"delivery_id",delivery).path("acknowledged").asBoolean(),"Trace ACK not visible");
        check(get("/v1/inbox",caller).size()==1,"Replay created a second root delivery");
        expect(call("POST",path(as)+"/leases:acquire",asToken,new Claim("no-more-local",WorkerGateway.LOCAL_GRAPH)),204,"No further local dispatch");
        expect(call("POST",path(remote)+"/leases:acquire",remoteToken,new Claim("no-more-remote",WorkerGateway.REMOTE_GRAPH)),204,"No further remote dispatch");

        var receipt=new LinkedHashMap<String,Object>();
        receipt.put("scenario",mode);receipt.put("synthetic",true);receipt.put("providerCalls",0);
        receipt.put("planner",planner);receipt.put("a2aTaskId",protocol);receipt.put("a2aContextId",contextId);receipt.put("controlTaskId",root);
        receipt.put("result",dshEvidence.result());receipt.put("deliveryId",delivery);receipt.put("acknowledged",true);
        receipt.put("harnesses",harnesses);receipt.put("remotePeers",peers);receipt.put("recovery",recovery);
        receipt.put("tasks",5);receipt.put("attempts",sections.path("attempts").size());receipt.put("sessions",4);receipt.put("workspaces",1);
        receipt.put("traceIsolationVerified",true);receipt.put("remainingDispatches",0);
        Path parent=Path.of("target/m19-demo");Files.createDirectories(parent);
        Path output=Files.createTempDirectory(parent,mode+"-");
        Files.writeString(output.resolve("trace.json"),json.writerWithDefaultPrettyPrinter().writeValueAsString(finalTrace));
        Files.writeString(output.resolve("receipt.json"),json.writerWithDefaultPrettyPrinter().writeValueAsString(receipt));
        Files.writeString(output.resolve("review.html"),DemoReport.render(json.readTree(json.writeValueAsString(receipt)),finalTrace));
        System.out.println("M19 DEMO OK "+mode+" root="+root+" delivery="+delivery+" ACK=true; actual AgentScope + DSH + 2 A2A peers");
        System.out.println("M19 OUTPUT "+output.toAbsolutePath());
    }

    /** A loopback peer exercising real HTTP+JSON; deterministic fixture result from the received prepared artifact. */
    private static final class Peer implements AutoCloseable{
        private final HttpServer server;
        private final RegisteredPeer registration;
        final AtomicInteger sends=new AtomicInteger(),gets=new AtomicInteger();
        final AtomicReference<String> message=new AtomicReference<>(),result=new AtomicReference<>();
        final String remoteTask=UUID.randomUUID().toString(),context=UUID.randomUUID().toString();
        volatile boolean failNextGet;
        Peer(ObjectMapper json,String capability)throws IOException{
            server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
            String endpoint="http://127.0.0.1:"+server.getAddress().getPort();
            registration=new RegisteredPeer(GraphService.peer(capability),URI.create(endpoint),capability,
                "1.0.0",GraphService.skill(capability),"1.0.0");
            server.createContext("/.well-known/agent-card.json",x->respond(x,json,200,Map.of("version","1.0.0",
                "supportedInterfaces",List.of(Map.of("url",endpoint,"protocolBinding","HTTP+JSON","protocolVersion","1.0")),
                "skills",List.of(Map.of("id",registration.skillId(),"inputModes",List.of("text/plain"),"outputModes",List.of("text/plain"))))));
            server.createContext("/message:send",x->{
                byte[] raw=x.getRequestBody().readNBytes(16385);
                if(!"POST".equals(x.getRequestMethod())||raw.length>16384||sends.incrementAndGet()!=1){
                    respond(x,json,409,Map.of("error","unexpected send"));return;
                }
                var input=json.readTree(raw).path("message");
                String id=input.path("messageId").asText(""),prepared=input.path("parts").path(0).path("text").asText("");
                if(id.isBlank()||!"ROLE_USER".equals(input.path("role").asText())||!prepared.equals("prepared:"+SEED)){
                    respond(x,json,400,Map.of("error","unexpected input"));return;
                }
                message.set(id);result.set((GraphService.ANALYZE.equals(capability)?"analyzed:":"checked:")+prepared);
                respond(x,json,200,Map.of("task",Map.of("id",remoteTask,"contextId",context,"status",Map.of("state","TASK_STATE_WORKING"))));
            });
            server.createContext("/tasks/"+remoteTask,x->{
                gets.incrementAndGet();
                if(failNextGet){failNextGet=false;respond(x,json,503,Map.of("error","injected read failure"));return;}
                if(result.get()==null){respond(x,json,404,Map.of("error","unknown task"));return;}
                respond(x,json,200,Map.of("id",remoteTask,"contextId",context,"status",Map.of("state","TASK_STATE_COMPLETED"),
                    "artifacts",List.of(Map.of("artifactId","fixture-result","parts",List.of(Map.of("text",result.get()))))));
            });
            server.start();
        }
        private static void respond(HttpExchange x,ObjectMapper json,int code,Object body)throws IOException{
            byte[] bytes=json.writeValueAsBytes(body);x.getResponseHeaders().set("Content-Type","application/json");
            x.sendResponseHeaders(code,bytes.length);try(var out=x.getResponseBody()){out.write(bytes);}
        }
        @Override public void close(){server.stop(0);}
    }
}
