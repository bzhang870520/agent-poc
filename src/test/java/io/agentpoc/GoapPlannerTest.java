package io.agentpoc;
import io.agentpoc.intelligence.GoapPlanner;
import io.agentpoc.intelligence.PlannerPort.*;
import org.junit.jupiter.api.Test;
import java.util.*;
import static org.assertj.core.api.Assertions.assertThat;

class GoapPlannerTest {
    private final GoapPlanner planner=new GoapPlanner();
    private GoalSpec goal(String fact){return new GoalSpec("goal","1",List.of(fact));}
    private ContextSnapshot facts(Map<String,Truth> m){return new ContextSnapshot("snapshot",1,m);}
    private ActionSpec action(String id,int cost,List<String> pre,String effect){return new ActionSpec(id,"1","cap."+id,"1",pre,List.of(effect),cost);}
    @Test void minimizesCostOverDifferentLengthPathsAndIsDeterministic(){
        var steps=List.of(action("direct",9,List.of("input"),"goal"),action("prepare",2,List.of("input"),"prepared"),action("finish",2,List.of("prepared"),"goal"));
        var p=planner.propose(goal("goal"),facts(Map.of("input",Truth.TRUE,"prepared",Truth.UNKNOWN)),steps);
        assertThat(p.outcome()).isEqualTo(Outcome.FOUND);assertThat(p.totalCost()).isEqualTo(4);
        assertThat(p.proposedSteps().stream().map(ActionSpec::actionId)).containsExactly("prepare","finish");
        var shuffled=new ArrayList<>(steps);Collections.reverse(shuffled);
        assertThat(planner.propose(goal("goal"),facts(Map.of("input",Truth.TRUE,"prepared",Truth.UNKNOWN)),shuffled)).isEqualTo(p);
    }
    @Test void unknownAndFalseAreNotTrueAndSatisfiedGoalDoesNotExecute(){
        var step=action("finish",1,List.of("condition"),"goal");
        for(var state:List.of(Truth.FALSE,Truth.UNKNOWN)){
            var p=planner.propose(goal("goal"),facts(Map.of("condition",state)),List.of(step));
            assertThat(p.outcome()).isEqualTo(Outcome.UNREACHABLE);assertThat(p.proposedSteps()).isEmpty();
        }
        var satisfied=planner.propose(goal("goal"),facts(Map.of("goal",Truth.TRUE)),List.of(step));
        assertThat(satisfied.outcome()).isEqualTo(Outcome.ALREADY_SATISFIED);assertThat(satisfied.proposedSteps()).isEmpty();
    }
    @Test void boundsAndActionValidation(){
        var candidates=new ArrayList<ActionSpec>();
        for(int i=0;i<33;i++)candidates.add(action("a"+i,1,List.of(),"p"+i));
        assertThat(planner.propose(goal("goal"),facts(Map.of()),candidates).outcome()).isEqualTo(Outcome.SEARCH_LIMIT);
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,()->planner.propose(goal("goal"),facts(Map.of()),List.of(action("bad",0,List.of(),"goal"))));
    }

    @Test void localPlanningLatencySampleIsNotAnLlmOrEndToEndBenchmark(){
        var steps=List.of(action("prepare",1,List.of("input"),"prepared"),
            action("analyze",2,List.of("prepared"),"analysis"),action("analyze-local",8,List.of("prepared"),"analysis"),
            action("validate",2,List.of("prepared"),"validation"),action("combine",1,List.of("analysis","validation"),"combined"));
        var g=goal("combined");var snapshot=facts(Map.of("input",Truth.TRUE,"prepared",Truth.UNKNOWN,
            "analysis",Truth.UNKNOWN,"validation",Truth.UNKNOWN,"combined",Truth.UNKNOWN));
        for(int i=0;i<500;i++)planner.propose(g,snapshot,steps);
        long[] times=new long[2000];PlanProposal latest=null;
        for(int i=0;i<times.length;i++){
            long start=System.nanoTime();latest=planner.propose(g,snapshot,steps);times[i]=System.nanoTime()-start;
        }
        Arrays.sort(times);
        assertThat(latest.outcome()).isEqualTo(Outcome.FOUND);assertThat(latest.totalCost()).isEqualTo(6);
        assertThat(latest.proposedSteps()).hasSize(4);
        // Non-gating observational timing; no assertion on performance or analogy to real LLM.
        System.out.printf(Locale.ROOT,"GOAP-CPU-SAMPLE warmup=500 samples=%d p50_us=%.2f p95_us=%.2f expanded=%d%n",
            times.length,times[times.length/2]/1000.0,times[(int)Math.ceil(times.length*.95)-1]/1000.0,latest.expandedStates());
    }
}
