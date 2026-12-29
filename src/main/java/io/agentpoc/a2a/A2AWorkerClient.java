package io.agentpoc.a2a;

import io.agentpoc.domain.Contracts.*;
import io.agentpoc.graph.GraphService;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.util.Map;
import java.util.List;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Outbound A2A 1.0 HTTP+JSON slice used by an authorized synthetic Worker.
 * Registration is supplied locally by the operator, not discovered from untrusted Card URLs.
 * The Card is metadata, not authority. No network retries, streaming or full conformance claim.
 */
public final class A2AWorkerClient {
    public record RegisteredPeer(String agentId,URI endpoint,String capabilityId,String capabilityVersion,String skillId,String cardVersion) {}
    private static final Pattern LOCAL=Pattern.compile("http://127\\.0\\.0\\.1:[1-9][0-9]{0,4}(/[A-Za-z0-9_-]+)*");
    private static final Pattern ID=Pattern.compile("[A-Za-z0-9._:-]{1,128}");
    private final ObjectMapper json;
    private final HttpClient http=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3))
        .followRedirects(HttpClient.Redirect.NEVER).build();
    public A2AWorkerClient(ObjectMapper json){this.json=json;}
    private static void require(boolean condition,String message) throws IOException {if(!condition)throw new IOException(message);}
    private static String value(JsonNode n,String key){return n.path(key).asText("");}
    private static boolean includes(JsonNode arr,String v){for(JsonNode x:arr)if(x.isString()&&x.asText().equals(v))return true;return false;}
    private String request(URI uri,String body)throws IOException,InterruptedException{
        var req=HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(8))
            .header("Accept","application/json, application/a2a+json").header("A2A-Version","1.0");
        if(body==null)req.GET();else req.header("Content-Type","application/json").POST(HttpRequest.BodyPublishers.ofString(body));
        var response=http.send(req.build(),HttpResponse.BodyHandlers.ofString());
        require(response.statusCode()==200,"A2A HTTP status "+response.statusCode());
        require(response.body().length()<=65536,"A2A fixture response exceeds limit");
        return response.body();
    }
    public Completion execute(Lease lease,RegisteredPeer peer)throws IOException,InterruptedException{
        require(lease!=null&&lease.graphWork()!=null&&GraphService.remote(lease.capabilityId()),"Not a remote graph node");
        require(peer!=null&&peer.endpoint()!=null&&LOCAL.matcher(peer.endpoint().toString()).matches()
                &&GraphService.peer(lease.capabilityId()).equals(peer.agentId())
                &&GraphService.skill(lease.capabilityId()).equals(peer.skillId())
                &&lease.capabilityId().equals(peer.capabilityId())&&lease.capabilityVersion().equals(peer.capabilityVersion()),
                "No trusted compatible peer mapping");
        // Discovery is at the trusted origin; interface must exactly match the pre-registered endpoint.
        URI discovery=peer.endpoint().resolve("/.well-known/agent-card.json");
        String cardRaw=request(discovery,null);
        JsonNode card=json.readTree(cardRaw);
        require(peer.cardVersion().equals(value(card,"version")),"Card version mismatch");
        boolean iface=false;
        for(JsonNode i:card.path("supportedInterfaces"))
            if(value(i,"url").equals(peer.endpoint().toString())&&value(i,"protocolBinding").equals("HTTP+JSON")
                &&value(i,"protocolVersion").equals("1.0"))iface=true;
        require(iface,"No matching A2A 1.0 HTTP+JSON interface");
        boolean skill=false;
        for(JsonNode sk:card.path("skills"))
            if(peer.skillId().equals(value(sk,"id"))&&includes(sk.path("inputModes"),"text/plain")
                &&includes(sk.path("outputModes"),"text/plain"))skill=true;
        require(skill,"No compatible AgentCard Skill/media mapping");
        require(lease.graphWork().inputs().size()==1 && lease.graphWork().inputs().getFirst().name().equals("prepared"),
                "Typed fixture input is missing");
        String messageId=UUID.randomUUID().toString();
        String payload=json.writeValueAsString(Map.of("message",Map.of("messageId",messageId,"role","ROLE_USER",
                "parts",List.of(Map.of("text",lease.graphWork().inputs().getFirst().contents()))),
                "configuration",Map.of("acceptedOutputModes",List.of("text/plain"))));
        JsonNode envelope=json.readTree(request(URI.create(peer.endpoint()+"/message:send"),payload));
        require(envelope.hasNonNull("task") ^ envelope.hasNonNull("message"),"SendMessage must return one Task or Message");
        String result,remoteTask=null,context=null,kind;
        if(envelope.hasNonNull("message")){
            JsonNode message=envelope.path("message");
            require("ROLE_AGENT".equals(value(message,"role"))&&ID.matcher(value(message,"messageId")).matches(),"Invalid agent Message");
            context=value(message,"contextId");if(context.isEmpty())context=null;
            require(context==null||ID.matcher(context).matches(),"Invalid context");
            require(!message.hasNonNull("taskId"),"Direct Message must not bind an unexpected Task in this slice");
            result=textPart(message.path("parts"));kind="MESSAGE";
        } else {
            JsonNode task=envelope.path("task");
            remoteTask=value(task,"id");context=value(task,"contextId");
            require(ID.matcher(remoteTask).matches()&&ID.matcher(context).matches(),"Missing remote Task identity");
            if("TASK_STATE_WORKING".equals(value(task.path("status"),"state")) ||
                    "TASK_STATE_SUBMITTED".equals(value(task.path("status"),"state"))){
                // No repeat Send. A bounded observation retrieves the same remote Task.
                task=json.readTree(request(URI.create(peer.endpoint()+"/tasks/"+remoteTask),null));
                require(remoteTask.equals(value(task,"id"))&&context.equals(value(task,"contextId")),"Remote Task identity changed");
            }
            require("TASK_STATE_COMPLETED".equals(value(task.path("status"),"state")),"Remote result not terminal-completed");
            JsonNode artifacts=task.path("artifacts");
            require(artifacts.isArray()&&artifacts.size()==1&&ID.matcher(value(artifacts.get(0),"artifactId")).matches(),"Expected one artifact");
            result=textPart(artifacts.get(0).path("parts"));kind="TASK";
        }
        require(GraphService.expected(lease.capabilityId(),lease.inputArtifactRef(),lease.graphWork()).equals(result),
                "Remote result mismatch with registered typed fixture contract");
        return new Completion("a2a-"+messageId,lease.leaseEpoch(),1,result,
            new A2AReceipt(peer.agentId(),peer.endpoint().toString(),peer.skillId(),GraphService.hash(cardRaw),messageId,remoteTask,context,kind));
    }
    private static String textPart(JsonNode parts)throws IOException{
        require(parts.isArray()&&parts.size()==1&&parts.get(0).path("text").isString(),"Expected one text Part");
        String result=parts.get(0).path("text").asText();require(result.length()<=512,"Fixture result too large");return result;
    }
}
