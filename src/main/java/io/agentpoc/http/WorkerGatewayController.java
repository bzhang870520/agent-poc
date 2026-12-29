package io.agentpoc.http;

import io.agentpoc.domain.Contracts.*;
import io.agentpoc.domain.Failure;
import io.agentpoc.identity.FixtureIdentity;
import io.agentpoc.worker.WorkerGateway;
import io.agentpoc.worker.CheckpointContract.*;
import io.agentpoc.worker.WorkerGateway.*;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/v1/worker-gateway")
public class WorkerGatewayController {
    private final WorkerGateway gateway;
    private final FixtureIdentity identity;
    public WorkerGatewayController(WorkerGateway gateway,FixtureIdentity identity){this.gateway=gateway;this.identity=identity;}
    private Principal worker(String token){return identity.authenticate(token,PrincipalType.WORKER);}
    @PostMapping("/registrations")
    public Registration register(@RequestHeader(value="Authorization",required=false) String auth,@RequestBody Register request){
        return gateway.register(worker(auth),request);
    }
    @PostMapping("/registrations/{registrationId}:heartbeat")
    public Registration heartbeat(@RequestHeader(value="Authorization",required=false) String auth,@PathVariable String registrationId,@RequestBody Heartbeat request){
        return gateway.heartbeat(worker(auth),registrationId,request);
    }
    @PostMapping("/registrations/{registrationId}/leases:acquire")
    public ResponseEntity<ManagedLease> acquire(@RequestHeader(value="Authorization",required=false) String auth,@PathVariable String registrationId,@RequestBody Claim request){
        return gateway.acquire(worker(auth),registrationId,request).map(ResponseEntity::ok).orElseGet(()->ResponseEntity.noContent().build());
    }
    @PostMapping("/registrations/{registrationId}/leases:reclaim")
    public ManagedLease reclaim(@RequestHeader(value="Authorization",required=false) String auth,@PathVariable String registrationId,@RequestBody Reclaim request){
        return gateway.reclaim(worker(auth),registrationId,request);
    }
    @PostMapping("/registrations/{registrationId}/leases/{attemptId}:heartbeat")
    public LeaseStatus leaseHeartbeat(@RequestHeader(value="Authorization",required=false) String auth,@PathVariable String registrationId,
                                      @PathVariable String attemptId,@RequestBody LeaseHeartbeat request){
        return gateway.heartbeatLease(worker(auth),registrationId,attemptId,request);
    }
    @GetMapping("/registrations/{registrationId}/leases/{attemptId}/status")
    public LeaseStatus executionStatus(@RequestHeader(value="Authorization",required=false) String auth,@PathVariable String registrationId,
                                       @PathVariable String attemptId,@RequestParam long leaseEpoch){
        return gateway.executionStatus(worker(auth),registrationId,attemptId,leaseEpoch);
    }
    @PostMapping("/registrations/{registrationId}/leases/{attemptId}:release")
    public LeaseStatus release(@RequestHeader(value="Authorization",required=false) String auth,@PathVariable String registrationId,
                               @PathVariable String attemptId,@RequestBody Release request){
        return gateway.release(worker(auth),registrationId,attemptId,request);
    }
    @PostMapping("/registrations/{registrationId}/leases/{attemptId}/events")
    public CompletionReceipt complete(@RequestHeader(value="Authorization",required=false) String auth,@PathVariable String registrationId,
                                      @PathVariable String attemptId,@RequestBody Completion request){
        return gateway.complete(worker(auth),registrationId,attemptId,request);
    }
    @PostMapping("/registrations/{registrationId}/leases/{attemptId}/checkpoint")
    public Descriptor checkpoint(@RequestHeader(value="Authorization",required=false) String auth,@PathVariable String registrationId,
                                 @PathVariable String attemptId,@RequestBody Publish request){
        return gateway.publishCheckpoint(worker(auth),registrationId,attemptId,request);
    }
    @GetMapping("/registrations/{registrationId}/leases/{attemptId}/checkpoint")
    public ResponseEntity<Payload> restore(@RequestHeader(value="Authorization",required=false) String auth,@PathVariable String registrationId,
                           @PathVariable String attemptId,@RequestParam long leaseEpoch){
        return ResponseEntity.ok().cacheControl(org.springframework.http.CacheControl.noStore())
            .body(gateway.loadCheckpoint(worker(auth),registrationId,attemptId,leaseEpoch));
    }
    @ExceptionHandler(Failure.class)
    public ResponseEntity<ErrorView> failure(Failure e){return ResponseEntity.status(e.status()).body(new ErrorView(e.code(),e.getMessage()));}
    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<ErrorView> invalid(HttpMessageNotReadableException e){
        return ResponseEntity.badRequest().body(new ErrorView("INVALID_REQUEST","Invalid JSON"));
    }
}
