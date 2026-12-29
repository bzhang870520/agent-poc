package io.agentpoc.project;

import io.agentpoc.domain.Contracts.*;
import io.agentpoc.domain.Failure;
import io.agentpoc.graph.GraphService;
import io.agentpoc.identity.FixtureIdentity;
import io.agentpoc.policy.FixturePolicy;
import io.agentpoc.registry.FixtureRegistry;
import io.agentpoc.task.TaskService;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.*;
import java.util.regex.Pattern;

/**
 * Domain-specific project delivery graph. Role principals accept their own assignments;
 * existing Control Tasks are execution authority. A project deliverable is not a Task receipt.
 * Fixed synthetic feature contracts, not a general organization directory or LLM project manager.
 */
@Service
public class ProjectDeliveryService {
    public static final String GOAL="REGISTRY_DISABLE_GUARD";
    private static final String MANAGER="PROJECT_MANAGER",PRODUCT="PRODUCT",ARCHITECT="ARCHITECT",DEVELOPER="DEVELOPER",QA="QA";
    private static final Map<String,String> ROLES=Map.of(MANAGER,"agent-01",PRODUCT,"agent-project-product",
        ARCHITECT,"agent-project-architect",DEVELOPER,"agent-project-developer",QA,"agent-project-qa");
    private static final String SYSTEM="system:project-coordinator";
    private static final Pattern KEY=Pattern.compile("[A-Za-z0-9._:-]{1,128}");
    private static final Pattern DIGEST=Pattern.compile("[0-9a-f]{64}");
    private static final int MAX_REVISION=3;
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final TaskService tasks;
    private final FixtureIdentity identity;
    private final FixturePolicy policy;
    private final ObjectMapper json;
    private final ProjectPlanner planner;
    public ProjectDeliveryService(JdbcTemplate db,TransactionTemplate tx,TaskService tasks,FixtureIdentity identity,FixturePolicy policy,ObjectMapper json,ProjectPlanner planner){
        this.db=db;this.tx=tx;this.tasks=tasks;this.identity=identity;this.policy=policy;this.json=json;this.planner=planner;
    }

    public record Create(String submissionKey,String goal){}
    public record Accept(String variant){}
    public record Publish(String deliverableDigest){}
    public record Close(String operationKey,long expectedGraphRevision,String testDigest){}
    public record Assignment(String assignmentId,String role,String principalId){}
    public record WorkView(String nodeId,String role,String principalId,String kind,long introducedRevision,
                           String state,String controlTaskId,String controlTaskStatus,String deliverableDigest,
                           JsonNode deliverable,String validationArtifactId,Instant publishedAt){}
    public record Edge(String sourceNodeId,String targetNodeId){}
    public record Revision(long graphRevision,String reason,String sourceNodeId,String sourceDigest,String plannerKind,JsonNode proposal,Instant recordedAt){}
    public record Event(long sequence,String actorId,String type,String nodeId,long graphRevision,Instant recordedAt){}
    public record Closure(String operationKey,long graphRevision,String testNodeId,String testDigest,String managerId,Instant recordedAt){}
    public record ProjectView(String projectId,String tenantId,String managerId,String goal,long graphRevision,String status,
                              List<Assignment> assignments,List<WorkView> workItems,List<Edge> edges,List<Revision> revisions,
                              List<Event> events,Closure closure){}
    public record ProjectResult(ProjectView project,boolean replayed){}
    public record Accepted(WorkView workItem,boolean replayed){}
    private record Project(String id,String tenant,String manager,String goal,long revision,String status){}
    private record Work(String node,String role,String principal,String kind,long revision,String task,String taskStatus,
                        String variant,String payload,String digest,String artifact,Instant publishedAt){}

