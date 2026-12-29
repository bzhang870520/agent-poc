package io.agentpoc.graph;

import io.agentpoc.domain.Contracts.*;
import io.agentpoc.domain.Failure;
import io.agentpoc.policy.FixturePolicy;
import io.agentpoc.registry.FixtureRegistry;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.dao.DataAccessException;
import java.sql.SQLException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import java.util.regex.Pattern;

/** M2 template runner: Root and every scheduled node use the M1 Control Task state machine.
 * Root row is the serialization point for releasing dependent nodes. No LLM or remote calls in DB transactions.
 */
@Service
public class GraphService {
    public static final String BINDING = "graph-worker@1";
    public static final String ROOT = "cap.fixture-graph";
    public static final String PREPARE = "cap.prepare";
    public static final String ANALYZE = "cap.analyze";
    public static final String ANALYZE_LOCAL = "cap.analyze-local";
    public static final String VALIDATE = "cap.validate";
    public static final String COMBINE = "cap.combine";
    private static final String VERSION = FixtureRegistry.VERSION;
    private static final Pattern KEY=Pattern.compile("[A-Za-z0-9._:-]{1,128}");
    private static final Pattern INPUT=Pattern.compile("artifact://[A-Za-z0-9_-]{1,80}@v[1-9][0-9]{0,8}");
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final FixturePolicy policy;
    public GraphService(JdbcTemplate db,TransactionTemplate tx,FixturePolicy policy){
        this.db=db;this.tx=tx;this.policy=policy;
    }
    public record CreateGraph(String submissionKey,String inputArtifactRef) {}
    public record Node(String nodeId,String capabilityId,String controlTaskId,String status,String artifactId,
                       String actionId,String actionVersion,Long catalogRevision,String blockedReason,long introducedRevision,Long retiredRevision) {}
    public record Edge(String sourceNodeId,String targetNodeId,String inputName) {}
    public record GraphView(String graphId,String rootTaskId,long graphRevision,String status,List<Node> nodes,List<Edge> edges,
                            String planId,String terminalNodeId,List<Node> retiredNodes,List<RevisionView> history) {}
    public record GraphAdmission(GraphView graph,boolean replayed) {}
    public record RevisionView(long graphRevision,String planId,String terminalNodeId,Long priorRevision,String patchKey){}
    public record CompletedEvidence(String artifactId,int version){}
    public record ReplanBasis(String graphId,String rootTaskId,long graphRevision,String planId,String inputArtifactRef,List<CompletedEvidence> completed){}
    private record PatchRoot(String root,String tenant,String caller,String input,String intent,long taskRevision,long graphRevision,String status){}
    private record ExistingNode(String node,String task,String status,Long revision){}

