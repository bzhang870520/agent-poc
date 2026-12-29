package io.agentpoc.demo;

import io.agentpoc.ControlPlaneApplication;
import io.agentpoc.project.ProjectDeliveryService.*;
import io.agentpoc.project.ProjectDeliveryService;
import io.agentpoc.worker.InProcessToolRuntime;
import io.agentpoc.worker.WorkerGateway;
import io.agentpoc.worker.WorkerGateway.*;
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ConfigurableApplicationContext;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.http.*;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;

/** Independent local project scenario; role clients are deterministic fixtures, not model-powered role agents. */
final class ProjectDemo {
    private static final String PROJECTS="/v1/projects",WORKERS="/v1/worker-gateway/registrations";
    private final ObjectMapper json;
    private final URI cp;
    private final HttpClient http=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).followRedirects(HttpClient.Redirect.NEVER).build();
    private final String manager,product,architect,dev,qa,worker,other;
    private final Map<String,JsonNode> roleTraces=new LinkedHashMap<>();
    private String projectId;
    private Registration registration;
    private ProjectDemo(ConfigurableApplicationContext ctx,String manager,String product,String architect,String dev,String qa,String worker,String other){
        json=ctx.getBean(ObjectMapper.class);cp=URI.create("http://127.0.0.1:"+ctx.getEnvironment().getRequiredProperty("local.server.port"));
        this.manager=manager;this.product=product;this.architect=architect;this.dev=dev;this.qa=qa;this.worker=worker;this.other=other;
    }
    private static String token(){return UUID.randomUUID().toString();}
    static void run()throws Exception{
        String manager=token(),product=token(),architect=token(),dev=token(),qa=token(),worker=token(),other=token();
        try(var pg=EmbeddedPostgres.builder().setServerConfig("unix_socket_directories","").start();
            var ctx=SpringApplication.run(ControlPlaneApplication.class,"--server.address=127.0.0.1","--server.port=0",
                "--spring.main.banner-mode=off","--spring.config.location=classpath:/application.properties",
                "--spring.datasource.url="+pg.getJdbcUrl("postgres","postgres"),"--spring.datasource.username=postgres","--spring.datasource.password=",
                "--poc.caller-token="+manager,"--poc.worker-token="+worker,"--poc.other-token="+other,"--poc.denied-token="+token(),
                "--poc.project-product-token="+product,"--poc.project-architect-token="+architect,"--poc.project-developer-token="+dev,
                "--poc.project-qa-token="+qa,"--poc.worker-gateway.required=true","--poc.openai.enabled=false","--poc.openai.api-key=",
                "--poc.lifecycle.sweep.enabled=false")){
            new ProjectDemo(ctx,manager,product,architect,dev,qa,worker,other).execute();
        }
    }
    private static void check(boolean ok,String msg){if(!ok)throw new IllegalStateException(msg);}
    private JsonNode request(String verb,String path,String token,Object value,int expected)throws Exception{
        var req=HttpRequest.newBuilder(URI.create(cp+path)).header("Authorization","Bearer "+token).header("Content-Type","application/json")
            .timeout(Duration.ofSeconds(20)).method(verb,value==null?HttpRequest.BodyPublishers.noBody():HttpRequest.BodyPublishers.ofString(json.writeValueAsString(value)));
        var r=http.send(req.build(),HttpResponse.BodyHandlers.ofString());
        check(r.statusCode()==expected,path+" HTTP "+r.statusCode()+" expected "+expected);
        return r.body().isBlank()?null:json.readTree(r.body());
    }
    private JsonNode post(String path,String token,Object value,int expected)throws Exception{return request("POST",path,token,value,expected);}
    private JsonNode get(String path,String token,int expected)throws Exception{return request("GET",path,token,null,expected);}
    private String root(){return PROJECTS+"/"+projectId;}
    private String itemPath(String node){return root()+"/work-items/"+node;}
    private static JsonNode item(JsonNode project,String node){for(JsonNode w:project.path("workItems"))if(node.equals(w.path("nodeId").asText()))return w;throw new IllegalStateException("Missing "+node);}
    private JsonNode roleWork(String node,String roleToken,String variant)throws Exception{
        var accepted=post(itemPath(node)+":accept",roleToken,new Accept(variant),201).path("workItem");
        String task=accepted.path("controlTaskId").asText(),hash=accepted.path("deliverableDigest").asText();
        check(!task.isBlank()&&!hash.isBlank(),"No admitted task");
        String leases=WORKERS+"/"+registration.registrationId()+"/leases";
        var l=json.readValue(post(leases+":acquire",worker,new Claim(node),200).toString(),ManagedLease.class);
        check(l.lease().controlTaskId().equals(task)&&l.lease().inputArtifactRef().equals("artifact://project-"+hash+"@v1"),"Worker bound wrong role draft");
        post(leases+"/"+l.lease().attemptId()+"/events",worker,new InProcessToolRuntime().execute(l),200);
        var published=post(itemPath(node)+":publish",roleToken,new Publish(hash),200).path("project");
        roleTraces.put(node,get("/v1/tasks/"+task+"/trace",roleToken,200));
        // Root project view is shared metadata/evidence, not access to a role's private Task.
        get("/v1/tasks/"+task+"/trace",manager,404);
        System.out.println("M20 "+node+" actor="+accepted.path("principalId").asText()+" task="+task+" projectRevision="+published.path("graphRevision").asText());
        return published;
    }
    private void execute()throws Exception{
        projectId=post(PROJECTS,manager,new Create("demo-project",ProjectDeliveryService.GOAL),201).path("project").path("projectId").asText();
        get(root(),other,404);
        post(itemPath("prd")+":accept",manager,new Accept("REQUIRE_DISABLE_GUARD"),403);
        post(itemPath("adr")+":accept",architect,new Accept("VERSIONED_RESOLUTION_GUARD"),409);
        registration=json.readValue(post(WORKERS,worker,new Register("m20-demo-worker",WorkerGateway.DIRECT,WorkerGateway.VERSION),200).toString(),Registration.class);
        roleWork("prd",product,"REQUIRE_DISABLE_GUARD");
        roleWork("adr",architect,"VERSIONED_RESOLUTION_GUARD");
        roleWork("implement-r1",dev,"IGNORE_DISABLED");
        var failed=roleWork("test-r1",qa,"VERIFY_CANDIDATE");
        String oldHash=item(failed,"test-r1").path("deliverableDigest").asText();
        check("FAIL".equals(item(failed,"test-r1").path("deliverable").path("outcome").asText())&&failed.path("graphRevision").asLong()==2,"Defect did not trigger graph revision");
        post(root()+":close",manager,new Close("premature",1,oldHash),409);
        roleWork("implement-r2",dev,"ENFORCE_ENABLED");
        var passed=roleWork("test-r2",qa,"VERIFY_CANDIDATE");
        var test=item(passed,"test-r2");String hash=test.path("deliverableDigest").asText();
        check("PASS".equals(test.path("deliverable").path("outcome").asText())&&"READY_FOR_REVIEW".equals(passed.path("status").asText()),"Passing evidence absent");
        post(root()+":close",manager,new Close("stale",2,oldHash),409);
        var completed=post(root()+":close",manager,new Close("complete",2,hash),200).path("project");
        check("COMPLETED".equals(completed.path("status").asText())&&completed.path("workItems").size()==6&&completed.path("assignments").size()==5,
            "Project did not close with six assigned Tasks");
        check(post(root()+":close",manager,new Close("complete",2,hash),200).path("replayed").asBoolean(),"Closure replay failed");
        post(WORKERS+"/"+registration.registrationId()+"/leases:acquire",worker,new Claim("empty"),204);
        Path parent=Path.of("target/m20-project-demo");Files.createDirectories(parent);
        Path output=Files.createTempDirectory(parent,"project-");
        Files.writeString(output.resolve("project.json"),json.writerWithDefaultPrettyPrinter().writeValueAsString(completed));
        Files.writeString(output.resolve("role-traces.json"),json.writerWithDefaultPrettyPrinter().writeValueAsString(roleTraces));
        Files.writeString(output.resolve("review.html"),render(completed));
        System.out.println("M20 PROJECT DEMO OK "+projectId+" roles=5 tasks=6 graph=1->2 QA=FAIL->PASS closure=COMPLETED");
        System.out.println("M20 OUTPUT "+output.toAbsolutePath());
    }
    private static String esc(String s){return s.replace("&","&amp;").replace("<","&lt;").replace(">","&gt;").replace("\"","&quot;");}
    private static String v(JsonNode n,String key){return esc(n.path(key).asText("—"));}
    private static String render(JsonNode p){
        var html=new StringBuilder("""
          <!doctype html><html lang="zh-CN"><meta charset="utf-8"><meta name="viewport" content="width=device-width, initial-scale=1">
          <meta http-equiv="Content-Security-Policy" content="default-src 'none'; style-src 'unsafe-inline'">
          <title>M20 企业 Agent 平台研发 · 协同交付</title><style>
          body{font:16px system-ui,sans-serif;background:#edf2f7;color:#14283e;max-width:980px;margin:22px auto;padding:15px}
          header,section{background:#fff;border:1px solid #d6e1ed;border-radius:14px;padding:20px;margin:12px 0}
          h1{margin:8px 0}h2{font-size:20px}.ok{color:#14763b}.fail{color:#b42318}.pill{background:#deefe5;color:#176341;padding:5px 11px;border-radius:20px;font-weight:bold}
          table{width:100%;border-collapse:collapse}th,td{text-align:left;padding:10px;border-bottom:1px solid #e5ebf0;vertical-align:top}
          .scroll{overflow-x:auto}code{font-size:12px;overflow-wrap:anywhere}small{color:#52657b}a{color:#175b98}
          .edges{display:flex;gap:8px;flex-wrap:wrap}.edge{padding:8px;background:#eff6ff;border-radius:8px}
          </style><body><header><span class="pill">项目已验收关闭</span><h1>M20 · Capability Registry 研发协同</h1>
          <p>合成数据；实际角色身份校验、GOAP 项目提案、独立 Control Task、实测 FAIL→PASS、经理精确关闭。角色客户端为确定性 fixture，非真实 LLM / 真实代码交付。</p>
          """);
        html.append("<p>Project ID <code>").append(v(p,"projectId")).append("</code> · Graph revision ").append(v(p,"graphRevision")).append("</p></header>");
        html.append("<section><h2>组织角色与 Assignment</h2><div class=\"scroll\"><table><tr><th>角色</th><th>Principal</th><th>Assignment ID</th></tr>");
        for(var a:p.path("assignments"))html.append("<tr><td>").append(v(a,"role")).append("</td><td>").append(v(a,"principalId")).append("</td><td><code>").append(v(a,"assignmentId")).append("</code></td></tr>");
        html.append("</table></div></section><section><h2>实际项目工作图</h2><div class=\"scroll\"><table><tr><th>交付项</th><th>角色</th><th>引入版本</th><th>Control Task</th><th>证据</th></tr>");
        for(var w:p.path("workItems")){
            var deliverable=w.path("deliverable");String outcome=deliverable.path("outcome").asText("");
            html.append("<tr><td><b>").append(v(w,"nodeId")).append("</b><br><small>").append(v(w,"kind")).append("</small></td><td>").append(v(w,"role"))
                .append("</td><td>").append(v(w,"introducedRevision")).append("</td><td><code>").append(v(w,"controlTaskId"))
                .append("</code><br>").append(v(w,"controlTaskStatus")).append("</td><td class=\"").append("FAIL".equals(outcome)?"fail":"ok")
                .append("\">").append(outcome.isBlank()?v(deliverable,"variant"):esc(outcome)).append("</td></tr>");
        }
        html.append("</table></div><p>实际依赖边</p><div class=\"edges\">");
        for(var e:p.path("edges"))html.append("<div class=\"edge\">").append(v(e,"sourceNodeId")).append(" → ").append(v(e,"targetNodeId")).append("</div>");
        html.append("</div></section><section><h2>GOAP 图修订与独立 QA</h2>");
        for(var revision:p.path("revisions"))html.append("<p>r").append(v(revision,"graphRevision")).append(" · ").append(v(revision,"plannerKind")).append(" · ").append(v(revision,"reason")).append("；提案节点 ").append(revision.path("proposal").path("proposedSteps").size()).append("</p>");
        for(var w:p.path("workItems"))if("TEST".equals(w.path("kind").asText())){
            var d=w.path("deliverable");html.append("<p><b>").append(v(w,"nodeId")).append("</b>：").append(v(d,"outcome")).append(" · ").append(esc(d.path("checks").toString())).append("</p>");
        }
        html.append("</section><section><h2>项目关闭凭证</h2><p>经理 ").append(v(p.path("closure"),"managerId")).append(" · QA evidence <code>")
            .append(v(p.path("closure"),"testDigest")).append("</code></p><p><a href=\"project.json\">Project graph 与事件 JSON</a> · <a href=\"role-traces.json\">六个角色任务的独立 Trace JSON</a></p></section></body></html>");
        return html.toString();
    }
}
