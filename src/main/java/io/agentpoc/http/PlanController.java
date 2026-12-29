package io.agentpoc.http;

import io.agentpoc.domain.Contracts.ErrorView;
import io.agentpoc.domain.Contracts.PrincipalType;
import io.agentpoc.domain.Failure;
import io.agentpoc.graph.GraphService.GraphAdmission;
import io.agentpoc.identity.FixtureIdentity;
import io.agentpoc.intelligence.PlanService;
import io.agentpoc.intelligence.PlanService.*;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.http.converter.HttpMessageNotReadableException;

@RestController
@RequestMapping("/v1")
public class PlanController {
    private final PlanService plans;private final FixtureIdentity identity;
    public PlanController(PlanService plans,FixtureIdentity identity){this.plans=plans;this.identity=identity;}
    @PostMapping("/plans:propose")
    public ResponseEntity<PlanView> propose(@RequestHeader(value="Authorization",required=false) String auth,@RequestBody Propose request){
        return ResponseEntity.status(201).body(plans.propose(identity.authenticate(auth,PrincipalType.AGENT),request));
    }
    @GetMapping("/plans/{planId}")
    public PlanView get(@RequestHeader(value="Authorization",required=false) String auth,@PathVariable String planId){
        return plans.get(identity.authenticate(auth,PrincipalType.AGENT),planId);
    }
    @PostMapping("/task-graphs:admit-plan")
    public ResponseEntity<GraphAdmission> admit(@RequestHeader(value="Authorization",required=false) String auth,@RequestBody Admit request){
        var result=plans.admit(identity.authenticate(auth,PrincipalType.AGENT),request);
        return ResponseEntity.status(result.replayed()?200:201).body(result);
    }
    @PostMapping("/task-graphs/{graphId}:propose-replan")
    public ResponseEntity<ReplanView> proposeReplan(@RequestHeader(value="Authorization",required=false) String auth,
            @PathVariable String graphId,@RequestBody ProposeReplan request){
        return ResponseEntity.status(201).body(plans.proposeReplan(identity.authenticate(auth,PrincipalType.AGENT),graphId,request));
    }
    @PostMapping("/task-graphs/{graphId}:apply-replan")
    public ResponseEntity<GraphAdmission> applyReplan(@RequestHeader(value="Authorization",required=false) String auth,
            @PathVariable String graphId,@RequestBody ApplyReplan request){
        var result=plans.applyReplan(identity.authenticate(auth,PrincipalType.AGENT),graphId,request);
        return ResponseEntity.status(result.replayed()?200:201).body(result);
    }
    @ExceptionHandler(Failure.class)
    public ResponseEntity<ErrorView> domainError(Failure e){return ResponseEntity.status(e.status()).body(new ErrorView(e.code(),e.getMessage()));}
    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<ErrorView> invalidBody(HttpMessageNotReadableException e){return ResponseEntity.badRequest().body(new ErrorView("INVALID_REQUEST","Invalid JSON body"));}
}
