package io.agentpoc;

import io.agentpoc.domain.Failure;
import io.agentpoc.intelligence.OpenAiPlanner;
import io.agentpoc.intelligence.PlanGraphCompiler;
import io.agentpoc.intelligence.PlannerPort.*;
import tools.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

class OpenAiPlannerTest {
    static String response(ObjectMapper json,String outcome,List<String> ids){
        String proposal=json.writeValueAsString(Map.of("outcome",outcome,"actionIds",ids));
        return json.writeValueAsString(Map.of("status","completed","model","fixture-model-version","usage",Map.of("input_tokens",123,"output_tokens",17),
            "output",List.of(Map.of("type","reasoning"),Map.of("type","message","role","assistant","content",List.of(Map.of("type","output_text","text",proposal))))));
    }
    private final ObjectMapper json=new ObjectMapper();
    private final PlannerComparisonCases.Case diamond=PlannerComparisonCases.cases().getFirst();
    @Test void structuredResponseMapsOnlyRegisteredActionsAndRecordsReportedTokens(){
        var calls=new AtomicInteger();
        var planner=new OpenAiPlanner(json,"fixture-model",body->{
            calls.incrementAndGet();var r=json.readTree(body);
            assertThat(r.path("model").asText()).isEqualTo("fixture-model");
            assertThat(r.path("store").asBoolean()).isFalse();
            assertThat(r.path("max_output_tokens").asInt()).isEqualTo(OpenAiPlanner.MAX_OUTPUT_TOKENS);
            assertThat(r.path("text").path("format").path("strict").asBoolean()).isTrue();
            assertThat(r.path("reasoning").path("effort").asText()).isEqualTo("low");
            assertThat(r.has("tools")).isFalse();assertThat(r.path("input").asText()).doesNotContain("artifactId","tenantId","callerId","snapshotId");
            return response(json,"FOUND",List.of("prepare","analyze","validate","combine"));
        },"low");
        PlannerRun run=planner.run(diamond.goal(),diamond.snapshot().context(),diamond.candidates());
        assertThat(calls).hasValue(1);assertThat(run.metrics().modelCalls()).isEqualTo(1);
        assertThat(run.metrics().inputTokens()).isEqualTo(123);assertThat(run.metrics().outputTokens()).isEqualTo(17);
        assertThat(run.metrics().requestedReasoningEffort()).isEqualTo("low");
        assertThat(run.metrics().reportedReasoningEffort()).isNull();
        assertThat(run.metrics().model()).isEqualTo("fixture-model-version");assertThat(run.proposal().expandedStates()).isNull();
        assertThat(new PlanGraphCompiler().compile("test",diamond.goal(),diamond.snapshot(),diamond.candidates(),run.proposal()).nodes()).hasSize(4);
    }
    @Test void unknownActionRefusalIncompleteAndNonConfiguredFailClosed(){
        var bad=new OpenAiPlanner(json,"fixture-model",body->response(json,"FOUND",List.of("cap.fixture-update")));
        assertThat(assertThrows(Failure.class,()->bad.run(diamond.goal(),diamond.snapshot().context(),diamond.candidates())).code()).isEqualTo("MODEL_RESPONSE_REJECTED");
        var incomplete=new OpenAiPlanner(json,"fixture-model",body->"{\"status\":\"incomplete\"}");
        assertThat(assertThrows(Failure.class,()->incomplete.run(diamond.goal(),diamond.snapshot().context(),diamond.candidates())).code()).isEqualTo("MODEL_RESPONSE_REJECTED");
        var disabled=new OpenAiPlanner(json,"fixture-model",(OpenAiPlanner.Transport)null);
        assertThat(assertThrows(Failure.class,()->disabled.run(diamond.goal(),diamond.snapshot().context(),diamond.candidates())).status()).isEqualTo(503);
        String refusal=json.writeValueAsString(Map.of("status","completed","output",List.of(Map.of("type","message","role","assistant","content",List.of(Map.of("type","refusal","refusal","fixture"))))));
        var declined=new OpenAiPlanner(json,"fixture-model",body->refusal);
        assertThat(assertThrows(Failure.class,()->declined.propose(diamond.goal(),diamond.snapshot().context(),diamond.candidates())).code()).isEqualTo("MODEL_RESPONSE_REJECTED");
    }
    @Test void boundedCallsAndKnownButInfeasiblePlanIsRejectedByIndependentCompiler(){
        AtomicInteger actual=new AtomicInteger();
        var p=new OpenAiPlanner(json,"fixture-model",body->{actual.incrementAndGet();return response(json,"FOUND",List.of("combine"));});
        for(int i=0;i<OpenAiPlanner.MAX_CALLS;i++){
            var run=p.run(diamond.goal(),diamond.snapshot().context(),diamond.candidates());
            assertThat(assertThrows(Failure.class,()->new PlanGraphCompiler().compile("test",diamond.goal(),diamond.snapshot(),diamond.candidates(),run.proposal())).status()).isEqualTo(422);
        }
        assertThat(assertThrows(Failure.class,()->p.run(diamond.goal(),diamond.snapshot().context(),diamond.candidates())).status()).isEqualTo(429);
        assertThat(actual).hasValue(OpenAiPlanner.MAX_CALLS);
    }

    @Test void failureCategoriesAreAllowlistedAndAuthRejectionStopsRemainingLiveCases(){
        assertThat(OpenAiPlanner.classifyApiFailure(json.writeValueAsString(Map.of("error",Map.of("code","invalid_api_key","message","fake secret should not be echoed"))),json)).isEqualTo("INVALID_KEY");
        assertThat(OpenAiPlanner.classifyApiFailure(json.writeValueAsString(Map.of("error",Map.of("message","Missing scopes: api.responses.write"))),json)).isEqualTo("MISSING_PERMISSION");
        assertThat(OpenAiPlanner.classifyApiFailure(json.writeValueAsString(Map.of("error",Map.of("code","arbitrary untrusted text"))),json)).isEqualTo("UNCLASSIFIED");
        assertThat(OpenAiPlanner.stopAfterUpstreamFailure("MODEL_API_HTTP_401_INVALID_KEY")).isTrue();
        assertThat(OpenAiPlanner.stopAfterUpstreamFailure("MODEL_API_HTTP_429_QUOTA_OR_CREDIT")).isTrue();
        assertThat(OpenAiPlanner.stopAfterUpstreamFailure("INVALID_PLAN_PROPOSAL")).isFalse();
        assertThat(OpenAiPlanner.validKeyShape("not a key")).isFalse();
        assertThat(OpenAiPlanner.validKeyShape(" sk-"+"a".repeat(24)+" ")).isTrue();
    }
}
