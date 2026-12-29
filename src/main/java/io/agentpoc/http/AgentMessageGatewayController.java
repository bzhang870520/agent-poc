package io.agentpoc.http;

import io.agentpoc.domain.Contracts.*;
import io.agentpoc.domain.Failure;
import io.agentpoc.gateway.AgentMessageGateway;
import io.agentpoc.gateway.AgentMessageGateway.Delivery;
import io.agentpoc.identity.FixtureIdentity;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import java.util.List;

/** Non-A2A enterprise delivery API. A stream or GetTask read is not a delivery acknowledgement. */
@RestController
@RequestMapping("/v1/agent-messages")
public class AgentMessageGatewayController {
    private final FixtureIdentity identity;
    private final AgentMessageGateway gateway;
    public AgentMessageGatewayController(FixtureIdentity identity,AgentMessageGateway gateway){this.identity=identity;this.gateway=gateway;}
    @GetMapping("/inbox")
    public List<Delivery> inbox(@RequestHeader(value="Authorization",required=false) String token,
                                @RequestParam(defaultValue="true") boolean unacknowledgedOnly){
        return gateway.inbox(identity.authenticate(token,PrincipalType.AGENT),unacknowledgedOnly);
    }
    @PostMapping("/inbox/{deliveryId}:ack")
    public Delivery ack(@RequestHeader(value="Authorization",required=false) String token,@PathVariable String deliveryId){
        return gateway.acknowledge(identity.authenticate(token,PrincipalType.AGENT),deliveryId);
    }
    @ExceptionHandler(Failure.class)
    public ResponseEntity<ErrorView> fail(Failure e){return ResponseEntity.status(e.status()).body(new ErrorView(e.code(),e.getMessage()));}
}
