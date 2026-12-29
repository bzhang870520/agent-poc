package io.agentpoc.http;

import io.agentpoc.domain.Contracts.*;
import io.agentpoc.domain.Failure;
import io.agentpoc.identity.FixtureIdentity;
import io.agentpoc.project.ProjectDeliveryService;
import io.agentpoc.project.ProjectDeliveryService.*;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/v1/projects")
public class ProjectDeliveryController {
    private final ProjectDeliveryService projects;
    private final FixtureIdentity identities;
    public ProjectDeliveryController(ProjectDeliveryService projects,FixtureIdentity identities){this.projects=projects;this.identities=identities;}
    private Principal agent(String token){return identities.authenticate(token,PrincipalType.AGENT);}
    @PostMapping
    public ResponseEntity<ProjectResult> create(@RequestHeader(value="Authorization",required=false) String auth,@RequestBody Create request){
        var result=projects.create(agent(auth),request);return ResponseEntity.status(result.replayed()?200:201).body(result);
    }
    @GetMapping("/{id}")
    public ProjectView get(@RequestHeader(value="Authorization",required=false) String auth,@PathVariable String id){return projects.get(agent(auth),id);}
    @PostMapping("/{id}/work-items/{node}:accept")
    public ResponseEntity<Accepted> accept(@RequestHeader(value="Authorization",required=false) String auth,@PathVariable String id,@PathVariable String node,@RequestBody Accept request){
        var result=projects.accept(agent(auth),id,node,request);return ResponseEntity.status(result.replayed()?200:201).body(result);
    }
    @PostMapping("/{id}/work-items/{node}:publish")
    public ProjectResult publish(@RequestHeader(value="Authorization",required=false) String auth,@PathVariable String id,@PathVariable String node,@RequestBody Publish request){
        return projects.publish(agent(auth),id,node,request);
    }
    @PostMapping("/{id}:close")
    public ProjectResult close(@RequestHeader(value="Authorization",required=false) String auth,@PathVariable String id,@RequestBody Close request){
        return projects.close(agent(auth),id,request);
    }
    @ExceptionHandler(Failure.class)
    public ResponseEntity<ErrorView> failure(Failure e){return ResponseEntity.status(e.status()).body(new ErrorView(e.code(),e.getMessage()));}
    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<ErrorView> invalid(HttpMessageNotReadableException e){return ResponseEntity.badRequest().body(new ErrorView("INVALID_REQUEST","Invalid JSON"));}
}
