package io.agentpoc.http;

import io.agentpoc.audit.TaskTraceService;
import io.agentpoc.audit.TaskTraceService.Trace;
import io.agentpoc.domain.Contracts.*;
import io.agentpoc.domain.Failure;
import io.agentpoc.identity.FixtureIdentity;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/v1/tasks")
public class TaskTraceController {
    private final TaskTraceService traces;
    private final FixtureIdentity identity;
    public TaskTraceController(TaskTraceService traces,FixtureIdentity identity){this.traces=traces;this.identity=identity;}
    @GetMapping("/{taskId}/trace")
    public Trace trace(@RequestHeader(value="Authorization",required=false) String auth,@PathVariable String taskId){
        return traces.trace(identity.authenticate(auth,PrincipalType.AGENT),taskId);
    }
    @ExceptionHandler(Failure.class)
    public ResponseEntity<ErrorView> failure(Failure e){return ResponseEntity.status(e.status()).body(new ErrorView(e.code(),e.getMessage()));}
}
