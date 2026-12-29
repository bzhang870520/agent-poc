package io.agentpoc.intelligence;

import io.agentpoc.domain.Failure;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;

/** Model proposes only action identifiers, never credentials, tools, execution, authorization or a real business record.
 * Live calls are opt-in, fixed official endpoint, one request per proposal, bounded per process; no automatic retries.
 */
@Component
public class OpenAiPlanner implements PlannerPort {
    public static final int MAX_CALLS=6, MAX_OUTPUT_TOKENS=1024;
    private static final URI ENDPOINT=URI.create("https://api.openai.com/v1/responses");
    @FunctionalInterface public interface Transport { String send(String body) throws IOException,InterruptedException; }
    private final ObjectMapper json;
    private final String model;
    private final String reasoningEffort;
    private final Transport transport;
    private final AtomicInteger used=new AtomicInteger();
    @Autowired
    public OpenAiPlanner(ObjectMapper json,@Value("${poc.openai.enabled:false}") boolean enabled,
                        @Value("${poc.openai.model:}") String model,@Value("${poc.openai.api-key:}") String key,
                        @Value("${poc.openai.reasoning-effort:}") String reasoningEffort){
        this(json,model,enabled&&!key.isBlank()&&!model.isBlank()?liveTransport(key,json):null,reasoningEffort);
    }
    // Explicit injection for loopback test transport; production transport cannot be configured to a different host.
    public OpenAiPlanner(ObjectMapper json,String model,Transport transport){this(json,model,transport,"");}
    public OpenAiPlanner(ObjectMapper json,String model,Transport transport,String reasoningEffort){
        this.json=json;this.model=model;this.transport=transport;this.reasoningEffort=Objects.toString(reasoningEffort,"");
        if(!Set.of("","none","low","medium","high","xhigh","max").contains(this.reasoningEffort))throw new IllegalArgumentException("Invalid requested reasoning effort");
    }
    public static OpenAiPlanner fromEnvironment(ObjectMapper mapper){
        String model=Objects.toString(System.getenv("POC_OPENAI_MODEL"),"");
        String key=Objects.toString(System.getenv("POC_OPENAI_API_KEY"),"");
        boolean enabled="true".equalsIgnoreCase(System.getenv("POC_OPENAI_ENABLE_LIVE"));
        return new OpenAiPlanner(mapper,enabled,model,key,Objects.toString(System.getenv("POC_OPENAI_REASONING_EFFORT"),""));
    }
    private static final class ApiStatusException extends IOException{
        private final int status;private final String reason;ApiStatusException(int status,String reason){super("Model API rejected request");this.status=status;this.reason=reason;}
    }
    private static Transport liveTransport(String key,ObjectMapper json){
        final String credential=key.strip();
        if(!validKeyShape(credential))throw new Failure(400,"MODEL_KEY_FORMAT_INVALID","Entered credential does not have API key format; copy the full secret again");

        final HttpClient client=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).followRedirects(HttpClient.Redirect.NEVER).build();
        return body->{
            HttpRequest request=HttpRequest.newBuilder(ENDPOINT).timeout(Duration.ofSeconds(75))
                .header("Authorization","Bearer "+credential).header("Content-Type","application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body)).build();
            var response=client.send(request,HttpResponse.BodyHandlers.ofString());
            if(response.statusCode()!=200)throw new ApiStatusException(response.statusCode(),classifyApiFailure(response.body(),json));
            return response.body();
        };
    }
    @Override public String kind(){return "OPENAI_DIRECT";}
    @Override public PlanProposal propose(GoalSpec goal,ContextSnapshot context,List<ActionSpec> candidates){return run(goal,context,candidates).proposal();}
    @Override public PlannerRun run(GoalSpec goal,ContextSnapshot context,List<ActionSpec> candidates){
        if(transport==null||model==null||model.isBlank())throw new Failure(503,"MODEL_NOT_CONFIGURED","Live model is not enabled or credentials/model are missing");
        if(candidates.size()>32||context.facts().size()>32||goal.desiredPredicates().size()>32)
            throw Failure.bad("Planning request exceeds fixture limits");
        var byId=new TreeMap<String,ActionSpec>();
        for(var a:candidates){
            if(a==null||a.actionId()==null||a.cost()<1||a.cost()>10000||byId.putIfAbsent(a.actionId(),a)!=null)
                throw Failure.bad("Invalid action catalog");
        }
        // Only synthetic predicate names and registered ActionSpec definitions. No artifact contents, IDs or tenant/person data.
        String payload=json.writeValueAsString(Map.of("desiredPredicates",goal.desiredPredicates(),
            "facts",new TreeMap<>(context.facts()),"candidates",List.copyOf(byId.values())));
        if(payload.length()>12000)throw Failure.bad("Planning prompt exceeds fixture limit");
        int call=used.incrementAndGet();
        if(call>MAX_CALLS)throw new Failure(429,"MODEL_CALL_LIMIT","Fixture per-process model call limit reached");
        Map<String,Object> schema=Map.of("type","object","additionalProperties",false,
            "required",List.of("outcome","actionIds"),"properties",Map.of(
                "outcome",Map.of("type","string","enum",List.of("FOUND","ALREADY_SATISFIED","UNREACHABLE")),
                "actionIds",Map.of("type","array","items",Map.of("type","string"))));
        Map<String,Object> requestBody=new HashMap<>(Map.of("model",model,"store",false,"max_output_tokens",MAX_OUTPUT_TOKENS,
            "instructions","Return only a JSON planning proposal for this finite positive-predicate fixture. Minimize total candidate action cost. TRUE is the only initially satisfied value; FALSE and UNKNOWN cannot satisfy a precondition. Effects are speculative positive facts. Choose only listed action IDs, in valid dependency order, no repeats or unrelated steps. If desired predicates already true return ALREADY_SATISFIED and empty actionIds; if no path return UNREACHABLE and empty actionIds. Do not execute anything.",
            "input",payload,"text",Map.of("format",Map.of("type","json_schema","name","plan_proposal","strict",true,"schema",schema))));
        if(!reasoningEffort.isBlank())requestBody.put("reasoning",Map.of("effort",reasoningEffort));
        String body=json.writeValueAsString(requestBody);
        long start=System.nanoTime();
        try{
            String raw=transport.send(body);
            if(raw==null||raw.length()>65536)throw rejected();
            JsonNode response=json.readTree(raw);
            if(!"completed".equals(response.path("status").asText()))throw rejected();
            String output=null;
            for(JsonNode item:response.path("output")){
                String type=item.path("type").asText();
                if("reasoning".equals(type))continue;
                if(!"message".equals(type)||!"assistant".equals(item.path("role").asText()))throw rejected();
                for(JsonNode part:item.path("content")){
                    if(!"output_text".equals(part.path("type").asText())||!part.path("text").isString()||output!=null)throw rejected();
                    output=part.path("text").asText();
                }
            }
            if(output==null||output.length()>10000)throw rejected();
            JsonNode proposal=json.readTree(output);
            if(!proposal.isObject()||proposal.size()!=2||!proposal.path("outcome").isString()||!proposal.path("actionIds").isArray()
                ||proposal.path("actionIds").size()>32)throw rejected();
            Outcome outcome=switch(proposal.path("outcome").asText()){
                case "FOUND"->Outcome.FOUND;case "ALREADY_SATISFIED"->Outcome.ALREADY_SATISFIED;case "UNREACHABLE"->Outcome.UNREACHABLE;
                default->throw rejected();
            };
            List<ActionSpec> steps=new ArrayList<>();Set<String> seen=new HashSet<>();
            for(JsonNode id:proposal.path("actionIds")){
                if(!id.isString()||!seen.add(id.asText())||!byId.containsKey(id.asText()))throw rejected();
                steps.add(byId.get(id.asText()));
            }
            if((outcome==Outcome.FOUND)!=(!steps.isEmpty()))throw rejected();
            int cost=steps.stream().mapToInt(ActionSpec::cost).sum();
            var p=new PlanProposal(goal.goalId(),goal.version(),context.snapshotId(),context.revision(),outcome,List.copyOf(steps),cost,null);
            JsonNode usage=response.path("usage");String actualModel=response.path("model").asText("");
            var metrics=new PlannerMetrics((System.nanoTime()-start)/1000,1,token(usage.path("input_tokens")),token(usage.path("output_tokens")),
                actualModel.isBlank()?null:actualModel,reasoningEffort.isBlank()?null:reasoningEffort,
                response.path("reasoning").path("effort").isString()?response.path("reasoning").path("effort").asText():null);
            // Control-plane compiler separately verifies the actual ordered steps, preconditions and artifacts.
            return new PlannerRun(p,metrics);
        }catch(Failure e){throw e;}catch(InterruptedException e){Thread.currentThread().interrupt();throw new Failure(502,"MODEL_CALL_INTERRUPTED","Model call interrupted");}
        catch(ApiStatusException e){throw new Failure(502,"MODEL_API_HTTP_"+e.status+"_"+e.reason,"Model API returned HTTP "+e.status);}
        catch(IOException | RuntimeException e){throw new Failure(502,"MODEL_RESPONSE_REJECTED","Model call or structured response rejected");}
    }
    /** Local shape check only, never reads, prints or fingerprints a credential. */
    public static boolean validKeyShape(String key){return key!=null&&key.strip().matches("sk-[A-Za-z0-9_-]{20,}");}
    /** Allowlisted categories only. Never logs or returns raw provider error text, code or headers. */
    public static String classifyApiFailure(String body,ObjectMapper json){
        if(body==null||body.length()>65536)return "UNCLASSIFIED";
        try{
            JsonNode e=json.readTree(body).path("error");
            String code=e.path("code").asText("");String type=e.path("type").asText("");
            String msg=e.path("message").asText("").toLowerCase(Locale.ROOT);
            if(Set.of("invalid_api_key","incorrect_api_key","invalid_authentication").contains(code)
                ||msg.contains("incorrect api key")||msg.contains("invalid api key"))return "INVALID_KEY";
            if(Set.of("insufficient_permissions","missing_scope","permission_denied").contains(code)
                ||msg.contains("missing scopes")||msg.contains("insufficient permissions")||msg.contains("does not have the required permissions"))return "MISSING_PERMISSION";
            if(Set.of("ip_not_authorized","ip_not_allowed").contains(code)||msg.contains("ip allowlist")||msg.contains("ip not authorized"))return "IP_RESTRICTED";
            if(Set.of("invalid_organization","organization_mismatch","organization_not_found","invalid_project").contains(code)
                ||msg.contains("must be a member of an organization"))return "ORG_OR_PROJECT";
            if(Set.of("api_key_spend_limit_exceeded","insufficient_quota","credit_balance_exhausted","organization_usage_limit_exceeded").contains(code)
                ||"insufficient_quota".equals(type))return "QUOTA_OR_CREDIT";
            if(Set.of("model_not_found","model_access_denied").contains(code))return "MODEL_ACCESS";
            if("rate_limit_exceeded".equals(code))return "RATE_LIMIT";
            return "UNCLASSIFIED";
        }catch(RuntimeException e){return "UNCLASSIFIED";}
    }
    public static boolean stopAfterUpstreamFailure(String code){
        return code!=null&&(code.startsWith("MODEL_API_HTTP_")||code.equals("MODEL_KEY_FORMAT_INVALID")
            ||code.equals("MODEL_NOT_CONFIGURED")||code.equals("MODEL_CALL_LIMIT")||code.equals("MODEL_CALL_INTERRUPTED"));
    }
    private static Integer token(JsonNode n){return n.isIntegralNumber()&&n.canConvertToInt()&&n.asInt()>=0?n.asInt():null;}
    private static Failure rejected(){return new Failure(502,"MODEL_RESPONSE_REJECTED","Model structured proposal rejected");}
}