    private static boolean key(String value){return value!=null&&KEY.matcher(value).matches()&&!value.startsWith("internal:");}
    private static boolean digest(String value){return value!=null&&DIGEST.matcher(value).matches();}
    private static Instant instant(java.sql.ResultSet r,String name)throws java.sql.SQLException{
        OffsetDateTime time=r.getObject(name,OffsetDateTime.class);return time==null?null:time.toInstant();
    }
    private static final RowMapper<Project> PROJECT=(r,n)->new Project(r.getString("project_id"),r.getString("tenant_id"),
        r.getString("manager_id"),r.getString("goal"),r.getLong("graph_revision"),r.getString("status"));
    private static final String WORK_SELECT="""
        SELECT w.*,a.principal_id,t.status AS task_status FROM cp_project_work_item w
        JOIN cp_project_assignment a ON a.project_id=w.project_id AND a.role=w.role
        LEFT JOIN cp_task t ON t.control_task_id=w.task_id
        """;
    private static final RowMapper<Work> WORK=(r,n)->new Work(r.getString("node_id"),r.getString("role"),r.getString("principal_id"),
        r.getString("kind"),r.getLong("introduced_revision"),r.getString("task_id"),r.getString("task_status"),
        r.getString("draft_variant"),r.getString("deliverable_json"),r.getString("deliverable_digest"),
        r.getString("published_artifact_id"),instant(r,"published_at"));
    private Project scoped(Principal actor,String id,boolean lock){
        policy.checkAdmission(actor);
        return db.query("""
            SELECT p.* FROM cp_project p JOIN cp_project_assignment a ON a.project_id=p.project_id
            WHERE p.project_id=? AND p.tenant_id=? AND a.principal_id=?
            """+(lock?" FOR UPDATE OF p":""),PROJECT,id,actor.tenantId(),actor.principalId()).stream().findFirst().orElseThrow(Failure::missing);
    }
    private Project current(String id){
        return db.query("SELECT * FROM cp_project WHERE project_id=?",PROJECT,id).stream().findFirst().orElseThrow(Failure::missing);
    }
    private Work work(String id,String node){
        return db.query(WORK_SELECT+" WHERE w.project_id=? AND w.node_id=?",WORK,id,node).stream().findFirst().orElseThrow(Failure::missing);
    }
    private List<Work> predecessors(String id,String node){
        return db.query(WORK_SELECT+"""
             JOIN cp_project_edge e ON e.project_id=w.project_id AND e.source_node_id=w.node_id
             WHERE w.project_id=? AND e.target_node_id=? ORDER BY w.node_id
             """,WORK,id,node);
    }
    private void owner(Principal actor,Work w){if(!actor.principalId().equals(w.principal()))throw Failure.forbidden();}
    private void manager(Principal actor,Project p){if(!actor.principalId().equals(p.manager()))throw Failure.forbidden();}
    private void item(String id,String node,String role,String kind,long rev){
        db.update("INSERT INTO cp_project_work_item(project_id,node_id,role,kind,introduced_revision) VALUES (?,?,?,?,?)",id,node,role,kind,rev);
    }
    private void edge(String id,String from,String to){
        db.update("INSERT INTO cp_project_edge(project_id,source_node_id,target_node_id) VALUES (?,?,?)",id,from,to);
    }
    private void applyPlan(String id,long rev,String reason,String source,String sourceDigest){
        var compiled=planner.plan(id,rev,source,sourceDigest);
        for(var n:compiled.nodes())item(id,n.id(),n.role(),n.kind(),rev);
        for(var e:compiled.edges())edge(id,e.source(),e.target());
        db.update("""
            INSERT INTO cp_project_revision(project_id,graph_revision,reason,source_node_id,source_digest,planner_kind,proposal_json)
            VALUES (?,?,?,?,?,?,?)
            """,id,rev,reason,source,sourceDigest,compiled.plannerKind(),json.writeValueAsString(compiled.proposal()));
    }
    private void event(String id,String actor,String type,String node,long rev){
        // Every mutation serializes on the project row (initial insert owns its row until commit).
        db.update("""
            INSERT INTO cp_project_event(project_id,event_seq,actor_id,event_type,node_id,graph_revision)
            SELECT ?,COALESCE(MAX(event_seq),0)+1,?,?,?,? FROM cp_project_event WHERE project_id=?
            """,id,actor,type,node,rev,id);
    }
    private Closure closure(String id){
        return db.query("SELECT * FROM cp_project_closure WHERE project_id=?",(r,n)->new Closure(r.getString("operation_key"),
            r.getLong("graph_revision"),r.getString("test_node_id"),r.getString("test_digest"),r.getString("manager_id"),instant(r,"recorded_at")),
            id).stream().findFirst().orElse(null);
    }