    public record PlannedNode(String nodeId,String capabilityId,String actionId,String actionVersion){}
    public record InitialInput(String nodeId,String inputName,String artifactId,int version){}
    public record PlannedGraph(String planId,String terminalNodeId,List<PlannedNode> nodes,List<Edge> edges,List<InitialInput> inputs){}
    private record Root(String id,String tenant,String caller,String input,String intent) {}
    private record Candidate(String nodeId,String capability) {}
    private static String id(){return UUID.randomUUID().toString();}
    public static String hash(String value){
        try{return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));}
        catch(Exception e){throw new IllegalStateException(e);}
    }
    public GraphAdmission admit(Principal caller,CreateGraph request){return admitInternal(caller,request,null,false);}
    // Only invoked by the independent PlanAdmissionService after compiling and validating a stored proposal.
    public GraphAdmission admitPlanned(Principal caller,CreateGraph request,PlannedGraph plan){return admitInternal(caller,request,plan,false);}
    public GraphAdmission admitFromGateway(Principal caller,CreateGraph request){return admitInternal(caller,request,null,true);}
    private GraphAdmission admitInternal(Principal caller,CreateGraph request,PlannedGraph plan,boolean gateway){
        policy.checkAdmission(caller);
        if(request==null || request.submissionKey()==null || !KEY.matcher(request.submissionKey()).matches()
                || (gateway ? !request.submissionKey().startsWith("internal:a2a:") : request.submissionKey().startsWith("internal:")) || request.inputArtifactRef()==null
                || !INPUT.matcher(request.inputArtifactRef()).matches()) throw Failure.bad("Invalid graph input or submission key");
        String intent=hash(ROOT+"\n"+VERSION+"\n"+request.inputArtifactRef()+(plan==null?"":"\nplan:"+plan.planId()));
        return tx.execute(s->{
            String root=id(),graph=id();
            int inserted=db.update("""
                INSERT INTO cp_task(control_task_id,tenant_id,caller_principal_id,submission_key,intent_hash,
                                    capability_id,capability_version,input_artifact_ref,resolution_evidence_id,binding_ref,status,revision)
                VALUES (?,?,?,?,?,?,?,?,?,?,'RUNNING',2)
                ON CONFLICT(tenant_id,caller_principal_id,submission_key) DO NOTHING
                """,root,caller.tenantId(),caller.principalId(),request.submissionKey(),intent,ROOT,VERSION,
                    request.inputArtifactRef(),id(),"graph-coordinator@1");
            if(inserted==0){
                var winner=db.queryForMap("SELECT control_task_id,intent_hash FROM cp_task WHERE tenant_id=? AND caller_principal_id=? AND submission_key=?",
                        caller.tenantId(),caller.principalId(),request.submissionKey());
                if(!intent.equals(winner.get("intent_hash")))throw Failure.conflict("Submission key bound to another intent");
                String existing=db.queryForObject("SELECT graph_id FROM cp_graph WHERE root_task_id=?",String.class,winner.get("control_task_id"));
                return new GraphAdmission(view(caller,existing),true);
            }
            event(root,1,"TaskAccepted");event(root,2,"GraphStarted");
            db.update("INSERT INTO cp_graph VALUES (?,?,1)",graph,root);
            if(plan==null){
                node(graph,"prepare",PREPARE);node(graph,"analyze",ANALYZE);node(graph,"validate",VALIDATE);node(graph,"combine",COMBINE);
                edge(graph,"prepare","analyze","prepared");edge(graph,"prepare","validate","prepared");
                edge(graph,"analyze","combine","analysis");edge(graph,"validate","combine","validation");
            }else{
                db.update("INSERT INTO cp_graph_plan VALUES (?,?,?,?)",graph,plan.planId(),plan.terminalNodeId(),request.submissionKey());
                db.update("INSERT INTO cp_graph_revision_history(graph_id,graph_revision,plan_id,terminal_node_id) VALUES (?,1,?,?)",graph,plan.planId(),plan.terminalNodeId());
                for(var n:plan.nodes()){
                    node(graph,n.nodeId(),n.capabilityId());
                    db.update("""
                        INSERT INTO cp_plan_node(graph_id,node_id,action_id,action_version,catalog_revision)
                        SELECT ?,?,?,?,revision FROM cp_planning_catalog WHERE action_id=?
                        """,graph,n.nodeId(),n.actionId(),n.actionVersion(),n.actionId());
                }
                for(var e:plan.edges())edge(graph,e.sourceNodeId(),e.targetNodeId(),e.inputName());
                for(var i:plan.inputs())db.update("INSERT INTO cp_graph_input VALUES (?,?,?,?,?)",graph,i.nodeId(),i.inputName(),i.artifactId(),i.version());
            }
            releaseReady(graph,new Root(root,caller.tenantId(),caller.principalId(),request.inputArtifactRef(),intent));
            return new GraphAdmission(view(caller,graph),false);
        });
    }
    private void node(String graph,String node,String cap){
        db.update("INSERT INTO cp_graph_node(graph_id,node_id,capability_id) VALUES (?,?,?)",graph,node,cap);
    }
    private void edge(String graph,String from,String to,String name){
        db.update("INSERT INTO cp_graph_edge VALUES (?,?,?,?)",graph,from,to,name);
    }
    public GraphView get(Principal caller,String graph){return tx.execute(s->view(caller,graph));}
    private GraphView view(Principal caller,String graph){
        // Lock root on read so node statuses and graph projection are from a consistent coordination boundary.
        var roots=db.query("""
            SELECT g.root_task_id,g.graph_revision,t.status,p.plan_id,COALESCE(p.terminal_node_id,'combine')
            FROM cp_graph g JOIN cp_task t ON t.control_task_id=g.root_task_id
            LEFT JOIN cp_graph_revision_history p ON p.graph_id=g.graph_id AND p.graph_revision=g.graph_revision
            WHERE g.graph_id=? AND t.tenant_id=? AND t.caller_principal_id=? FOR SHARE OF t
            """,(r,n)->new GraphView(graph,r.getString(1),r.getLong(2),r.getString(3),List.of(),List.of(),r.getString(4),r.getString(5),List.of(),List.of()),
            graph,caller.tenantId(),caller.principalId());
        if(roots.isEmpty())throw Failure.missing();
        var root=roots.getFirst();
        var nodes=db.query("""
            SELECT n.node_id,n.capability_id,n.control_task_id,CASE WHEN n.retired_revision IS NOT NULL THEN 'SUPERSEDED' ELSE COALESCE(t.status,CASE WHEN ?='CANCELED' THEN 'CANCELED' ELSE 'WAITING' END) END,t.artifact_id,
                p.action_id,p.action_version,p.catalog_revision,
                CASE WHEN n.retired_revision IS NULL AND t.status IS DISTINCT FROM 'COMPLETED' AND NOT c.enabled THEN 'CAPABILITY_DISABLED'
                     WHEN n.retired_revision IS NULL AND t.status IS DISTINCT FROM 'COMPLETED' AND c.revision<>p.catalog_revision THEN 'CAPABILITY_REVISION_CHANGED'
                     ELSE NULL END,n.introduced_revision,n.retired_revision
            FROM cp_graph_node n LEFT JOIN cp_task t USING(control_task_id)
            LEFT JOIN cp_plan_node p USING(graph_id,node_id) LEFT JOIN cp_planning_catalog c USING(action_id)
            WHERE n.graph_id=? ORDER BY n.node_id
            """,(r,n)->new Node(r.getString(1),r.getString(2),r.getString(3),r.getString(4),r.getString(5),
                r.getString(6),r.getString(7),r.getObject(8,Long.class),r.getString(9),r.getLong(10),r.getObject(11,Long.class)),root.status(),graph);
        var edges=db.query("""
            SELECT e.source_node_id,e.target_node_id,e.input_name FROM cp_graph_edge e
            JOIN cp_graph_node src ON src.graph_id=e.graph_id AND src.node_id=e.source_node_id
            JOIN cp_graph_node dst ON dst.graph_id=e.graph_id AND dst.node_id=e.target_node_id
            WHERE e.graph_id=? AND src.retired_revision IS NULL AND dst.retired_revision IS NULL ORDER BY e.target_node_id,e.input_name
            """,
            (r,n)->new Edge(r.getString(1),r.getString(2),r.getString(3)),graph);
        var history=db.query("""
            SELECT graph_revision,plan_id,terminal_node_id,prior_revision,patch_key FROM cp_graph_revision_history
            WHERE graph_id=? ORDER BY graph_revision
            """,(r,n)->new RevisionView(r.getLong(1),r.getString(2),r.getString(3),r.getObject(4,Long.class),r.getString(5)),graph);
        return new GraphView(graph,root.rootTaskId(),root.graphRevision(),root.status(),
            nodes.stream().filter(n->n.retiredRevision()==null).toList(),edges,root.planId(),root.terminalNodeId(),
            nodes.stream().filter(n->n.retiredRevision()!=null).toList(),history);
    }
    private void event(String task,long revision,String type){
        db.update("INSERT INTO cp_task_event(control_task_id,task_revision,event_type) VALUES (?,?,?)",task,revision,type);
    }
    private void releaseReady(String graph,Root root){
        // Serialized by root lock (or graph creation transaction). Only completed, versioned data releases a node.
        var candidates=db.query("""
            SELECT n.node_id,n.capability_id FROM cp_graph_node n WHERE n.graph_id=? AND n.control_task_id IS NULL AND n.retired_revision IS NULL
            AND NOT EXISTS (
              SELECT 1 FROM cp_graph_edge e JOIN cp_graph_node up ON up.graph_id=e.graph_id AND up.node_id=e.source_node_id
              LEFT JOIN cp_task t ON t.control_task_id=up.control_task_id LEFT JOIN cp_artifact a ON a.artifact_id=t.artifact_id
              WHERE e.graph_id=n.graph_id AND e.target_node_id=n.node_id
              AND (t.status IS DISTINCT FROM 'COMPLETED' OR a.artifact_id IS NULL)
            ) ORDER BY n.node_id
            """,(r,n)->new Candidate(r.getString(1),r.getString(2)),graph);
        for(var candidate:candidates){
            String node=candidate.nodeId(), task=id();
            db.update("""
                INSERT INTO cp_graph_input(graph_id,node_id,input_name,artifact_id,artifact_version)
                SELECT e.graph_id,e.target_node_id,e.input_name,a.artifact_id,a.version
                FROM cp_graph_edge e JOIN cp_graph_node up ON up.graph_id=e.graph_id AND up.node_id=e.source_node_id
                JOIN cp_task t ON t.control_task_id=up.control_task_id JOIN cp_artifact a ON a.artifact_id=t.artifact_id
                WHERE e.graph_id=? AND e.target_node_id=? AND t.status='COMPLETED'
                """,graph,node);
            db.update("""
                INSERT INTO cp_task(control_task_id,tenant_id,caller_principal_id,submission_key,intent_hash,capability_id,
                                    capability_version,input_artifact_ref,resolution_evidence_id,binding_ref,status,revision)
                VALUES (?,?,?,?,?,?,?,?,?,?,'ACCEPTED',1)
                """,task,root.tenant(),root.caller(),"internal:"+task,hash(graph+"\n"+node),candidate.capability(),VERSION,
                root.input(),"fixture-mapping:"+candidate.capability()+"@"+VERSION,BINDING);
            if(db.update("UPDATE cp_graph_node SET control_task_id=? WHERE graph_id=? AND node_id=? AND control_task_id IS NULL",task,graph,node)!=1)
                throw Failure.conflict("Graph node already scheduled");
            db.update("INSERT INTO cp_dispatch(control_task_id) VALUES (?)",task);
            event(task,1,"TaskAccepted");
        }
    }
    public GraphWork work(String task){
        var nodes=db.query("SELECT graph_id,node_id FROM cp_graph_node WHERE control_task_id=?",
                (r,n)->new GraphWork(r.getString(1),r.getString(2),List.of()),task);
        if(nodes.isEmpty())return null;
        var node=nodes.getFirst();
        var inputs=db.query("""
            SELECT i.input_name,i.artifact_id,i.artifact_version,a.contents
            FROM cp_graph_input i JOIN cp_artifact a ON a.artifact_id=i.artifact_id AND a.version=i.artifact_version
            WHERE i.graph_id=? AND i.node_id=? ORDER BY i.input_name
            """,(r,n)->new GraphInput(r.getString(1),r.getString(2),r.getInt(3),r.getString(4)),node.graphId(),node.nodeId());
        return new GraphWork(node.graphId(),node.nodeId(),inputs);
    }
    public void checkCurrentCapability(String task){
        var current=db.query("""
            SELECT n.retired_revision IS NULL AND c.enabled AND c.revision=p.catalog_revision FROM cp_graph_node n JOIN cp_plan_node p USING(graph_id,node_id)
            JOIN cp_planning_catalog c USING(action_id) WHERE n.control_task_id=? FOR SHARE OF c
            """,(r,n)->r.getBoolean(1),task);
        if(!current.isEmpty()&&!current.getFirst())throw Failure.forbidden();
    }
    public static boolean remote(String capability){return ANALYZE.equals(capability)||VALIDATE.equals(capability);}
    public static String peer(String cap){return ANALYZE.equals(cap)?"fixture-agent-a":"fixture-agent-b";}
    public static String skill(String cap){return ANALYZE.equals(cap)?"analyze-artifact":"validate-artifact";}
    public static String expected(String cap,String original,GraphWork work){
        return switch(cap){
            case PREPARE -> {if(!work.inputs().isEmpty())throw Failure.bad("Unexpected prepare input");yield "prepared:"+original;}
            case ANALYZE, ANALYZE_LOCAL, VALIDATE -> {if(work.inputs().size()!=1 || !work.inputs().getFirst().name().equals("prepared")) throw Failure.bad("Missing prepared artifact");
                yield ((ANALYZE.equals(cap)||ANALYZE_LOCAL.equals(cap))?"analyzed:":"checked:")+work.inputs().getFirst().contents();}
            case COMBINE -> {if(work.inputs().size()!=2 || !work.inputs().get(0).name().equals("analysis") || !work.inputs().get(1).name().equals("validation"))
                throw Failure.bad("Missing join inputs");yield "combined:"+work.inputs().get(0).contents()+"|"+work.inputs().get(1).contents();}
            default -> throw Failure.bad("Unknown graph capability");
        };
    }
    /** Report is validated against fixture registry binding; this is not independent remote attestation. */
    public void recordRemote(String task,String tenant,String cap,A2AReceipt r){
        if(!remote(cap)){if(r!=null)throw Failure.bad("Local node cannot report A2A");return;}
        if(r==null || !peer(cap).equals(r.remoteAgentId()) || !skill(cap).equals(r.skillId())
                || r.endpoint()==null || !r.endpoint().matches("http://127\\.0\\.0\\.1:[1-9][0-9]{0,4}(/[A-Za-z0-9_-]+)*")
                || r.cardDigest()==null || !r.cardDigest().matches("[a-f0-9]{64}")
                || !validId(r.messageId()) || !Set.of("TASK","MESSAGE").contains(Objects.toString(r.responseKind(),""))
                || ("TASK".equals(r.responseKind()) ? !validId(r.remoteTaskId()) || !validId(r.remoteContextId())
                    : r.remoteTaskId()!=null || (r.remoteContextId()!=null&&!validId(r.remoteContextId()))))
            throw Failure.bad("Invalid fixture A2A interaction");
        int inserted=db.update("""
            INSERT INTO cp_a2a_interaction(control_task_id,tenant_id,remote_agent_id,endpoint,skill_id,capability_version,card_digest,
              message_id,remote_task_id,remote_context_id,response_kind) VALUES (?,?,?,?,?,?,?,?,?,?,?) ON CONFLICT DO NOTHING
            """,task,tenant,r.remoteAgentId(),r.endpoint(),r.skillId(),VERSION,r.cardDigest(),r.messageId(),r.remoteTaskId(),r.remoteContextId(),r.responseKind());
        if(inserted!=1)throw Failure.conflict("Remote interaction already bound");
    }
    private static boolean validId(String x){return x!=null&&KEY.matcher(x).matches();}
    // Called from TaskService in its completion transaction, AFTER the child's artifact is stored.
    public boolean childCompleted(String task,String result){
        GraphWork work=work(task);
        if(work==null)return false;
        Root root=db.query("""
            SELECT t.control_task_id,t.tenant_id,t.caller_principal_id,t.input_artifact_ref,t.intent_hash
            FROM cp_graph g JOIN cp_task t ON t.control_task_id=g.root_task_id WHERE g.graph_id=? FOR UPDATE OF t
            """,(r,n)->new Root(r.getString(1),r.getString(2),r.getString(3),r.getString(4),r.getString(5)),work.graphId()).getFirst();
        releaseReady(work.graphId(),root);
        String terminal=db.query("""
            SELECT h.terminal_node_id FROM cp_graph_revision_history h JOIN cp_graph g USING(graph_id)
            WHERE h.graph_id=? AND h.graph_revision=g.graph_revision
            """,(r,n)->r.getString(1),work.graphId())
            .stream().findFirst().orElse("combine");
        if(work.nodeId().equals(terminal)){
            String artifact="result-"+root.id();
            db.update("INSERT INTO cp_artifact VALUES (?,?,1,?)",artifact,root.id(),result);
            var revisions=db.query("UPDATE cp_task SET status='COMPLETED',revision=revision+1,artifact_id=? WHERE control_task_id=? AND status='RUNNING' RETURNING revision",
                    (r,n)->r.getLong(1),artifact,root.id());
            if(revisions.size()!=1)throw Failure.conflict("Root already completed");
            event(root.id(),revisions.getFirst(),"TaskCompleted");
            db.update("INSERT INTO cp_inbox(delivery_id,control_task_id,artifact_id) VALUES (?,?,?)",id(),root.id(),artifact);
        }
        return true;
    }

    /** The graph root is the structural serialization point; snapshot only authorized, immutable artifact refs. */
    public ReplanBasis replanBasis(Principal caller,String graph,long expectedRevision,boolean lockForPatch){
        policy.checkAdmission(caller);
        PatchRoot root=patchRoot(caller,graph,lockForPatch);
        if(root.graphRevision()!=expectedRevision)throw Failure.conflict("Graph revision changed");
        if(!"RUNNING".equals(root.status()))throw Failure.conflict("Root is not running");
        String plan=db.query("""
            SELECT plan_id FROM cp_graph_revision_history WHERE graph_id=? AND graph_revision=?
            """,(r,n)->r.getString(1),graph,expectedRevision).stream().findFirst()
            .orElseThrow(()->Failure.conflict("Only planner-admitted graphs support replan"));
        if(lockForPatch){
            // Existing claim locks dispatch then child; completion locks child then root.
            // Holding root and NOWAIT on both affected row sets prevents lock-order deadlock:
            // any claim/completion already in progress makes this patch conflict and roll back.
            try{
                db.query("""
                    SELECT d.control_task_id FROM cp_dispatch d JOIN cp_graph_node n USING(control_task_id)
                    WHERE n.graph_id=? AND n.retired_revision IS NULL ORDER BY d.control_task_id FOR UPDATE OF d NOWAIT
                    """,(r,n)->r.getString(1),graph);
                var tasks=db.query("""
                    SELECT t.status FROM cp_task t JOIN cp_graph_node n USING(control_task_id)
                    WHERE n.graph_id=? AND n.retired_revision IS NULL ORDER BY t.control_task_id FOR UPDATE OF t NOWAIT
                    """,(r,n)->r.getString(1),graph);
                if(tasks.stream().anyMatch(x->!Set.of("ACCEPTED","COMPLETED").contains(x)))
                    throw Failure.conflict("Graph has in-flight or unresolved work; reconcile before patch");
            }catch(DataAccessException busy){
                // Spring JDBC version may wrap PostgreSQL NOWAIT as UncategorizedSQLException.
                // Translate explicitly only the PostgreSQL lock_not_available SQLSTATE.
                for(Throwable cause=busy;cause!=null;cause=cause.getCause())
                    if(cause instanceof SQLException sql && "55P03".equals(sql.getSQLState()))
                        throw Failure.conflict("Graph worker transition in progress; recheck before patch");
                throw busy;
            }
        }
        var completed=db.query("""
            SELECT a.artifact_id,a.version FROM cp_graph_node n JOIN cp_task t USING(control_task_id)
            JOIN cp_artifact a ON a.artifact_id=t.artifact_id
            WHERE n.graph_id=? AND n.retired_revision IS NULL AND t.status='COMPLETED' ORDER BY a.artifact_id
            """,(r,n)->new CompletedEvidence(r.getString(1),r.getInt(2)),graph);
        return new ReplanBasis(graph,root.root(),expectedRevision,plan,root.input(),List.copyOf(completed));
    }
    private PatchRoot patchRoot(Principal caller,String graph,boolean exclusive){
        return db.query("""
            SELECT t.control_task_id,t.tenant_id,t.caller_principal_id,t.input_artifact_ref,t.intent_hash,
                t.revision,g.graph_revision,t.status
            FROM cp_graph g JOIN cp_task t ON t.control_task_id=g.root_task_id
            WHERE g.graph_id=? AND t.tenant_id=? AND t.caller_principal_id=?
            """+(exclusive?" FOR UPDATE OF t":" FOR SHARE OF t"),
            (r,n)->new PatchRoot(r.getString(1),r.getString(2),r.getString(3),r.getString(4),r.getString(5),r.getLong(6),r.getLong(7),r.getString(8)),
            graph,caller.tenantId(),caller.principalId()).stream().findFirst().orElseThrow(Failure::missing);
    }

    /** The caller MUST already hold the exclusive root + NOWAIT child/dispatch locks from replanBasis
     * and independently revalidate the exact scoped proposal in the same transaction.
     */
    public GraphAdmission applyReplan(Principal caller,String graph,long expectedRevision,String patchKey,PlannedGraph plan){
        PatchRoot root=patchRoot(caller,graph,true);
        if(root.graphRevision()!=expectedRevision||!"RUNNING".equals(root.status()))throw Failure.conflict("Graph revision/state changed");
        long next=expectedRevision+1;
        // Reject even expired running attempts: expiry alone does not establish absence of remote effects.
        var existing=db.query("""
            SELECT n.node_id,n.control_task_id,COALESCE(t.status,'WAITING'),t.revision
            FROM cp_graph_node n LEFT JOIN cp_task t USING(control_task_id)
            WHERE n.graph_id=? AND n.retired_revision IS NULL ORDER BY n.node_id
            """,(r,n)->new ExistingNode(r.getString(1),r.getString(2),r.getString(3),r.getObject(4,Long.class)),graph);
        if(existing.stream().anyMatch(n->!Set.of("WAITING","ACCEPTED","COMPLETED").contains(n.status())))
            throw Failure.conflict("Graph has in-flight or unresolved work; reconcile before patch");
        for(var old:existing){
            if("COMPLETED".equals(old.status()))continue;
            if(old.task()!=null){
                if(Boolean.TRUE.equals(db.queryForObject("SELECT EXISTS(SELECT 1 FROM cp_attempt WHERE control_task_id=?)",Boolean.class,old.task())))
                    throw Failure.conflict("Old candidate already has execution history");
                if(db.update("UPDATE cp_task SET status='CANCELED',revision=revision+1 WHERE control_task_id=? AND status='ACCEPTED' AND revision=?",
                    old.task(),old.revision())!=1)throw Failure.conflict("Old candidate state changed");
                db.update("UPDATE cp_dispatch SET consumed=true WHERE control_task_id=?",old.task());
                event(old.task(),old.revision()+1,"GraphNodeSuperseded");
            }
            db.update("UPDATE cp_graph_node SET retired_revision=? WHERE graph_id=? AND node_id=? AND retired_revision IS NULL",next,graph,old.node());
        }
        // New identities include structural revision; no old Node/Task/Attempt ID is recycled.
        Map<String,String> names=new HashMap<>();
        for(var n:plan.nodes()){
            String id="r"+next+"-"+n.nodeId();names.put(n.nodeId(),id);
            db.update("INSERT INTO cp_graph_node(graph_id,node_id,capability_id,introduced_revision) VALUES (?,?,?,?)",graph,id,n.capabilityId(),next);
            db.update("""
                INSERT INTO cp_plan_node(graph_id,node_id,action_id,action_version,catalog_revision)
                SELECT ?,?,?,?,revision FROM cp_planning_catalog WHERE action_id=?
                """,graph,id,n.actionId(),n.actionVersion(),n.actionId());
        }
        for(var e:plan.edges())edge(graph,names.get(e.sourceNodeId()),names.get(e.targetNodeId()),e.inputName());
        for(var input:plan.inputs()){
            var producer=db.query("""
                SELECT n.node_id FROM cp_graph_node n JOIN cp_task t USING(control_task_id) JOIN cp_artifact a ON a.artifact_id=t.artifact_id
                WHERE n.graph_id=? AND n.retired_revision IS NULL AND t.status='COMPLETED' AND a.artifact_id=? AND a.version=?
                """,(r,n)->r.getString(1),graph,input.artifactId(),input.version());
            String target=names.get(input.nodeId());
            if(!producer.isEmpty())edge(graph,producer.getFirst(),target,input.inputName());
            else db.update("INSERT INTO cp_graph_input VALUES (?,?,?,?,?)",graph,target,input.inputName(),input.artifactId(),input.version());
        }
        String terminal=names.get(plan.terminalNodeId());
        if(terminal==null)throw Failure.bad("Patch is missing a terminal node");
        db.update("""
            INSERT INTO cp_graph_revision_history(graph_id,graph_revision,plan_id,terminal_node_id,patch_key,prior_revision)
            VALUES (?,?,?,?,?,?)
            """,graph,next,plan.planId(),terminal,patchKey,expectedRevision);
        if(db.update("UPDATE cp_graph SET graph_revision=? WHERE graph_id=? AND graph_revision=?",next,graph,expectedRevision)!=1)
            throw Failure.conflict("Graph revision changed");
        if(db.update("UPDATE cp_task SET revision=revision+1 WHERE control_task_id=? AND status='RUNNING' AND revision=?",root.root(),root.taskRevision())!=1)
            throw Failure.conflict("Root revision changed");
        event(root.root(),root.taskRevision()+1,"GraphPatched");
        releaseReady(graph,new Root(root.root(),root.tenant(),root.caller(),root.input(),root.intent()));
        return new GraphAdmission(view(caller,graph),false);
    }
}
