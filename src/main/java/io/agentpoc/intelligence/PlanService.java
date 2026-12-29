package io.agentpoc.intelligence;

import io.agentpoc.domain.Contracts.Principal;
import io.agentpoc.domain.Failure;
import io.agentpoc.graph.GraphService;
import io.agentpoc.graph.GraphService.*;
import io.agentpoc.intelligence.ConditionProvider.*;
import io.agentpoc.intelligence.PlannerPort.*;
import io.agentpoc.policy.FixturePolicy;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

import java.util.*;
import java.util.regex.Pattern;

/** Intelligence-facing proposal storage plus a separate, transactional control-plane admission gate. */
@Service
public class PlanService {
    private static final Pattern KEY=Pattern.compile("[A-Za-z0-9._:-]{1,128}");
    private static final Pattern INPUT=Pattern.compile("artifact://[A-Za-z0-9_-]{1,80}@v[1-9][0-9]{0,8}");
    private final JdbcTemplate db;private final TransactionTemplate tx;private final ObjectMapper json;
    private final PlannerPort planner;private final PlanningCatalog registry;private final ConditionProvider conditions;
    private final FixturePolicy policy;private final PlanGraphCompiler compiler;private final GraphService graphs;
    public PlanService(JdbcTemplate db,TransactionTemplate tx,ObjectMapper json,PlannerPort planner,PlanningCatalog registry,
                       ConditionProvider conditions,FixturePolicy policy,PlanGraphCompiler compiler,GraphService graphs){
        this.db=db;this.tx=tx;this.json=json;this.planner=planner;this.registry=registry;this.conditions=conditions;
        this.policy=policy;this.compiler=compiler;this.graphs=graphs;
    }
    public record Propose(String goalId,String inputArtifactRef,List<EvidenceRef> evidenceRefs){}
    public record Admit(String planId,String submissionKey){}
    public record PlanView(String planId,String inputArtifactRef,GoalSpec goal,ContextSnapshot snapshot,EvidenceSet evidence,
                           String catalogRevisionDigest,PlanProposal proposal,String plannerKind){}
    private record Stored(String id,String tenant,String caller,String input,String goal,String catalog,
                          EvidenceSet evidence,ContextSnapshot snapshot,PlanProposal proposal){}
    public PlanView propose(Principal caller,Propose request){
        policy.checkAdmission(caller);
        if(request==null||request.inputArtifactRef()==null||!INPUT.matcher(request.inputArtifactRef()).matches())throw Failure.bad("Invalid seed reference");
        return tx.execute(s->{
            GoalSpec goal=registry.goal(request.goalId());var available=registry.enabled();
            var snapshot=conditions.snapshot(caller,request.inputArtifactRef(),UUID.randomUUID().toString(),request.evidenceRefs());
            // No Worker, Task, or action authority is created here.
            PlanProposal proposal=planner.propose(goal,snapshot.context(),available.actions());
            String id=UUID.randomUUID().toString();
            db.update("INSERT INTO cp_plan_proposal VALUES (?,?,?,?,?,?,?,?,?)",id,caller.tenantId(),caller.principalId(),request.inputArtifactRef(),
                goal.goalId(),available.revisionDigest(),json.writeValueAsString(snapshot.evidence()),json.writeValueAsString(snapshot.context()),
                json.writeValueAsString(proposal));
            return new PlanView(id,request.inputArtifactRef(),goal,snapshot.context(),snapshot.evidence(),available.revisionDigest(),proposal,"BOUNDED_GOAP");
        });
    }
    private Stored load(Principal caller,String id,boolean lock){
        return db.query("""
            SELECT * FROM cp_plan_proposal WHERE plan_id=? AND tenant_id=? AND caller_id=?
            """+(lock?" FOR UPDATE":""),(r,n)->new Stored(r.getString("plan_id"),r.getString("tenant_id"),r.getString("caller_id"),
                r.getString("input_artifact_ref"),r.getString("goal_id"),r.getString("catalog_digest"),
                json.readValue(r.getString("evidence_json"),EvidenceSet.class),
                json.readValue(r.getString("snapshot_json"),ContextSnapshot.class),
                json.readValue(r.getString("proposal_json"),PlanProposal.class)),id,caller.tenantId(),caller.principalId())
            .stream().findFirst().orElseThrow(Failure::missing);
    }
    public PlanView get(Principal caller,String planId){
        Stored p=load(caller,planId,false);
        return new PlanView(p.id(),p.input(),registry.goal(p.goal()),p.snapshot(),p.evidence(),p.catalog(),p.proposal(),"BOUNDED_GOAP");
    }
    public GraphAdmission admit(Principal caller,Admit request){
        policy.checkAdmission(caller);
        if(request==null||request.planId()==null||!KEY.matcher(request.planId()).matches()||request.submissionKey()==null||
            !KEY.matcher(request.submissionKey()).matches()||request.submissionKey().startsWith("internal:"))throw Failure.bad("Invalid plan admission");
        return tx.execute(s->{
            Stored p=load(caller,request.planId(),true);
            // One accepted graph per immutable proposal. Replay does not re-plan or grant new authority.
            var existing=db.query("SELECT graph_id,submission_key FROM cp_graph_plan WHERE plan_id=?",
                (r,n)->Map.entry(r.getString(1),r.getString(2)),p.id());
            if(!existing.isEmpty()){
                if(!existing.getFirst().getValue().equals(request.submissionKey()))throw Failure.conflict("Plan already admitted under another key");
                return new GraphAdmission(graphs.get(caller,existing.getFirst().getKey()),true);
            }
            var available=registry.enabled();
            if(!available.revisionDigest().equals(p.catalog()))throw Failure.conflict("Capability catalog changed; generate a new proposal");
            List<EvidenceRef> refs=p.evidence().evidence().stream().map(e->new EvidenceRef(e.artifactId(),e.version())).toList();
            Snapshot current=conditions.snapshot(caller,p.input(),p.snapshot().snapshotId(),refs);
            if(!current.context().equals(p.snapshot())||!current.evidence().equals(p.evidence()))
                throw Failure.conflict("Condition evidence changed; generate a new proposal");
            if(p.proposal().outcome()!=Outcome.FOUND)
                throw new Failure(422,"PLAN_NOT_EXECUTABLE","Proposal is already satisfied, unreachable, or search limited");
            PlannedGraph graph=compiler.compile(p.id(),registry.goal(p.goal()),current,available.actions(),p.proposal());
            return graphs.admitPlanned(caller,new CreateGraph(request.submissionKey(),p.input()),graph);
        });
    }
}
