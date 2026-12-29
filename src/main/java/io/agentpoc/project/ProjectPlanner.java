package io.agentpoc.project;

import io.agentpoc.domain.Failure;
import io.agentpoc.intelligence.GoapPlanner;
import io.agentpoc.intelligence.PlannerPort.*;
import org.springframework.stereotype.Component;
import java.util.*;

/** Pure project-specific GOAP proposal and independent compiler over an allow-listed role action catalog.
 * Goal is published QA evidence, not assumed pass: actual QA report determines the following proposal. */
@Component
public final class ProjectPlanner {
    private final GoapPlanner planner;
    public ProjectPlanner(GoapPlanner planner){this.planner=planner;}
    public record Node(String id,String role,String kind){}
    public record Dependency(String source,String target){}
    public record Compiled(String plannerKind,PlanProposal proposal,List<Node> nodes,List<Dependency> edges){}
    private record Spec(Node node,ActionSpec action){}
    private static Spec spec(String id,String role,String kind,String pre,String effect){
        return new Spec(new Node(id,role,kind),new ActionSpec(id,"1.0.0","project."+kind.toLowerCase(Locale.ROOT),"1.0.0",
            List.of(pre),List.of(effect),1));
    }

    public Compiled plan(String projectId,long revision,String defectNode,String defectDigest){
        String goalFact="test-evidence-r"+revision;
        List<Spec> catalog;
        Map<String,Truth> facts;
        var producers=new HashMap<String,String>();
        if(revision==1){
            if(defectNode!=null||defectDigest!=null)throw Failure.conflict("Initial project graph cannot depend on a defect");
            facts=Map.of("project-goal",Truth.TRUE);
            catalog=List.of(spec("prd","PRODUCT","REQUIREMENTS","project-goal","requirements"),
                spec("adr","ARCHITECT","DESIGN","requirements","design"),
                spec("implement-r1","DEVELOPER","IMPLEMENTATION","design","candidate-r1"),
                spec("test-r1","QA","TEST","candidate-r1",goalFact));
        }else{
            if(revision<2||revision>3||!Objects.equals(defectNode,"test-r"+(revision-1))||defectDigest==null)
                throw Failure.conflict("Replan requires exact prior failed QA evidence");
            String defectFact="defect-r"+(revision-1);
            facts=Map.of(defectFact,Truth.TRUE);producers.put(defectFact,defectNode);
            catalog=List.of(spec("implement-r"+revision,"DEVELOPER","IMPLEMENTATION",defectFact,"candidate-r"+revision),
                spec("test-r"+revision,"QA","TEST","candidate-r"+revision,goalFact));
        }
        var goal=new GoalSpec("project-qa-evidence","1.0.0",List.of(goalFact));
        var snapshot=new ContextSnapshot(projectId+":r"+revision+(defectDigest==null?"":":"+defectDigest),revision,facts);
        var proposal=planner.propose(goal,snapshot,catalog.stream().map(Spec::action).toList());
        if(proposal.outcome()!=Outcome.FOUND||!goal.goalId().equals(proposal.goalId())||!snapshot.snapshotId().equals(proposal.snapshotId())||
            proposal.snapshotRevision()!=revision||proposal.proposedSteps().size()!=catalog.size())
            throw Failure.conflict("No complete project graph proposal");
        // Independent compiler: action signatures must exactly match local specs, role metadata cannot come from a model.
        var candidates=new HashMap<String,Spec>();for(Spec spec:catalog)candidates.put(spec.action().actionId(),spec);
        var known=new HashSet<String>(facts.keySet());var nodes=new ArrayList<Node>();var edges=new LinkedHashSet<Dependency>();
        for(ActionSpec step:proposal.proposedSteps()){
            Spec allowed=candidates.remove(step.actionId());
            if(allowed==null||!allowed.action().equals(step)||!known.containsAll(step.preconditions()))
                throw Failure.conflict("Invalid project plan action or prerequisites");
            nodes.add(allowed.node());
            for(String pre:step.preconditions())if(producers.containsKey(pre))edges.add(new Dependency(producers.get(pre),allowed.node().id()));
            for(String effect:step.expectedEffects()){
                if(!known.add(effect))throw Failure.conflict("Ambiguous project evidence producer");
                producers.put(effect,allowed.node().id());
            }
        }
        if(!known.containsAll(goal.desiredPredicates())||!candidates.isEmpty())throw Failure.conflict("Project goal not covered by compiled graph");
        return new Compiled(planner.kind(),proposal,List.copyOf(nodes),List.copyOf(edges));
    }
}
