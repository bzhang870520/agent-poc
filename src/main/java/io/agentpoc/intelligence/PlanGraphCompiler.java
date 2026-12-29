package io.agentpoc.intelligence;

import io.agentpoc.domain.Failure;
import io.agentpoc.graph.GraphService.*;
import io.agentpoc.intelligence.ConditionProvider.*;
import io.agentpoc.intelligence.PlannerPort.*;
import org.springframework.stereotype.Component;
import java.util.*;

/** Independent control-plane validator; never calls the planner or trusts claimed effects as actual facts.
 * The accepted monotonic, single-effect, read-only fixture subset makes dependencies explicit.
 */
@Component
public class PlanGraphCompiler {
    private static Failure invalid(){return new Failure(422,"INVALID_PLAN_PROPOSAL","Proposal does not satisfy current goal, evidence or action contract");}
    public PlannedGraph compile(String planId,GoalSpec goal,Snapshot initial,List<ActionSpec> allowed,PlanProposal plan){
        if(plan==null||!goal.goalId().equals(plan.goalId())||!goal.version().equals(plan.goalVersion())
            ||!initial.context().snapshotId().equals(plan.snapshotId())||initial.context().revision()!=plan.snapshotRevision()
            ||goal.desiredPredicates().size()!=1||plan.outcome()!=Outcome.FOUND||plan.proposedSteps()==null
            ||plan.proposedSteps().isEmpty()||plan.proposedSteps().size()>32)throw invalid();
        var catalog=new HashMap<String,ActionSpec>();allowed.forEach(a->catalog.put(a.actionId(),a));
        Set<String> facts=new HashSet<>();
        initial.context().facts().forEach((k,v)->{if(v==Truth.TRUE)facts.add(k);});
        var evidence=new HashMap<String,Evidence>();initial.evidence().evidence().forEach(e->evidence.put(e.predicate(),e));
        var nodes=new ArrayList<PlannedNode>();var edges=new ArrayList<Edge>();var inputs=new ArrayList<InitialInput>();
        var producers=new HashMap<String,String>();var used=new HashSet<String>();
        int totalCost=0;
        for(var a:plan.proposedSteps()){
            if(a==null||!a.equals(catalog.get(a.actionId()))||!used.add(a.actionId())
                ||a.expectedEffects().size()!=1||!facts.containsAll(a.preconditions()))throw invalid();
            String effect=a.expectedEffects().getFirst();
            if(facts.contains(effect))throw invalid(); // No redundant or duplicate produced facts.
            String node=a.actionId();
            nodes.add(new PlannedNode(node,a.capabilityId(),a.actionId(),a.version()));totalCost+=a.cost();
            for(String pre:a.preconditions()){
                if(PlanningCatalog.INPUT.equals(pre))continue;
                if(producers.containsKey(pre))edges.add(new Edge(producers.get(pre),node,pre));
                else {
                    Evidence found=evidence.get(pre);
                    if(found==null)throw invalid();
                    inputs.add(new InitialInput(node,pre,found.artifactId(),found.version()));
                }
            }
            // Only a speculative planning state, never written to authoritative condition/Task state.
            facts.add(effect);producers.put(effect,node);
        }
        String terminal=producers.get(goal.desiredPredicates().getFirst());
        if(terminal==null||totalCost!=plan.totalCost())throw invalid();
        // Ensure every scheduled node contributes to terminal via data dependencies; no irrelevant actions.
        Set<String> connected=new HashSet<>(Set.of(terminal));
        boolean changed;
        do{changed=false;for(var edge:edges)if(connected.contains(edge.targetNodeId()))changed|=connected.add(edge.sourceNodeId());}while(changed);
        if(connected.size()!=nodes.size())throw invalid();
        return new PlannedGraph(planId,terminal,List.copyOf(nodes),List.copyOf(edges),List.copyOf(inputs));
    }
}
