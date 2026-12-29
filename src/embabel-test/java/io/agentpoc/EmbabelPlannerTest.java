package io.agentpoc;

import io.agentpoc.intelligence.EmbabelPlanner;
import io.agentpoc.intelligence.GoapPlanner;
import io.agentpoc.intelligence.PlanGraphCompiler;
import io.agentpoc.intelligence.PlannerPort.*;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;

class EmbabelPlannerTest {
    @Test void realEmbabelBinaryMatchesFixtureOptimalRoutesAndDoesNotExecute(){
        var embabel=new EmbabelPlanner();var baseline=new GoapPlanner();var compiler=new PlanGraphCompiler();
        for(var fixture:PlannerComparisonCases.cases()){
            var pure=baseline.run(fixture.goal(),fixture.snapshot().context(),fixture.candidates());
            var real=embabel.run(fixture.goal(),fixture.snapshot().context(),fixture.candidates());
            assertThat(pure.proposal().outcome()).as(fixture.name()).isEqualTo(fixture.expected());
            if(fixture.expected()==Outcome.UNREACHABLE)assertThat(real.proposal().outcome()).isEqualTo(Outcome.NO_PLAN);
            else {
                assertThat(real.proposal().outcome()).as(fixture.name()).isEqualTo(fixture.expected());
                assertThat(real.proposal().totalCost()).as(fixture.name()).isEqualTo(fixture.cost());
                if(real.proposal().outcome()==Outcome.FOUND)
                    compiler.compile("compare",fixture.goal(),fixture.snapshot(),fixture.candidates(),real.proposal());
            }
            assertThat(real.metrics().modelCalls()).isZero();
            assertThat(real.proposal().expandedStates()).isNull();
            System.out.printf("EMBABEL-COMPARE %s bounded=%s/%d embabel=%s/%d%n",fixture.name(),
                pure.proposal().outcome(),pure.proposal().totalCost(),real.proposal().outcome(),real.proposal().totalCost());
        }
    }
}
