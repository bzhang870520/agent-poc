package io.agentpoc.http;

import io.agentpoc.domain.Contracts.PrincipalType;
import io.agentpoc.domain.Contracts.ErrorView;
import io.agentpoc.domain.Failure;
import io.agentpoc.governance.GovernanceService;
import io.agentpoc.governance.GovernanceService.*;
import io.agentpoc.identity.FixtureIdentity;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.http.converter.HttpMessageNotReadableException;

@RestController
@RequestMapping("/v1")
public class GovernanceController {
    private final GovernanceService governance;
    private final FixtureIdentity identity;
    public GovernanceController(GovernanceService governance,FixtureIdentity identity){this.governance=governance;this.identity=identity;}
    @PostMapping("/delegations")
    public ResponseEntity<Delegation> issue(@RequestHeader(value="Authorization",required=false) String auth,@RequestBody Issue request){
        return ResponseEntity.status(201).body(governance.issue(identity.authenticate(auth),request));
    }
    @PostMapping("/delegations/{id}:revoke")
    public Delegation revoke(@RequestHeader(value="Authorization",required=false) String auth,@PathVariable String id){
        return governance.revoke(identity.authenticate(auth),id);
    }
    @PostMapping("/governed-tasks")
    public ResponseEntity<Admission> submit(@RequestHeader(value="Authorization",required=false) String auth,@RequestBody Submit request){
        Admission result=governance.admit(identity.authenticate(auth,PrincipalType.AGENT),request);
        return ResponseEntity.status(result.replayed()?200:201).body(result);
    }
    @GetMapping("/governed-tasks/{taskId}")
    public ActionView get(@RequestHeader(value="Authorization",required=false) String auth,@PathVariable String taskId){
        return governance.get(identity.authenticate(auth,PrincipalType.AGENT),taskId);
    }
    @GetMapping("/approvals/{approvalId}")
    public ActionView approval(@RequestHeader(value="Authorization",required=false) String auth,@PathVariable String approvalId){
        return governance.approvalView(identity.authenticate(auth,PrincipalType.HUMAN),approvalId);
    }
    @PostMapping("/approvals/{approvalId}:decide")
    public ActionView decide(@RequestHeader(value="Authorization",required=false) String auth,@PathVariable String approvalId,@RequestBody Decision request){
        return governance.decide(identity.authenticate(auth),approvalId,request);
    }
    @PostMapping("/governed-executions/{attemptId}:apply")
    public ResponseEntity<ActionView> apply(@RequestHeader(value="Authorization",required=false) String auth,@PathVariable String attemptId,@RequestBody Apply request){
        ActionView result=governance.apply(identity.authenticate(auth,PrincipalType.WORKER),attemptId,request);
        return ResponseEntity.status(result.actionStatus().equals("OUTCOME_UNKNOWN")?202:200).body(result);
    }
    @PostMapping("/governed-tasks/{taskId}:reconcile")
    public ActionView reconcile(@RequestHeader(value="Authorization",required=false) String auth,@PathVariable String taskId){
        return governance.reconcile(identity.authenticate(auth,PrincipalType.AGENT),taskId);
    }
    @PostMapping("/governed-tasks/{taskId}:rebind")
    public ActionView rebind(@RequestHeader(value="Authorization",required=false) String auth,@PathVariable String taskId){
        return governance.rebind(identity.authenticate(auth,PrincipalType.AGENT),taskId);
    }
    @ExceptionHandler(Failure.class)
    public ResponseEntity<ErrorView> domainError(Failure e){return ResponseEntity.status(e.status()).body(new ErrorView(e.code(),e.getMessage()));}
    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<ErrorView> invalidBody(HttpMessageNotReadableException e){return ResponseEntity.badRequest().body(new ErrorView("INVALID_REQUEST","Invalid JSON body"));}
}
