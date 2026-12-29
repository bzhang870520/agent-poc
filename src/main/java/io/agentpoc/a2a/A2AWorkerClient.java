package io.agentpoc.a2a;

import io.agentpoc.domain.Contracts.*;
import io.agentpoc.graph.GraphService;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import io.agentpoc.a2a.A2ADispatchService.*;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * Outbound A2A 1.0 HTTP+JSON slice used by an authorized synthetic Worker.
 * Registration is supplied locally by the operator, not discovered from untrusted Card URLs.
 * The Card is metadata, not authority. No network retries, streaming or full conformance claim.
 */
public final class A2AWorkerClient {
    public record RegisteredPeer(String agentId,URI endpoint,String capabilityId,String capabilityVersion,String skillId,String cardVersion) {}
    private static final Pattern LOCAL=Pattern.compile("http://127\\.0\\.0\\.1:[1-9][0-9]{0,4}(/[A-Za-z0-9_-]+)*");
    private final ObjectMapper json;
    private final URI control;
    private final String bearer;
    private final String registration;
    private final HttpClient http=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3))
        .followRedirects(HttpClient.Redirect.NEVER).build();
    public A2AWorkerClient(ObjectMapper json,URI control,String workerToken){this(json,control,workerToken,null);}
    public A2AWorkerClient(ObjectMapper json,URI control,String workerToken,String registration){
        if(control==null||!LOCAL.matcher(control.toString()).matches()||workerToken==null||workerToken.isBlank())
            throw new IllegalArgumentException("Local control-plane endpoint and fixture worker token required");
        this.json=json;this.control=control;this.bearer="Bearer "+workerToken;this.registration=registration;
    }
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
    public Optional<Completion> advance(Lease lease,RegisteredPeer peer)throws IOException,InterruptedException{
        require(lease!=null&&lease.graphWork()!=null&&GraphService.remote(lease.capabilityId()),"Not a remote graph node");
        require(peer!=null&&peer.endpoint()!=null&&LOCAL.matcher(peer.endpoint().toString()).matches()
                &&GraphService.peer(lease.capabilityId()).equals(peer.agentId())
                &&GraphService.skill(lease.capabilityId()).equals(peer.skillId())
                &&lease.capabilityId().equals(peer.capabilityId())&&lease.capabilityVersion().equals(peer.capabilityVersion()),
                "No trusted compatible peer mapping");
        Dispatch d=journal(lease,"GET","/a2a?leaseEpoch="+lease.leaseEpoch(),null,true);
        if(d==null){
            String cardRaw=validateCard(peer);
            d=journal(lease,"POST","/a2a:begin",new Begin(lease.leaseEpoch(),peer.agentId(),peer.endpoint().toString(),
                peer.skillId(),peer.capabilityVersion(),GraphService.hash(cardRaw)),false);
        }
        require(d.peerId().equals(peer.agentId())&&d.endpoint().equals(peer.endpoint().toString())&&
            d.skillId().equals(peer.skillId())&&d.capabilityVersion().equals(peer.capabilityVersion()),"Remote binding changed");
        if(d.sendAllowed()){
            // The control transaction committed UNKNOWN before this non-retried POST.
            String raw=request(URI.create(d.endpoint()+"/message:send"),d.payloadJson());
            d=journal(lease,"POST","/a2a:observe",new Observe(lease.leaseEpoch(),d.revision(),"SEND",raw),false);
        }
        if("KNOWN".equals(d.state())){
            // Never resend. Persist identity before first GetTask; one observation per advance.
            String raw=request(URI.create(d.endpoint()+"/tasks/"+d.remoteTaskId()),null);
            d=journal(lease,"POST","/a2a:observe",new Observe(lease.leaseEpoch(),d.revision(),"GET",raw),false);
        }
        return "COMPLETED".equals(d.state())?Optional.of(d.completion(lease.leaseEpoch())):Optional.empty();
    }
    public Completion execute(Lease lease,RegisteredPeer peer)throws IOException,InterruptedException{
        return advance(lease,peer).orElseThrow(()->new IOException("Remote task not confirmed complete; do not resend"));
    }
    private Dispatch journal(Lease lease,String method,String suffix,Object body,boolean allowMissing)throws IOException,InterruptedException{
        var res=controlRequest(lease,method,suffix,body);
        if(allowMissing&&res.statusCode()==404)return null;
        require(res.statusCode()==200,"Control-plane A2A journal status "+res.statusCode());
        return json.readValue(res.body(),Dispatch.class);
    }
    public Lease recover(Lease expired)throws IOException,InterruptedException{
        var res=controlRequest(expired,"POST","/a2a:recover",new Recover(expired.leaseEpoch()));
        require(res.statusCode()==200,"Control-plane recovery status "+res.statusCode());
        return json.readValue(res.body(),Lease.class);
    }
    private HttpResponse<String> controlRequest(Lease lease,String method,String suffix,Object body)throws IOException,InterruptedException{
        var req=HttpRequest.newBuilder(URI.create(control+"/v1/executions/"+lease.attemptId()+suffix)).timeout(Duration.ofSeconds(8))
            .header("Authorization",bearer).header("Content-Type","application/json");
        if(registration!=null)req.header("X-Worker-Registration",registration);
        req.method(method,body==null?HttpRequest.BodyPublishers.noBody():HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body)));
        return http.send(req.build(),HttpResponse.BodyHandlers.ofString());
    }
    private String validateCard(RegisteredPeer peer)throws IOException,InterruptedException{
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
        return cardRaw;
    }
}