    public ProjectResult create(Principal actor,Create request){
        policy.checkAdmission(actor);
        if(!ROLES.get(MANAGER).equals(actor.principalId()))throw Failure.forbidden();
        if(request==null||!key(request.submissionKey())||!GOAL.equals(request.goal()))throw Failure.bad("Supported project goal and submission key required");
        if(ROLES.values().stream().anyMatch(p->!identity.configuredAgent(actor.tenantId(),p)))
            throw new Failure(422,"PROJECT_ROLES_NOT_CONFIGURED","All five distinct fixture role agents must be configured");
        return tx.execute(s->{
            String id=UUID.randomUUID().toString();
            int created=db.update("""
                INSERT INTO cp_project(project_id,tenant_id,manager_id,submission_key,goal,graph_revision,status)
                VALUES (?,?,?,?,?,1,'IN_PROGRESS') ON CONFLICT(tenant_id,manager_id,submission_key) DO NOTHING
                """,id,actor.tenantId(),actor.principalId(),request.submissionKey(),request.goal());
            if(created==0){
                String prior=db.queryForObject("SELECT project_id FROM cp_project WHERE tenant_id=? AND manager_id=? AND submission_key=?",
                    String.class,actor.tenantId(),actor.principalId(),request.submissionKey());
                return new ProjectResult(view(actor,scoped(actor,prior,true)),true);
            }
            for(String role:List.of(MANAGER,PRODUCT,ARCHITECT,DEVELOPER,QA))
                db.update("INSERT INTO cp_project_assignment(project_id,role,assignment_id,principal_id) VALUES (?,?,?,?)",
                    id,role,UUID.randomUUID().toString(),ROLES.get(role));
            applyPlan(id,1,"INITIAL_GOAL",null,null);
            event(id,actor.principalId(),"PROJECT_CREATED",null,1);
            return new ProjectResult(view(actor,current(id)),false);
        });
    }

    private String variant(Work w,Accept request){
        String v=request==null?null:request.variant();
        boolean valid=switch(w.kind()){
            case "REQUIREMENTS"->"REQUIRE_DISABLE_GUARD".equals(v);
            case "DESIGN"->"VERSIONED_RESOLUTION_GUARD".equals(v);
            case "IMPLEMENTATION"->Set.of("IGNORE_DISABLED","ENFORCE_ENABLED").contains(Objects.toString(v,""));
            case "TEST"->"VERIFY_CANDIDATE".equals(v);
            default->false;
        };
        if(!valid)throw Failure.bad("Deliverable variant not allowed for this assigned role");
        return v;
    }

    /** A tiny executable synthetic Registry candidate. The QA evidence is computed, not asserted by the developer or tester. */
    private static final class RegistryCandidate {
        private final boolean enforceEnabled;
        private boolean enabled=true;
        private final String historicalVersion="1.0.0";
        RegistryCandidate(String mode){enforceEnabled="ENFORCE_ENABLED".equals(mode);}
        Optional<String> resolve(){return enforceEnabled&&!enabled?Optional.empty():Optional.of(historicalVersion);}
        void disable(){enabled=false;}
        String historical(){return historicalVersion;}
    }
    private String draft(String id,Work w,String variant,List<Work> predecessors){
        var content=new LinkedHashMap<String,Object>();
        content.put("projectId",id);content.put("nodeId",w.node());content.put("kind",w.kind());
        content.put("variant",variant);content.put("introducedRevision",w.revision());
        var inputs=new LinkedHashMap<String,String>();for(Work p:predecessors)inputs.put(p.node(),p.digest());
        content.put("inputDigests",inputs);
        switch(w.kind()){
            case "REQUIREMENTS"->content.put("acceptanceCriteria",List.of("ENABLED_RESOLVES","DISABLED_BLOCKS_NEW_RESOLUTION","HISTORICAL_VERSION_READABLE"));
            case "DESIGN"->content.put("decision","Check enabled flag at resolution; retain existing version evidence");
            case "IMPLEMENTATION"->{
                // An intentionally bounded candidate fixture, not a source code generation or production Registry implementation.
                content.put("candidateMode",variant);content.put("candidateRevision",w.revision());
                content.put("requirementDigest",work(id,"prd").digest());content.put("architectureDigest",work(id,"adr").digest());
            }
            case "TEST"->{
                Work candidate=predecessors.stream().filter(p->"IMPLEMENTATION".equals(p.kind())).findFirst()
                    .orElseThrow(()->Failure.conflict("No published candidate to test"));
                String mode=json.readTree(candidate.payload()).path("candidateMode").asText("");
                if(!Set.of("IGNORE_DISABLED","ENFORCE_ENABLED").contains(mode))throw Failure.conflict("Unknown candidate mode");
                var registry=new RegistryCandidate(mode);
                boolean enabled=registry.resolve().filter("1.0.0"::equals).isPresent();
                registry.disable();
                boolean disabled=registry.resolve().isEmpty(),historical="1.0.0".equals(registry.historical());
                var checks=new LinkedHashMap<String,Boolean>();
                checks.put("ENABLED_RESOLVES",enabled);checks.put("DISABLED_BLOCKS_NEW_RESOLUTION",disabled);
                checks.put("HISTORICAL_VERSION_READABLE",historical);
                content.put("candidateNodeId",candidate.node());content.put("candidateDigest",candidate.digest());
                content.put("checks",checks);content.put("outcome",checks.values().stream().allMatch(Boolean::booleanValue)?"PASS":"FAIL");
            }
            default->throw Failure.bad("Unknown deliverable kind");
        }
        return json.writeValueAsString(content);
    }

