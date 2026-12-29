package io.agentpoc.http;

import io.agentpoc.domain.Contracts.Principal;
import io.agentpoc.domain.Contracts.PrincipalType;
import io.agentpoc.domain.Failure;
import io.agentpoc.gateway.AgentMessageGateway;
import io.agentpoc.gateway.AgentMessageGateway.Snapshot;
import io.agentpoc.identity.FixtureIdentity;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import tools.jackson.databind.JsonNode;

import java.io.IOException;
import java.util.*;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicBoolean;

/** A2A 1.0 HTTP+JSON subset. The transport never owns Task or delivery lifecycle. */
@RestController
public class A2AInboundController {
    private final FixtureIdentity identity;
    private final AgentMessageGateway gateway;
    private final Semaphore streams=new Semaphore(16);
    public A2AInboundController(FixtureIdentity identity,AgentMessageGateway gateway){this.identity=identity;this.gateway=gateway;}
    private static Failure unsupported(String message){return new Failure(400,"UNSUPPORTED_OPERATION",message);}
    private Principal actor(HttpServletRequest request){
        String header=request.getHeader("A2A-Version"),parameter=request.getParameter("A2A-Version");
        if(header!=null&&parameter!=null&&!header.equals(parameter))throw Failure.bad("Conflicting A2A versions");
        String version=header==null?parameter:header;
        if(!"1.0".equals(version))throw new Failure(400,"VERSION_NOT_SUPPORTED","Only A2A 1.0 is supported");
        if(request.getHeader("A2A-Extensions")!=null&&!request.getHeader("A2A-Extensions").isBlank())
            throw unsupported("No extensions supported in this fixture");
        return identity.authenticate(request.getHeader("Authorization"),PrincipalType.AGENT);
    }
    private static Map<String,Object> skill(String id,String name,String description,String example){
        return Map.of("id",id,"name",name,"description",description,"tags",List.of("fixture","read-only"),
            "examples",List.of(example),"inputModes",List.of("text/plain"),"outputModes",List.of("text/plain"));
    }
    @GetMapping(value="/.well-known/agent-card.json",produces=MediaType.APPLICATION_JSON_VALUE)
    public Map<String,Object> card(HttpServletRequest request){
        // Do not reflect an untrusted Host/Forwarded header; server is loopback-only.
        return Map.of("name","Agent PoC organization fixture","description","Synthetic artifact validation and diamond task graph",
            "version","0.8.0","supportedInterfaces",List.of(Map.of("url","http://127.0.0.1:"+request.getLocalPort(),
                "protocolBinding","HTTP+JSON","protocolVersion","1.0")),
            "capabilities",Map.of("streaming",true,"pushNotifications",false,"extendedAgentCard",false),
            "securitySchemes",Map.of("fixtureBearer",Map.of("httpAuthSecurityScheme",Map.of("scheme","Bearer"))),
            "securityRequirements",List.of(Map.of("schemes",Map.of("fixtureBearer",Map.of("list",List.of())))),
            "defaultInputModes",List.of("text/plain"),"defaultOutputModes",List.of("text/plain"),
            "skills",List.of(skill(AgentMessageGateway.VALIDATE,"Validate artifact","Validate a synthetic artifact reference","artifact://sample@v1"),
                skill(AgentMessageGateway.GRAPH,"Analyze and validate","Run a synthetic diamond graph; prefix graph ","graph artifact://sample@v1")));
    }
    private record Input(String messageId,String text,boolean immediate,int historyLength) {}
    private static boolean nonempty(JsonNode n){return !n.isMissingNode()&&!n.isNull()&&(!(n.isArray()||n.isObject())||n.size()>0);}
    private static int history(Integer n){if(n!=null&&n<0)throw Failure.bad("historyLength must be nonnegative");return n==null?1:Math.min(n,1);}
    private Input input(Principal caller,JsonNode body){
        if(body==null||!body.isObject())throw Failure.bad("Message request required");
        var m=body.path("message");
        if(!m.isObject()||!m.path("messageId").isString()||!"ROLE_USER".equals(m.path("role").asText()))
            throw Failure.bad("ROLE_USER messageId required");
        if(nonempty(m.path("taskId"))){
            if(!m.path("taskId").isString())throw Failure.bad("Invalid taskId");
            Snapshot target=gateway.get(caller,m.path("taskId").asText()); // visibility before mismatch check
            if(nonempty(m.path("contextId"))&&(!m.path("contextId").isString()||!target.contextId().equals(m.path("contextId").asText())))
                throw Failure.bad("taskId and contextId do not match");
            throw unsupported("Follow-up messages are not supported by this single-turn fixture");
        }
        if(nonempty(m.path("contextId"))||nonempty(m.path("referenceTaskIds"))||nonempty(m.path("extensions"))
                ||nonempty(m.path("metadata"))||nonempty(body.path("metadata")))throw unsupported("Context reuse, references and metadata are unsupported");
        var parts=m.path("parts");
        if(!parts.isArray()||parts.size()!=1)throw new Failure(400,"CONTENT_TYPE_NOT_SUPPORTED","One text/plain Part required");
        var p=parts.get(0);
        if(!p.path("text").isString()||p.has("data")||p.has("url")||p.has("raw")||
            (p.hasNonNull("mediaType")&&!"text/plain".equals(p.path("mediaType").asText())))
            throw new Failure(400,"CONTENT_TYPE_NOT_SUPPORTED","One text/plain Part required");
        var config=body.path("configuration");
        if(!config.isMissingNode()&&!config.isNull()&&!config.isObject())throw Failure.bad("Invalid configuration");
        if(config.hasNonNull("taskPushNotificationConfig"))throw new Failure(400,"PUSH_NOTIFICATION_NOT_SUPPORTED","No push notifications");
        var modes=config.path("acceptedOutputModes");
        if(!modes.isMissingNode()){
            if(!modes.isArray())throw Failure.bad("Invalid acceptedOutputModes");
            boolean plain=modes.isEmpty();
            for(var mode:modes){if(!mode.isString())throw Failure.bad("Invalid output media type");if("text/plain".equals(mode.asText()))plain=true;}
            if(!plain)throw new Failure(400,"CONTENT_TYPE_NOT_SUPPORTED","Only text/plain output supported");
        }
        var len=config.path("historyLength");
        if(!len.isMissingNode()&&(!len.isIntegralNumber()||!len.canConvertToInt()))throw Failure.bad("Invalid historyLength");
        var immediate=config.path("returnImmediately");
        if(!immediate.isMissingNode()&&!immediate.isBoolean())throw Failure.bad("Invalid returnImmediately");
        return new Input(m.path("messageId").asText(),p.path("text").asText(),immediate.asBoolean(false),
            history(len.isMissingNode()?null:len.asInt()));
    }
    @PostMapping(value="/message:send",consumes={"application/json","application/a2a+json"},produces=MediaType.APPLICATION_JSON_VALUE)
    public Map<String,Object> send(HttpServletRequest request,@RequestBody JsonNode body)throws InterruptedException{
        Principal caller=actor(request);Input in=input(caller,body);
        Snapshot task=gateway.admit(caller,in.messageId(),in.text());
        if(!in.immediate()){
            // Default A2A 1.0 blocking behavior. No fabricated terminal state on timeout;
            // retry the same messageId with returnImmediately=true to resume.
            long deadline=System.nanoTime()+15_000_000_000L;
            while(!task.terminal()&&System.nanoTime()<deadline){
                Thread.sleep(40);task=gateway.get(caller,task.taskId());
            }
            if(!task.terminal())throw new Failure(504,"DEADLINE_EXCEEDED","Task continues; retry the same messageId or use asynchronous send");
        }
        return Map.of("task",task.task(in.historyLength()));
    }
    @GetMapping(value="/tasks/{taskId}",produces=MediaType.APPLICATION_JSON_VALUE)
    public Map<String,Object> get(HttpServletRequest request,@PathVariable String taskId,
                                  @RequestParam(required=false) Integer historyLength){
        return gateway.get(actor(request),taskId).task(history(historyLength));
    }
    @PostMapping(value="/message:stream",consumes={"application/json","application/a2a+json"},produces=MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter sendStreaming(HttpServletRequest request,@RequestBody JsonNode body){
        Principal caller=actor(request);Input in=input(caller,body);
        return stream(caller,gateway.admit(caller,in.messageId(),in.text()),in.historyLength());
    }
    @PostMapping(value="/tasks/{taskId}:subscribe",produces=MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter subscribe(HttpServletRequest request,@PathVariable String taskId){
        Principal caller=actor(request);Snapshot current=gateway.get(caller,taskId);
        if(current.terminal())throw unsupported("Terminal task cannot be subscribed; use GetTask");
        return stream(caller,current,1);
    }
    @PostMapping(value="/tasks/{taskId}:cancel",produces=MediaType.APPLICATION_JSON_VALUE)
    public Map<String,Object> cancel(HttpServletRequest request,@PathVariable String taskId){
        Snapshot current=gateway.get(actor(request),taskId);
        if(current.terminal())throw new Failure(400,"TASK_NOT_CANCELABLE","Task is terminal");
        throw unsupported("Cancellation is not implemented for the fixture");
    }
    private SseEmitter stream(Principal caller,Snapshot initial,int historyLength){
        if(!streams.tryAcquire())throw new Failure(503,"RESOURCE_EXHAUSTED","Fixture stream capacity reached");
        SseEmitter out=new SseEmitter(30_000L);
        var closed=new AtomicBoolean();
        out.onCompletion(()->closed.set(true));out.onTimeout(()->closed.set(true));out.onError(e->closed.set(true));
        Thread.startVirtualThread(()->{
            try{
                out.send(SseEmitter.event().data(Map.of("task",initial.task(historyLength)),MediaType.APPLICATION_JSON));
                if(initial.terminal()){out.complete();return;}
                long revision=initial.revision(),deadline=System.nanoTime()+25_000_000_000L,lastHeartbeat=System.nanoTime();
                while(!closed.get()&&System.nanoTime()<deadline){
                    var events=gateway.after(caller,initial.taskId(),revision);
                    for(Snapshot event:events){
                        if(event.revision()!=revision+1)throw new IllegalStateException("Task event gap");
                        for(var frame:event.frames())out.send(SseEmitter.event().data(frame,MediaType.APPLICATION_JSON));
                        revision=event.revision();
                        if(event.terminal()){out.complete();return;}
                    }
                    if(System.nanoTime()-lastHeartbeat>1_000_000_000L){
                        out.send(SseEmitter.event().comment("keepalive"));lastHeartbeat=System.nanoTime();
                    }
                    Thread.sleep(40);
                }
                out.complete(); // transport timeout/disconnect never changes Task or Inbox state
            }catch(IOException e){out.complete();}
            catch(InterruptedException e){Thread.currentThread().interrupt();out.complete();}
            catch(RuntimeException e){out.completeWithError(e);}
            finally{streams.release();}
        });
        return out;
    }
    @ExceptionHandler(Failure.class)
    public ResponseEntity<Map<String,Object>> failure(Failure f){
        int http=f.status()==409?400:f.status();
        String reason=f.status()==404?"TASK_NOT_FOUND":f.status()==409?"MESSAGE_ID_CONFLICT":f.code();
        String status=switch(http){
            case 400 -> Set.of("UNSUPPORTED_OPERATION","TASK_NOT_CANCELABLE","VERSION_NOT_SUPPORTED","PUSH_NOTIFICATION_NOT_SUPPORTED").contains(reason)?"FAILED_PRECONDITION":"INVALID_ARGUMENT";case 401 -> "UNAUTHENTICATED";case 403 -> "PERMISSION_DENIED";
            case 404 -> "NOT_FOUND";case 503 -> "UNAVAILABLE";case 504 -> "DEADLINE_EXCEEDED";default -> "INTERNAL";
        };
        return ResponseEntity.status(http).contentType(MediaType.APPLICATION_JSON).body(Map.of("error",
            Map.of("code",http,"message",f.getMessage(),"status",status,"details",List.of(Map.of(
                "@type","type.googleapis.com/google.rpc.ErrorInfo","reason",reason,"domain",
                f.status()==409?"agent-poc.fixture":"a2a-protocol.org")))));
    }
    @ExceptionHandler({HttpMessageNotReadableException.class,MethodArgumentTypeMismatchException.class})
    public ResponseEntity<Map<String,Object>> badInput(Exception e){return failure(Failure.bad("Invalid JSON or query parameter"));}
}
