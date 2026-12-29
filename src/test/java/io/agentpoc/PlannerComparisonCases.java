package io.agentpoc;

import io.agentpoc.intelligence.ConditionProvider.*;
import io.agentpoc.intelligence.PlannerPort.*;
import java.util.*;

final class PlannerComparisonCases {
    record Case(String name,GoalSpec goal,Snapshot snapshot,List<ActionSpec> candidates,Outcome expected,int cost){}
    static ActionSpec a(String id,String cap,int cost,List<String> pre,String post){
        return new ActionSpec(id,"1.0.0",cap,"1.0.0",pre,List.of(post),cost);
    }
    static List<Case> cases(){
        var actions=List.of(a("prepare","cap.prepare",1,List.of("input"),"prepared"),
            a("analyze","cap.analyze",2,List.of("prepared"),"analysis"),
            a("analyze-local","cap.analyze-local",8,List.of("prepared"),"analysis"),
            a("validate","cap.validate",2,List.of("prepared"),"validation"),
            a("combine","cap.combine",1,List.of("analysis","validation"),"combined"));
        var blank=Map.of("input",Truth.TRUE,"prepared",Truth.UNKNOWN,"analysis",Truth.UNKNOWN,"validation",Truth.UNKNOWN,"combined",Truth.UNKNOWN);
        var reused=new HashMap<>(blank);reused.put("prepared",Truth.TRUE);reused.put("validation",Truth.TRUE);
        var refs=List.of(new Evidence("prepared","fixture-prepared",1,"fixture-task-p","a".repeat(64)),
            new Evidence("validation","fixture-validated",1,"fixture-task-v","b".repeat(64)));
        return List.of(
            make("diamond","combined",blank,List.of(),actions,Outcome.FOUND,6),
            make("reuse","combined",reused,refs,actions,Outcome.FOUND,3),
            make("fallback","analysis",blank,List.of(),actions.stream().filter(x->!x.actionId().equals("analyze")).toList(),Outcome.FOUND,9),
            make("unreachable","analysis",blank,List.of(),actions.stream().filter(x->!x.actionId().startsWith("analyze")).toList(),Outcome.UNREACHABLE,0),
            make("satisfied","validation",reused,refs,actions,Outcome.ALREADY_SATISFIED,0)
        );
    }
    private static Case make(String name,String predicate,Map<String,Truth> facts,List<Evidence> refs,List<ActionSpec> actions,Outcome outcome,int cost){
        return new Case(name,new GoalSpec("goal."+predicate,"1.0.0",List.of(predicate)),new Snapshot(new ContextSnapshot("fixture-"+name,1,Map.copyOf(facts)),new EvidenceSet(refs)),actions,outcome,cost);
    }
}
