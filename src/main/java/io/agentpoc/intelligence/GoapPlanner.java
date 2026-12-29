package io.agentpoc.intelligence;

import org.springframework.stereotype.Component;
import java.util.*;

/** Bounded uniform-cost GOAP (A* with h=0): positive predicates, monotonic effects, no side effects.
 * Unknown/false never satisfies a positive precondition. No authority, network or LLM dependency.
 */
@Component
public final class GoapPlanner implements PlannerPort {
    private static final int MAX_STATES=4096, MAX_ACTIONS=32, MAX_PREDICATES=32;
    private record Search(Set<String> facts,List<ActionSpec> steps,int cost,String order){}
    @Override public PlanProposal propose(GoalSpec goal,ContextSnapshot context,List<ActionSpec> candidates){
        Objects.requireNonNull(goal);Objects.requireNonNull(context);Objects.requireNonNull(candidates);
        if(goal.desiredPredicates()==null||goal.desiredPredicates().isEmpty()||context.facts()==null)
            throw new IllegalArgumentException("Goal and context required");
        if(candidates.size()>MAX_ACTIONS)return result(goal,context,Outcome.SEARCH_LIMIT,List.of(),0,0);
        Set<String> vocabulary=new HashSet<>(context.facts().keySet());vocabulary.addAll(goal.desiredPredicates());
        Set<String> ids=new HashSet<>();
        for(var a:candidates){
            if(a==null||a.actionId()==null||!ids.add(a.actionId())||a.cost()<1||a.cost()>10000
                ||a.preconditions()==null||a.expectedEffects()==null||a.expectedEffects().isEmpty())
                throw new IllegalArgumentException("Invalid/duplicate action");
            vocabulary.addAll(a.preconditions());vocabulary.addAll(a.expectedEffects());
        }
        if(vocabulary.size()>MAX_PREDICATES)return result(goal,context,Outcome.SEARCH_LIMIT,List.of(),0,0);
        Set<String> start=new HashSet<>();
        context.facts().forEach((k,v)->{if(v==Truth.TRUE)start.add(k);});
        if(start.containsAll(goal.desiredPredicates()))return result(goal,context,Outcome.ALREADY_SATISFIED,List.of(),0,0);
        var ordered=candidates.stream().sorted(Comparator.comparing(ActionSpec::actionId)).toList();
        var open=new PriorityQueue<Search>(Comparator.comparingInt(Search::cost).thenComparing(Search::order));
        var best=new HashMap<Set<String>,Integer>();
        var initial=new Search(Set.copyOf(start),List.of(),0,"");open.add(initial);best.put(initial.facts(),0);
        int expanded=0;
        while(!open.isEmpty()){
            var current=open.poll();
            if(current.cost()!=best.get(current.facts()))continue;
            if(++expanded>MAX_STATES)return result(goal,context,Outcome.SEARCH_LIMIT,List.of(),0,expanded-1);
            if(current.facts().containsAll(goal.desiredPredicates()))return result(goal,context,Outcome.FOUND,current.steps(),current.cost(),expanded);
            for(var action:ordered){
                if(!current.facts().containsAll(action.preconditions()))continue;
                Set<String> after=new HashSet<>(current.facts());if(!after.addAll(action.expectedEffects()))continue;
                after=Set.copyOf(after);int cost=current.cost()+action.cost();
                if(cost>=best.getOrDefault(after,Integer.MAX_VALUE))continue;
                best.put(after,cost);List<ActionSpec> steps=new ArrayList<>(current.steps());steps.add(action);
                open.add(new Search(after,List.copyOf(steps),cost,current.order()+"/"+action.actionId()));
            }
        }
        return result(goal,context,Outcome.UNREACHABLE,List.of(),0,expanded);
    }
    private PlanProposal result(GoalSpec goal,ContextSnapshot context,Outcome outcome,List<ActionSpec> steps,int cost,int expanded){
        return new PlanProposal(goal.goalId(),goal.version(),context.snapshotId(),context.revision(),outcome,List.copyOf(steps),cost,expanded);
    }
}