    public Accepted accept(Principal actor,String id,String node,Accept request){
        return tx.execute(s->{
            Project p=scoped(actor,id,true);Work w=work(id,node);owner(actor,w);
            String v=variant(w,request);
            if(w.task()!=null){
                if(!v.equals(w.variant()))throw Failure.conflict("Assignment already accepted with a different immutable draft");
                return new Accepted(workView(actor,p,w),true);
            }
            if(!"IN_PROGRESS".equals(p.status()))throw Failure.conflict("Project is not admitting additional work");
            List<Work> predecessors=predecessors(id,node);
            if(predecessors.stream().anyMatch(x->x.publishedAt()==null))throw Failure.conflict("Required upstream evidence not published");
            String payload=draft(id,w,v,predecessors),hash=GraphService.hash(payload);
            // The validation Task uses the role's identity, and a reference bound to the exact immutable draft digest.
            // No impersonation; external /v1/tasks cannot reserve internal project submission keys.
            var admitted=tasks.admitFromProject(actor,new CreateTask(FixtureRegistry.CAPABILITY,FixtureRegistry.VERSION,
                "artifact://project-"+hash+"@v1","internal:project:"+id+":"+node));
            db.update("""
                UPDATE cp_project_work_item SET task_id=?,draft_variant=?,deliverable_json=?,deliverable_digest=?
                WHERE project_id=? AND node_id=?
                """,admitted.task().controlTaskId(),v,payload,hash,id,node);
            event(id,actor.principalId(),"ROLE_ACCEPTED",node,p.revision());
            return new Accepted(workView(actor,p,work(id,node)),false);
        });
    }

    public ProjectResult publish(Principal actor,String id,String node,Publish request){
        if(request==null||!digest(request.deliverableDigest()))throw Failure.bad("Exact draft digest required");
        return tx.execute(s->{
            Project p=scoped(actor,id,true);Work w=work(id,node);owner(actor,w);
            if(w.task()==null||!request.deliverableDigest().equals(w.digest()))throw Failure.conflict("Draft not accepted or digest mismatch");
            if(w.publishedAt()!=null)return new ProjectResult(view(actor,p),true);
            if(!"IN_PROGRESS".equals(p.status()))throw Failure.conflict("Project not accepting new evidence");
            var task=tasks.get(actor,w.task());
            if(task.status()!=TaskState.COMPLETED||task.artifactId()==null)throw Failure.conflict("Bound Control Task has not completed");
            String expected="artifact://project-"+w.digest()+"@v1";
            var receipt=tasks.artifact(actor,task.artifactId());
            if(!expected.equals(task.inputArtifactRef())||!FixtureRegistry.expectedResult(expected).equals(receipt.contents())||receipt.version()!=1
                ||!GraphService.hash(w.payload()).equals(w.digest()))throw Failure.conflict("Draft/Task validation receipt mismatch");
            db.update("""
                UPDATE cp_project_work_item SET published_artifact_id=?,published_at=clock_timestamp()
                WHERE project_id=? AND node_id=?
                """,receipt.artifactId(),id,node);
            event(id,actor.principalId(),"DELIVERABLE_PUBLISHED",node,p.revision());
            if("TEST".equals(w.kind()))advanceProject(p,w);
            return new ProjectResult(view(actor,current(id)),false);
        });
    }

    private void advanceProject(Project p,Work test){
        String outcome=json.readTree(test.payload()).path("outcome").asText("");
        if("PASS".equals(outcome)){
            db.update("UPDATE cp_project SET status='READY_FOR_REVIEW' WHERE project_id=?",p.id());
            event(p.id(),SYSTEM,"REVIEW_READY",test.node(),p.revision());return;
        }
        if(!"FAIL".equals(outcome))throw Failure.conflict("Unrecognized test evidence outcome");
        if(p.revision()>=MAX_REVISION){
            db.update("UPDATE cp_project SET status='BLOCKED' WHERE project_id=?",p.id());
            event(p.id(),SYSTEM,"BLOCKED",test.node(),p.revision());return;
        }
        long rev=p.revision()+1;
        // Plan and compile a corrective subgraph only on published FAILURE; preserve completed work.
        applyPlan(p.id(),rev,"QA_DEFECT",test.node(),test.digest());
        db.update("UPDATE cp_project SET graph_revision=? WHERE project_id=?",rev,p.id());
        event(p.id(),SYSTEM,"GRAPH_REVISED",test.node(),rev);
    }

