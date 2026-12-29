package io.agentpoc.a2a;

import io.agentpoc.domain.Contracts.*;
import io.agentpoc.domain.Failure;
import io.agentpoc.graph.GraphService;
import io.agentpoc.policy.FixturePolicy;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** Control-plane journal; never performs remote network I/O. Worker reports fixture observations. */
@Service
public class A2ADispatchService {
    public record Begin(long leaseEpoch,String peerId,String endpoint,String skillId,String capabilityVersion,String cardDigest) {}
    public record Observe(long leaseEpoch,long expectedRevision,String source,String responseJson) {}
    public record Recover(long leaseEpoch) {}
    public record Dispatch(String controlTaskId,String peerId,String endpoint,String skillId,String capabilityVersion,String cardDigest,
                           String messageId,String state,long revision,String remoteTaskId,String contextId,String remoteState,
                           String responseKind,String result,boolean sendAllowed,String payloadJson) {
        public Completion completion(long epoch) {
            if(!"COMPLETED".equals(state)) throw new IllegalStateException("No confirmed completion");
            return new Completion("a2a-"+messageId,epoch,1,result,
                new A2AReceipt(peerId,endpoint,skillId,cardDigest,messageId,remoteTaskId,contextId,responseKind));
        }
    }
    private record Attempt(String id,String task,String worker,String tenant,String capability,String version,String seed,
                           String binding,long epoch,boolean live,boolean journalEnabled,String recoveryMode,String attemptStatus,String taskStatus,long taskRevision) {}
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final GraphService graphs;
    private final FixturePolicy policy;
    private final ObjectMapper json;
    public A2ADispatchService(JdbcTemplate db,TransactionTemplate tx,GraphService graphs,FixturePolicy policy,ObjectMapper json) {
        this.db=db;this.tx=tx;this.graphs=graphs;this.policy=policy;this.json=json;
    }
    private static final RowMapper<Dispatch> ROW=(r,n)->new Dispatch(r.getString("control_task_id"),r.getString("peer_id"),
        r.getString("endpoint"),r.getString("skill_id"),r.getString("capability_version"),r.getString("card_digest"),
        r.getString("message_id"),r.getString("state"),r.getLong("revision"),r.getString("remote_task_id"),
        r.getString("context_id"),r.getString("remote_state"),r.getString("response_kind"),r.getString("result"),false,null);
    private Attempt lock(Principal worker,String id,long epoch,boolean requireLive,String registration) {
        // Match TaskService completion lock order: attempt, then child task.
        if(db.query("SELECT attempt_id FROM cp_attempt WHERE attempt_id=? FOR UPDATE",(r,n)->r.getString(1),id).isEmpty())throw Failure.missing();
        Attempt a=db.query("""
            SELECT a.*,t.tenant_id,t.capability_id,t.capability_version,t.input_artifact_ref,t.binding_ref,
                   t.status AS task_status,t.revision AS task_revision,a.expires_at>clock_timestamp() AS live
            FROM cp_attempt a JOIN cp_task t USING(control_task_id) WHERE a.attempt_id=? FOR UPDATE OF t
            """,(r,n)->new Attempt(id,r.getString("control_task_id"),r.getString("worker_id"),r.getString("tenant_id"),
                r.getString("capability_id"),r.getString("capability_version"),r.getString("input_artifact_ref"),r.getString("binding_ref"),
                r.getLong("lease_epoch"),r.getBoolean("live"),r.getBoolean("a2a_journal_enabled"),null,r.getString("status"),r.getString("task_status"),r.getLong("task_revision")),id)
            .stream().findFirst().orElseThrow(Failure::missing);
        if(!worker.tenantId().equals(a.tenant())||!worker.principalId().equals(a.worker()))throw Failure.missing();
        policy.checkExecution(worker,a.binding());
        var bindings=db.query("SELECT registration_id,runtime_profile,recovery_mode FROM cp_worker_execution_binding WHERE attempt_id=?",
            (r,n)->List.of(r.getString(1),r.getString(2),r.getString(3)),id);
        if(bindings.isEmpty()){
            if(registration!=null)throw Failure.forbidden();
        }else{
            var b=bindings.getFirst();
            if(!requireLive||!b.get(0).equals(registration)||!"graph-a2a@1".equals(b.get(1)))throw Failure.forbidden();
            if(!Boolean.TRUE.equals(db.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM cp_worker_registration r JOIN cp_worker_slot s
                  ON r.tenant_id=s.tenant_id AND r.worker_id=s.worker_id
                  WHERE r.registration_id=? AND r.tenant_id=? AND r.worker_id=?
                    AND s.current_registration_id=r.registration_id AND r.expires_at>clock_timestamp())
                """,Boolean.class,registration,worker.tenantId(),worker.principalId())))throw Failure.conflict("Worker registration is stale");
            a=new Attempt(a.id(),a.task(),a.worker(),a.tenant(),a.capability(),a.version(),a.seed(),a.binding(),a.epoch(),a.live(),
                a.journalEnabled(),b.get(2),a.attemptStatus(),a.taskStatus(),a.taskRevision());
        }
        if(!GraphService.BINDING.equals(a.binding())||!GraphService.remote(a.capability()))throw Failure.bad("Not a remote graph execution");
        if(epoch!=a.epoch()||!"RUNNING".equals(a.taskStatus())||
                (requireLive?(!"RUNNING".equals(a.attemptStatus())||!a.live()):!Set.of("RUNNING","EXPIRED").contains(a.attemptStatus())))
            throw Failure.conflict("Attempt or lease is stale");
        return a;
    }
    private Dispatch row(String task) {
        return db.query("SELECT * FROM cp_a2a_dispatch WHERE control_task_id=?",ROW,task).stream().findFirst().orElse(null);
    }
    private Dispatch required(String task) {Dispatch d=row(task);if(d==null)throw Failure.missing();return d;}
    private static boolean id(String s){return s!=null&&!s.equals(".")&&!s.equals("..")&&s.matches("[A-Za-z0-9._:-]{1,128}");}
    private static boolean endpoint(String s){return s!=null&&s.matches("http://127\\.0\\.0\\.1:[1-9][0-9]{0,4}(/[A-Za-z0-9_-]+)*");}
    private void log(Attempt a,long revision,String source,String digest) {
        db.update("INSERT INTO cp_a2a_observation(control_task_id,revision,attempt_id,source,digest) VALUES (?,?,?,?,?)",
            a.task(),revision,a.id(),source,digest);
    }
    public Dispatch get(Principal worker,String attempt,long epoch,String registration) {
        return tx.execute(s->required(lock(worker,attempt,epoch,true,registration).task()));
    }
    public Dispatch begin(Principal worker,String attempt,Begin b,String registration) {
        if(b==null||!endpoint(b.endpoint())||b.cardDigest()==null||!b.cardDigest().matches("[a-f0-9]{64}"))
            throw Failure.bad("Invalid peer binding");
        return tx.execute(s->{
            Attempt a=lock(worker,attempt,b.leaseEpoch(),true,registration);
            if(!GraphService.peer(a.capability()).equals(b.peerId())||!GraphService.skill(a.capability()).equals(b.skillId())||
                    !a.version().equals(b.capabilityVersion()))throw Failure.bad("Incompatible peer");
            Dispatch prior=row(a.task());
            if(prior!=null) {
                if(!prior.endpoint().equals(b.endpoint())||!prior.cardDigest().equals(b.cardDigest()))throw Failure.conflict("Peer binding is immutable");
                return prior; // Never issue a second send permit, even for the same worker.
            }
            if("REMOTE_OBSERVE_ONLY".equals(a.recoveryMode()))throw Failure.conflict("Observation-only binding cannot issue SEND");
            if(!a.journalEnabled())throw Failure.conflict("Pre-M7 attempt has no provable dispatch history");
            graphs.checkCurrentCapability(a.task());
            GraphWork work=graphs.work(a.task());
            if(work.inputs().size()!=1||!"prepared".equals(work.inputs().getFirst().name()))throw Failure.bad("Typed fixture input missing");
            String message=UUID.randomUUID().toString();
            String payload=json.writeValueAsString(Map.of("message",Map.of("messageId",message,"role","ROLE_USER",
                "parts",List.of(Map.of("text",work.inputs().getFirst().contents()))),
                "configuration",Map.of("acceptedOutputModes",List.of("text/plain"),"returnImmediately",true)));
            db.update("""
                INSERT INTO cp_a2a_dispatch(control_task_id,tenant_id,peer_id,endpoint,skill_id,capability_version,card_digest,
                message_id,payload_json,state,revision) VALUES (?,?,?,?,?,?,?,?,?,'UNKNOWN',1)
                """,a.task(),a.tenant(),b.peerId(),b.endpoint(),b.skillId(),b.capabilityVersion(),b.cardDigest(),message,payload);
            log(a,1,"PERMIT",GraphService.hash(payload));
            return new Dispatch(a.task(),b.peerId(),b.endpoint(),b.skillId(),b.capabilityVersion(),b.cardDigest(),message,
                "UNKNOWN",1,null,null,null,null,null,true,payload);
        });
    }
    private static String val(JsonNode n,String k){return n.path(k).asText("");}
    private static String validText(JsonNode parts){
        if(!parts.isArray()||parts.size()!=1||!parts.get(0).path("text").isString())throw Failure.bad("Expected one text Part");
        String result=parts.get(0).path("text").asText();
        if(result.length()>512)throw Failure.bad("Fixture result too large");
        return result;
    }
    private record Observed(String state,String task,String context,String remoteState,String kind,String result) {}
    private Observed parse(String source,String raw,Dispatch prior) {
        JsonNode n;
        try{n=json.readTree(raw);}catch(RuntimeException e){throw Failure.bad("Invalid remote JSON");}
        if(n==null||!n.isObject())throw Failure.bad("Invalid remote envelope");
        if("SEND".equals(source)){
            if(!(n.hasNonNull("task")^n.hasNonNull("message")))throw Failure.bad("Expected one Task or Message");
            if(n.hasNonNull("message")){
                JsonNode m=n.path("message");
                String context=val(m,"contextId");
                if(!"ROLE_AGENT".equals(val(m,"role"))||!id(val(m,"messageId"))||m.hasNonNull("taskId")||
                    (!context.isEmpty()&&!id(context)))throw Failure.bad("Invalid direct Message");
                return new Observed("COMPLETED",null,context.isEmpty()?null:context,"MESSAGE","MESSAGE",validText(m.path("parts")));
            }
            n=n.path("task");
        }
        String task=val(n,"id"),context=val(n,"contextId"),state=val(n.path("status"),"state");
        if(!id(task)||!id(context))throw Failure.bad("Missing remote task identity");
        if("GET".equals(source)&&(!task.equals(prior.remoteTaskId())||!context.equals(prior.contextId())))
            throw Failure.conflict("Remote task/context identity changed");
        if(Set.of("TASK_STATE_SUBMITTED","TASK_STATE_WORKING","TASK_STATE_INPUT_REQUIRED","TASK_STATE_AUTH_REQUIRED").contains(state))
            return new Observed("KNOWN",task,context,state,"TASK",null);
        if(Set.of("TASK_STATE_FAILED","TASK_STATE_CANCELED","TASK_STATE_REJECTED").contains(state))
            return new Observed("BLOCKED",task,context,state,"TASK",null);
        if(!"TASK_STATE_COMPLETED".equals(state))throw Failure.bad("Unsupported remote task state");
        JsonNode artifacts=n.path("artifacts");
        if(!artifacts.isArray()||artifacts.size()!=1||!id(val(artifacts.get(0),"artifactId")))throw Failure.bad("Expected one artifact");
        return new Observed("COMPLETED",task,context,state,"TASK",validText(artifacts.get(0).path("parts")));
    }
    public Dispatch observe(Principal worker,String attempt,Observe o,String registration) {
        if(o==null||o.responseJson()==null||o.responseJson().length()>65536||o.source()==null||!Set.of("SEND","GET").contains(o.source())||o.expectedRevision()<1||o.expectedRevision()==Long.MAX_VALUE)
            throw Failure.bad("Invalid observation");
        try{return tx.execute(s->{
            Attempt a=lock(worker,attempt,o.leaseEpoch(),true,registration);
            Dispatch prior=required(a.task());
            String digest=GraphService.hash(o.responseJson());
            var replay=db.query("SELECT digest,source FROM cp_a2a_observation WHERE control_task_id=? AND revision=?",
                (r,n)->List.of(r.getString(1),r.getString(2)),a.task(),o.expectedRevision()+1);
            if(!replay.isEmpty()&&replay.getFirst().equals(List.of(digest,o.source())))return prior;
            if(prior.revision()!=o.expectedRevision()||!("SEND".equals(o.source())?"UNKNOWN":"KNOWN").equals(prior.state()))
                throw Failure.conflict("Observation is stale or not permitted");
            Observed next=parse(o.source(),o.responseJson(),prior);
            if(next.result()!=null&&!GraphService.expected(a.capability(),a.seed(),graphs.work(a.task())).equals(next.result()))
                throw Failure.bad("Remote result does not match typed fixture contract");
            if(next.task()!=null&&Boolean.TRUE.equals(db.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM cp_a2a_interaction WHERE tenant_id=? AND remote_agent_id=? AND endpoint=?
                AND remote_task_id=? AND control_task_id<>?)
                """,Boolean.class,a.tenant(),prior.peerId(),prior.endpoint(),next.task(),a.task())))
                throw Failure.conflict("Remote task already bound");
            db.update("""
                UPDATE cp_a2a_dispatch SET state=?,revision=revision+1,remote_task_id=?,context_id=?,remote_state=?,response_kind=?,result=?
                WHERE control_task_id=?
                """,next.state(),next.task(),next.context(),next.remoteState(),next.kind(),next.result(),a.task());
            log(a,prior.revision()+1,o.source(),digest);
            return required(a.task());
        });}catch(DataIntegrityViolationException e){throw Failure.conflict("Remote task identity already bound");}
    }
    /** Same worker recovery only, after the old lease expires; never reissue SEND. */
    public Lease recover(Principal worker,String attempt,Recover r){
        if(r==null)throw Failure.bad("Lease epoch required");
        return tx.execute(s->{
            Attempt a=lock(worker,attempt,r.leaseEpoch(),false,null);
            Dispatch d=required(a.task());
            if(a.live()||!Set.of("KNOWN","COMPLETED").contains(d.state()))throw Failure.conflict("Recovery requires expired lease and known remote outcome");
            long epoch=a.epoch()+1,rev=a.taskRevision()+1;
            if("EXPIRED".equals(a.attemptStatus())){
                // Recovery response may have been lost: return the already-created successor.
                var successors=db.query("SELECT attempt_id FROM cp_attempt WHERE control_task_id=? AND lease_epoch=? AND worker_id=?",
                    (rs,n)->rs.getString(1),a.task(),epoch,a.worker());
                if(successors.size()!=1)throw Failure.conflict("Recovery successor unavailable");
                return lease(a,successors.getFirst(),epoch);
            }
            String next=UUID.randomUUID().toString();
            db.update("UPDATE cp_attempt SET status='EXPIRED' WHERE attempt_id=?",a.id());
            db.update("INSERT INTO cp_attempt(attempt_id,control_task_id,worker_id,lease_epoch,expires_at,status) VALUES (?,?,?,?,clock_timestamp()+interval '60 seconds','RUNNING')",
                next,a.task(),a.worker(),epoch);
            db.update("UPDATE cp_task SET revision=? WHERE control_task_id=?",rev,a.task());
            db.update("INSERT INTO cp_task_event(control_task_id,task_revision,event_type) VALUES (?,?,'RemoteObservationRebound')",a.task(),rev);
            return lease(a,next,epoch);
        });
    }
    private Lease lease(Attempt a,String next,long epoch) {
        return new Lease(next,a.task(),a.worker(),epoch,db.queryForObject("SELECT expires_at FROM cp_attempt WHERE attempt_id=?",OffsetDateTime.class,next).toInstant(),
            a.capability(),a.version(),a.seed(),graphs.work(a.task()));
    }
    /** Called under TaskService's existing attempt/task lock. Durable result must match exactly. */
    public void requireCompletion(String task,Completion c){
        if(c.a2aReceipt()==null)throw Failure.bad("Missing A2A receipt");
        Dispatch d=row(task);
        if(d==null||!"COMPLETED".equals(d.state()))throw Failure.conflict("Remote completion not durably observed");
        if(!d.completion(c.leaseEpoch()).equals(c))throw Failure.conflict("Completion differs from durable remote receipt");
    }
}
