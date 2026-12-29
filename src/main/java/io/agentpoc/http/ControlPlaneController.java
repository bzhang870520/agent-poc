package io.agentpoc.http;

import io.agentpoc.domain.Contracts.*;
import io.agentpoc.a2a.A2ADispatchService;
import io.agentpoc.a2a.A2ADispatchService.*;
import io.agentpoc.domain.Failure;
import io.agentpoc.identity.FixtureIdentity;
import io.agentpoc.task.TaskService;
import io.agentpoc.task.TaskLifecycleService;
import io.agentpoc.task.TaskLifecycleService.*;
import io.agentpoc.graph.GraphService;
import io.agentpoc.graph.GraphService.*;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.http.converter.HttpMessageNotReadableException;
import java.util.List;

@RestController
@RequestMapping("/v1")
public class ControlPlaneController {
    private final TaskService tasks;
    private final FixtureIdentity identity;
    private final GraphService graphs;
    private final A2ADispatchService a2a;
    private final TaskLifecycleService lifecycle;
    public ControlPlaneController(TaskService tasks,FixtureIdentity identity,GraphService graphs,A2ADispatchService a2a,TaskLifecycleService lifecycle){this.tasks=tasks;this.identity=identity;this.graphs=graphs;this.a2a=a2a;this.lifecycle=lifecycle;}
    private Principal caller(String token){return identity.authenticate(token,PrincipalType.AGENT);}
    private Principal worker(String token){return identity.authenticate(token,PrincipalType.WORKER);}

    @PostMapping("/task-graphs")
    public ResponseEntity<GraphAdmission> createGraph(@RequestHeader(value="Authorization",required=false) String auth,@RequestBody CreateGraph request){
        GraphAdmission admission=graphs.admit(caller(auth),request);
        return ResponseEntity.status(admission.replayed()?200:201).body(admission);
    }
    @GetMapping("/task-graphs/{graphId}")
    public GraphView getGraph(@RequestHeader(value="Authorization",required=false) String auth,@PathVariable String graphId){
        return graphs.get(caller(auth),graphId);
    }

    @PostMapping("/tasks")
    public ResponseEntity<Admission> create(@RequestHeader(value="Authorization",required=false) String auth,@RequestBody CreateTask request){
        Admission admitted=tasks.admit(caller(auth),request);
        return ResponseEntity.status(admitted.replayed()?200:201).body(admitted);
    }
    @GetMapping("/tasks/{taskId}")
    public TaskView get(@RequestHeader(value="Authorization",required=false) String auth,@PathVariable String taskId){
        return tasks.get(caller(auth),taskId);
    }
    @PostMapping("/tasks/{taskId}:cancel")
    public Receipt cancel(@RequestHeader(value="Authorization",required=false) String auth,@PathVariable String taskId,@RequestBody Cancel request){
        return lifecycle.cancel(caller(auth),taskId,request);
    }
    @PostMapping("/tasks/{taskId}:dispose")
    public Receipt dispose(@RequestHeader(value="Authorization",required=false) String auth,@PathVariable String taskId,@RequestBody Dispose request){
        return lifecycle.dispose(caller(auth),taskId,request);
    }
    @GetMapping("/tasks/{taskId}/termination")
    public Receipt termination(@RequestHeader(value="Authorization",required=false) String auth,@PathVariable String taskId){
        return lifecycle.get(caller(auth),taskId);
    }
    @PostMapping("/worker-leases:acquire")
    public ResponseEntity<Lease> acquire(@RequestHeader(value="Authorization",required=false) String auth,
                                         @RequestParam(defaultValue="m1") String profile){
        return tasks.acquire(worker(auth),profile).map(ResponseEntity::ok).orElseGet(()->ResponseEntity.noContent().build());
    }
    @GetMapping("/executions/{attemptId}/a2a")
    public Dispatch remote(@RequestHeader(value="Authorization",required=false) String auth,@PathVariable String attemptId,@RequestParam long leaseEpoch,@RequestHeader(value="X-Worker-Registration",required=false) String registration){
        return a2a.get(worker(auth),attemptId,leaseEpoch,registration);
    }
    @PostMapping("/executions/{attemptId}/a2a:begin")
    public Dispatch beginRemote(@RequestHeader(value="Authorization",required=false) String auth,@PathVariable String attemptId,@RequestBody Begin request,@RequestHeader(value="X-Worker-Registration",required=false) String registration){
        return a2a.begin(worker(auth),attemptId,request,registration);
    }
    @PostMapping("/executions/{attemptId}/a2a:observe")
    public Dispatch observeRemote(@RequestHeader(value="Authorization",required=false) String auth,@PathVariable String attemptId,@RequestBody Observe request,@RequestHeader(value="X-Worker-Registration",required=false) String registration){
        return a2a.observe(worker(auth),attemptId,request,registration);
    }
    @PostMapping("/executions/{attemptId}/a2a:recover")
    public Lease recoverRemote(@RequestHeader(value="Authorization",required=false) String auth,@PathVariable String attemptId,@RequestBody Recover request){
        return a2a.recover(worker(auth),attemptId,request);
    }
    @PostMapping("/executions/{attemptId}/events")
    public CompletionReceipt complete(@RequestHeader(value="Authorization",required=false) String auth,@PathVariable String attemptId,@RequestBody Completion request){
        return tasks.complete(worker(auth),attemptId,request);
    }
    @GetMapping("/artifacts/{artifactId}")
    public ArtifactView artifact(@RequestHeader(value="Authorization",required=false) String auth,@PathVariable String artifactId){
        return tasks.artifact(caller(auth),artifactId);
    }
    @GetMapping("/inbox")
    public List<InboxResult> inbox(@RequestHeader(value="Authorization",required=false) String auth){return tasks.inbox(caller(auth));}
    @PostMapping("/inbox/{deliveryId}:ack")
    public InboxResult ack(@RequestHeader(value="Authorization",required=false) String auth,@PathVariable String deliveryId){
        return tasks.acknowledge(caller(auth),deliveryId);
    }

    @ExceptionHandler(Failure.class)
    public ResponseEntity<ErrorView> domainError(Failure e){return ResponseEntity.status(e.status()).body(new ErrorView(e.code(),e.getMessage()));}
    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<ErrorView> invalidBody(HttpMessageNotReadableException e){
        return ResponseEntity.badRequest().body(new ErrorView("INVALID_REQUEST","Invalid JSON body"));
    }
}