    public ProjectResult close(Principal actor,String id,Close request){
        if(request==null||!key(request.operationKey())||request.expectedGraphRevision()<1||!digest(request.testDigest()))
            throw Failure.bad("Exact revision, test digest and operation key required");
        return tx.execute(s->{
            Project p=scoped(actor,id,true);manager(actor,p);
            Closure existing=closure(id);
            if(existing!=null){
                if(!existing.operationKey().equals(request.operationKey())||existing.graphRevision()!=request.expectedGraphRevision()||
                    !existing.testDigest().equals(request.testDigest()))throw Failure.conflict("Project already closed under different evidence");
                return new ProjectResult(view(actor,p),true);
            }
            if(!"READY_FOR_REVIEW".equals(p.status())||request.expectedGraphRevision()!=p.revision())
                throw Failure.conflict("Latest project graph is not ready for closure");
            Work latest=work(id,"test-r"+p.revision());
            if(latest.publishedAt()==null||!latest.digest().equals(request.testDigest())||
                !"PASS".equals(json.readTree(latest.payload()).path("outcome").asText()))
                throw Failure.conflict("Latest passing test evidence required");
            db.update("INSERT INTO cp_project_closure(project_id,operation_key,graph_revision,test_node_id,test_digest,manager_id) VALUES (?,?,?,?,?,?)",
                id,request.operationKey(),p.revision(),latest.node(),latest.digest(),actor.principalId());
            db.update("UPDATE cp_project SET status='COMPLETED' WHERE project_id=?",id);
            event(id,actor.principalId(),"PROJECT_CLOSED",latest.node(),p.revision());
            return new ProjectResult(view(actor,current(id)),false);
        });
    }

    @Transactional(readOnly=true,isolation=Isolation.REPEATABLE_READ)
    public ProjectView get(Principal actor,String id){return view(actor,scoped(actor,id,false));}

    private WorkView workView(Principal actor,Project p,Work w){
        String state=w.publishedAt()!=null?"PUBLISHED":w.task()!=null?"ACCEPTED":
            predecessors(p.id(),w.node()).stream().allMatch(x->x.publishedAt()!=null)?"READY":"WAITING";
        // Participants can read shared published deliverables. Accepted role drafts are private to the assigned agent.
        boolean visible=w.publishedAt()!=null||w.principal().equals(actor.principalId());
        return new WorkView(w.node(),w.role(),w.principal(),w.kind(),w.revision(),state,w.task(),w.taskStatus(),
            visible?w.digest():null,visible&&w.payload()!=null?json.readTree(w.payload()):null,w.artifact(),w.publishedAt());
    }
    private ProjectView view(Principal actor,Project p){
        var assignments=db.query("SELECT * FROM cp_project_assignment WHERE project_id=? ORDER BY role",
            (r,n)->new Assignment(r.getString("assignment_id"),r.getString("role"),r.getString("principal_id")),p.id());
        var items=db.query(WORK_SELECT+" WHERE w.project_id=? ORDER BY w.introduced_revision,w.node_id",WORK,p.id())
            .stream().map(w->workView(actor,p,w)).toList();
        var edges=db.query("SELECT * FROM cp_project_edge WHERE project_id=? ORDER BY source_node_id,target_node_id",
            (r,n)->new Edge(r.getString("source_node_id"),r.getString("target_node_id")),p.id());
        var revisions=db.query("SELECT * FROM cp_project_revision WHERE project_id=? ORDER BY graph_revision",
            (r,n)->new Revision(r.getLong("graph_revision"),r.getString("reason"),r.getString("source_node_id"),r.getString("source_digest"),r.getString("planner_kind"),json.readTree(r.getString("proposal_json")),instant(r,"recorded_at")),p.id());
        var events=db.query("SELECT * FROM cp_project_event WHERE project_id=? ORDER BY event_seq",
            (r,n)->new Event(r.getLong("event_seq"),r.getString("actor_id"),r.getString("event_type"),r.getString("node_id"),
                r.getLong("graph_revision"),instant(r,"recorded_at")),p.id());
        return new ProjectView(p.id(),p.tenant(),p.manager(),p.goal(),p.revision(),p.status(),assignments,items,edges,revisions,events,closure(p.id()));
    }
}
