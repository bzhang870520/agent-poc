package io.agentpoc.http;

import io.agentpoc.domain.Contracts.*;
import io.agentpoc.domain.Failure;
import io.agentpoc.identity.FixtureIdentity;
import io.agentpoc.lifecycle.LifecycleSweepService;
import io.agentpoc.lifecycle.LifecycleSweepService.Finding;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

/** Owner-visible observation only; no public sweep or delete command. */
@RestController
@RequestMapping("/v1/tasks")
public class LifecycleFindingController {
    private final LifecycleSweepService sweeps;
    private final FixtureIdentity identity;
    public LifecycleFindingController(LifecycleSweepService sweeps,FixtureIdentity identity){this.sweeps=sweeps;this.identity=identity;}
    @GetMapping("/{taskId}/lifecycle-finding")
    public Finding get(@RequestHeader(value="Authorization",required=false) String auth,@PathVariable String taskId){
        return sweeps.finding(identity.authenticate(auth,PrincipalType.AGENT),taskId);
    }
    @ExceptionHandler(Failure.class)
    public ResponseEntity<ErrorView> failure(Failure e){return ResponseEntity.status(e.status()).body(new ErrorView(e.code(),e.getMessage()));}
}
