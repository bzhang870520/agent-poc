package io.agentpoc.http;

import io.agentpoc.domain.Contracts.*;
import io.agentpoc.domain.Failure;
import io.agentpoc.identity.FixtureIdentity;
import io.agentpoc.worker.WorkerGateway;
import io.agentpoc.worker.WorkspaceContract.*;
import io.agentpoc.worker.WorkspaceDelegationContract.*;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/v1")
public class WorkspaceGatewayController {
    private final WorkerGateway gateway;
    private final FixtureIdentity identity;
    public WorkspaceGatewayController(WorkerGateway gateway,FixtureIdentity identity){this.gateway=gateway;this.identity=identity;}
    private Principal caller(String auth){return identity.authenticate(auth,PrincipalType.AGENT);}
    private Principal worker(String auth){return identity.authenticate(auth,PrincipalType.WORKER);}
    @PostMapping("/workspaces/{workspaceId}/write-grants")
    public Grant grant(@RequestHeader(value="Authorization",required=false) String auth,@PathVariable String workspaceId,@RequestBody GrantRequest request){
        return gateway.grantWorkspace(caller(auth),workspaceId,request);
    }
    @GetMapping("/workspaces/{workspaceId}/files")
    public ResponseEntity<Snapshot> ownerRead(@RequestHeader(value="Authorization",required=false) String auth,@PathVariable String workspaceId,
                                             @RequestParam String path,@RequestParam(required=false) Long revision){
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(gateway.ownerWorkspaceSnapshot(caller(auth),workspaceId,revision,path));
    }
    @PostMapping("/workspaces/{workspaceId}/delegations")
    public Delegation delegate(@RequestHeader(value="Authorization",required=false) String auth,@PathVariable String workspaceId,@RequestBody Issue request){
        return gateway.issueWorkspaceDelegation(caller(auth),workspaceId,request);
    }
    @PostMapping("/workspaces/{workspaceId}/delegations/{delegationId}:revoke")
    public Delegation revoke(@RequestHeader(value="Authorization",required=false) String auth,@PathVariable String workspaceId,@PathVariable String delegationId){
        return gateway.revokeWorkspaceDelegation(caller(auth),workspaceId,delegationId);
    }
    @GetMapping("/workspaces/{workspaceId}/delegations/{delegationId}/files")
    public ResponseEntity<Snapshot> delegatedRead(@RequestHeader(value="Authorization",required=false) String auth,@PathVariable String workspaceId,
                                                  @PathVariable String delegationId,@RequestParam String path){
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(gateway.delegatedWorkspaceSnapshot(caller(auth),workspaceId,delegationId,path));
    }
    @PostMapping("/workspaces/{workspaceId}/delegated-tasks")
    public ResponseEntity<DelegatedTask> task(@RequestHeader(value="Authorization",required=false) String auth,@PathVariable String workspaceId,@RequestBody DelegatedTaskRequest request){
        DelegatedTask result=gateway.admitDelegatedTask(caller(auth),workspaceId,request);
        return ResponseEntity.status(result.admission().replayed()?200:201).body(result);
    }
    private static final String ATTEMPT="/worker-gateway/registrations/{registrationId}/leases/{attemptId}/workspace";
    @GetMapping(ATTEMPT+"/files")
    public ResponseEntity<Snapshot> workerRead(@RequestHeader(value="Authorization",required=false) String auth,@PathVariable String registrationId,
                                              @PathVariable String attemptId,@RequestParam long leaseEpoch,@RequestParam String path){
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(gateway.workerWorkspaceSnapshot(worker(auth),registrationId,attemptId,leaseEpoch,path));
    }
    @PostMapping(ATTEMPT+"/stage")
    public Stage stage(@RequestHeader(value="Authorization",required=false) String auth,@PathVariable String registrationId,
                       @PathVariable String attemptId,@RequestBody StageRequest request){
        return gateway.stageWorkspace(worker(auth),registrationId,attemptId,request);
    }
    @PostMapping(ATTEMPT+"/promote")
    public Promotion promote(@RequestHeader(value="Authorization",required=false) String auth,@PathVariable String registrationId,
                             @PathVariable String attemptId,@RequestBody Promote request){
        return gateway.promoteWorkspace(worker(auth),registrationId,attemptId,request);
    }
    @ExceptionHandler(Failure.class)
    public ResponseEntity<ErrorView> failure(Failure e){return ResponseEntity.status(e.status()).body(new ErrorView(e.code(),e.getMessage()));}
    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<ErrorView> invalid(HttpMessageNotReadableException e){
        return ResponseEntity.badRequest().body(new ErrorView("INVALID_REQUEST","Invalid JSON"));
    }
}
