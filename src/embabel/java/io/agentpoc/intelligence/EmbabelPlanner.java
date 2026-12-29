package io.agentpoc.intelligence;

import com.embabel.agent.api.common.PlannerType;
import com.embabel.agent.core.ProcessOptions;
import com.embabel.agent.spi.support.DefaultPlannerFactory;
import com.embabel.plan.Action;
import com.embabel.plan.Plan;
import com.embabel.plan.common.condition.ConditionAction;
import com.embabel.plan.common.condition.ConditionGoal;
import com.embabel.plan.common.condition.ConditionDetermination;
import com.embabel.plan.common.condition.WorldStateDeterminer;
import org.springframework.stereotype.Component;
import java.util.*;

/** Binary adapter to Embabel 1.5.6 via public PlannerFactory SPI, not AgentProcess.
 * Conservative positive-only search: UNKNOWN is projected to FALSE here but the authoritative ContextSnapshot is unchanged.
 * No callbacks that execute actions, no LLM, no blackboard/agent runtime.
 */
@Component
public class EmbabelPlanner implements PlannerPort {
    @Override public String kind(){return "EMBABEL_GOAP";}
    @Override public PlanProposal propose(GoalSpec goal,ContextSnapshot context,List<ActionSpec> candidates){
        if(candidates.size()>32)return result(goal,context,Outcome.SEARCH_LIMIT,List.of());
        var known=new TreeSet<String>(context.facts().keySet());known.addAll(goal.desiredPredicates());
        var byId=new TreeMap<String,ActionSpec>();
        for(var a:candidates){
            if(a==null||a.actionId()==null||a.cost()<1||a.cost()>10000||a.preconditions()==null||a.expectedEffects()==null||a.expectedEffects().isEmpty()
                ||byId.putIfAbsent(a.actionId(),a)!=null)throw new IllegalArgumentException("Invalid action spec");
            known.addAll(a.preconditions());known.addAll(a.expectedEffects());
        }
        // Limit state vocabulary for library execution; library has its own search iteration budget.
        if(known.size()>12)return result(goal,context,Outcome.SEARCH_LIMIT,List.of());
        var world=new TreeMap<String,ConditionDetermination>();
        for(var predicate:known)world.put(predicate,context.facts().get(predicate)==Truth.TRUE?ConditionDetermination.TRUE:ConditionDetermination.FALSE);
        if(goal.desiredPredicates().stream().allMatch(x->world.get(x)==ConditionDetermination.TRUE))
            return result(goal,context,Outcome.ALREADY_SATISFIED,List.of());
        int maxCost=byId.values().stream().mapToInt(ActionSpec::cost).max().orElse(1);
        List<Action> actions=new ArrayList<>();
        for(var a:byId.values()){
            Map<String,ConditionDetermination> pre=positive(a.preconditions()),post=positive(a.expectedEffects());
            actions.add(ConditionAction.Companion.invoke(a.actionId(),a.preconditions(),pre,a.expectedEffects(),post,
                state->(double)a.cost()/maxCost,state->0.0));
        }
        var determiner=WorldStateDeterminer.Companion.fromMap(world);
        var planner=DefaultPlannerFactory.INSTANCE.createPlanner(new ProcessOptions().withPlannerType(PlannerType.GOAP),determiner);
        Plan actual=planner.planToGoal(actions,ConditionGoal.Companion.invoke(goal.goalId(),goal.desiredPredicates(),state->1.0));
        // Null does not distinguish no route from the library iteration cap; do not claim optimality or exact reachability.
        if(actual==null)return result(goal,context,Outcome.NO_PLAN,List.of());
        List<ActionSpec> mapped=new ArrayList<>();
        for(Action a:actual.getActions()){
            ActionSpec spec=byId.get(a.getName());
            if(spec==null)throw new IllegalStateException("Embabel returned unknown action");
            mapped.add(spec);
        }
        if(mapped.isEmpty())throw new IllegalStateException("Empty Embabel plan for unsatisfied goal");
        return result(goal,context,Outcome.FOUND,mapped);
    }
    private Map<String,ConditionDetermination> positive(List<String> facts){
        Map<String,ConditionDetermination> result=new TreeMap<>();facts.forEach(x->result.put(x,ConditionDetermination.TRUE));return result;
    }
    private PlanProposal result(GoalSpec goal,ContextSnapshot context,Outcome outcome,List<ActionSpec> steps){
        return new PlanProposal(goal.goalId(),goal.version(),context.snapshotId(),context.revision(),outcome,List.copyOf(steps),
            steps.stream().mapToInt(ActionSpec::cost).sum(),null);
    }
}
