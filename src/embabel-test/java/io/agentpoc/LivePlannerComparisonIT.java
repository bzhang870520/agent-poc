package io.agentpoc;

import io.agentpoc.domain.Failure;
import io.agentpoc.intelligence.*;
import io.agentpoc.intelligence.PlannerPort.*;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import java.util.*;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Explicit-only paid smoke comparison. Surefire defaults do not run *IT.
 * Uses synthetic facts and known action catalog only. Never executes graph or writes business data.
 */
class LivePlannerComparisonIT {
    @Test void fiveFixedCasesCompareThreePlanners(){
        assertTrue("true".equalsIgnoreCase(System.getenv("POC_OPENAI_ENABLE_LIVE")),"Live model must be explicitly enabled");
        assertTrue(System.getenv("POC_OPENAI_API_KEY")!=null&&!System.getenv("POC_OPENAI_API_KEY").isBlank(),"Dedicated test credential missing");
        assertTrue(System.getenv("POC_OPENAI_MODEL")!=null&&!System.getenv("POC_OPENAI_MODEL").isBlank(),"Choose an accessible model");
        var planners=List.<PlannerPort>of(new GoapPlanner(),new EmbabelPlanner(),OpenAiPlanner.fromEnvironment(new ObjectMapper()));
        var compiler=new PlanGraphCompiler();int liveValid=0,liveExecutableReferenceMatches=0,liveCalls=0;String liveStop=null;
        for(var c:PlannerComparisonCases.cases()){
            for(var planner:planners){
                boolean live="OPENAI_DIRECT".equals(planner.kind());
                if(live&&liveStop!=null){
                    System.out.printf("M5-RESULT case=%s planner=%s not_attempted=%s%n",c.name(),planner.kind(),liveStop);
                    continue;
                }
                if(live)liveCalls++;
                try{
                    var run=planner.run(c.goal(),c.snapshot().context(),c.candidates());
                    var proposal=run.proposal();boolean valid;
                    if(proposal.outcome()==Outcome.FOUND){
                        compiler.compile("comparison",c.goal(),c.snapshot(),c.candidates(),proposal);
                        valid=c.expected()==Outcome.FOUND;
                    }else{
                        valid=proposal.outcome()==c.expected() ||
                              (c.expected()==Outcome.UNREACHABLE && proposal.outcome()==Outcome.NO_PLAN);
                    }
                    boolean optimal=valid&&proposal.totalCost()==c.cost();
                    if(live&&valid)liveValid++;if(live&&optimal&&c.expected()==Outcome.FOUND)liveExecutableReferenceMatches++;
                    var m=run.metrics();
                    System.out.printf("M5-RESULT case=%s planner=%s outcome=%s cost=%d steps=%d valid=%s optimal=%s duration_us=%d model_calls=%d input_tokens=%s output_tokens=%s model=%s requested_effort=%s reported_effort=%s%n",
                        c.name(),planner.kind(),proposal.outcome(),proposal.totalCost(),proposal.proposedSteps().size(),valid,optimal,m.durationMicros(),
                        m.modelCalls(),m.inputTokens(),m.outputTokens(),m.model(),m.requestedReasoningEffort(),m.reportedReasoningEffort());
                }catch(Failure e){
                    System.out.printf("M5-RESULT case=%s planner=%s rejected=%s%n",c.name(),planner.kind(),e.code());
                    if(live&&OpenAiPlanner.stopAfterUpstreamFailure(e.code()))liveStop=e.code();
                }catch(RuntimeException e){
                    // Do not print response body, message, credential or stack in comparison result.
                    System.out.printf("M5-RESULT case=%s planner=%s rejected=ADAPTER_ERROR%n",c.name(),planner.kind());
                }
            }
        }
        System.out.printf("M5-LIVE-SUMMARY attempted=%d valid=%d executable_reference_matches=%d/3 stopped=%s%n",liveCalls,liveValid,liveExecutableReferenceMatches,liveStop);
        assertTrue(liveValid==PlannerComparisonCases.cases().size(),"One or more live proposals were rejected or incorrect; inspect comparison summary");
    }
}
