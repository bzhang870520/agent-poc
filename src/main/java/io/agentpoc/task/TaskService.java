package io.agentpoc.task;

import io.agentpoc.domain.Contracts.*;
import io.agentpoc.a2a.A2ADispatchService;
import io.agentpoc.domain.Failure;
import io.agentpoc.graph.GraphService;
import io.agentpoc.governance.GovernanceService;
import tools.jackson.databind.ObjectMapper;
import io.agentpoc.policy.FixturePolicy;
import io.agentpoc.registry.FixtureRegistry;
import io.agentpoc.worker.WorkspaceDelegationStore;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.transaction.support.TransactionTemplate;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;

@Service
public class TaskService {
    private static final Pattern KEY = Pattern.compile("[A-Za-z0-9._:-]{1,128}");
    private static final Pattern INPUT = Pattern.compile("artifact://[A-Za-z0-9_-]{1,80}@v[1-9][0-9]{0,8}");
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final FixtureRegistry registry;
    private final FixturePolicy policy;
    private final GraphService graphs;
    private final ObjectMapper json;
    private final A2ADispatchService a2a;
    private final boolean managedM1Required;
    private final WorkspaceDelegationStore workspaceDelegations;

    public TaskService(JdbcTemplate db, TransactionTemplate tx, FixtureRegistry registry, FixturePolicy policy, GraphService graphs, ObjectMapper json,A2ADispatchService a2a,WorkspaceDelegationStore workspaceDelegations,
                       @Value("${poc.worker-gateway.required:true}") boolean managedM1Required) {
        this.db = db; this.tx = tx; this.registry = registry; this.policy = policy; this.graphs=graphs; this.json=json; this.a2a=a2a;this.managedM1Required=managedM1Required;this.workspaceDelegations=workspaceDelegations;
    }

    private record TaskRow(TaskView view, String tenant, String caller, String intentHash, String bindingRef) {}
    private record AttemptRow(String id, String taskId, String workerId, long epoch, Instant expiry, String status) {}
    private record AppliedEvent(long epoch, long seq, String hash, long revision) {}

    private static final RowMapper<TaskRow> TASK = (r,n) -> new TaskRow(
        new TaskView(r.getString("control_task_id"), TaskState.valueOf(r.getString("status")), r.getLong("revision"),
            r.getString("capability_id"), r.getString("capability_version"), r.getString("input_artifact_ref"),
            r.getString("resolution_evidence_id"), r.getString("artifact_id")),
        r.getString("tenant_id"), r.getString("caller_principal_id"), r.getString("intent_hash"), r.getString("binding_ref"));
    private static final RowMapper<AttemptRow> ATTEMPT = (r,n) -> new AttemptRow(
        r.getString("attempt_id"), r.getString("control_task_id"), r.getString("worker_id"), r.getLong("lease_epoch"),
        r.getObject("expires_at", OffsetDateTime.class).toInstant(), r.getString("status"));

    private static String id() { return UUID.randomUUID().toString(); }
    private static String hash(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }
    private static void validate(CreateTask r,String reservedPrefix) {
        if (r == null || r.requestedCapabilityId() == null || !KEY.matcher(r.requestedCapabilityId()).matches()
                || r.capabilityVersion() == null || !KEY.matcher(r.capabilityVersion()).matches()
                || r.inputArtifactRef() == null || !INPUT.matcher(r.inputArtifactRef()).matches()
                || r.submissionKey() == null || (reservedPrefix!=null ? !r.submissionKey().startsWith(reservedPrefix) : r.submissionKey().startsWith("internal:")) || !KEY.matcher(r.submissionKey()).matches()) {
            throw Failure.bad("Capability, version, synthetic artifact reference and submission key are required");
        }
    }

    public Admission admit(Principal caller, CreateTask request) {return admit(caller,request,null);}
    /** Internal gateway admission only; external native APIs cannot use the reserved key namespace. */
    public Admission admitFromGateway(Principal caller,CreateTask request){return admit(caller,request,"internal:a2a:");}
    /** Internal project admission: caller is the authenticated, explicitly assigned role agent. */
    public Admission admitFromProject(Principal caller,CreateTask request){return admit(caller,request,"internal:project:");}
    private Admission admit(Principal caller,CreateTask request,String reservedPrefix) {
        validate(request,reservedPrefix);
        policy.checkAdmission(caller);
        // Delimiter cannot appear in any validated field. Stable semantic identity independent of delivery.
        String intentHash = hash(request.requestedCapabilityId() + "\n" + request.capabilityVersion() + "\n" + request.inputArtifactRef());
        return tx.execute(s -> {
            // Fast replay path: preserves the original result even if registry implementation later changes.
            var existing = db.query("SELECT * FROM cp_task WHERE tenant_id=? AND caller_principal_id=? AND submission_key=?",
                TASK, caller.tenantId(), caller.principalId(), request.submissionKey());
            if (!existing.isEmpty()) return replay(existing.getFirst(), intentHash);
            var resolution = registry.resolve(request);
            String taskId = id();
            int inserted = db.update("""
                INSERT INTO cp_task(control_task_id,tenant_id,caller_principal_id,submission_key,intent_hash,
                                    capability_id,capability_version,input_artifact_ref,resolution_evidence_id,binding_ref,status,revision)
                VALUES (?,?,?,?,?,?,?,?,?,?,'ACCEPTED',1)
                ON CONFLICT (tenant_id,caller_principal_id,submission_key) DO NOTHING
                """,taskId,caller.tenantId(),caller.principalId(),request.submissionKey(),intentHash,
                resolution.capabilityId(),resolution.version(),request.inputArtifactRef(),resolution.evidenceId(),resolution.bindingRef());
            if (inserted == 0) {
                // A competing transaction won the unique key. PostgreSQL READ COMMITTED sees its committed row.
                TaskRow winner = db.query("SELECT * FROM cp_task WHERE tenant_id=? AND caller_principal_id=? AND submission_key=?",
                    TASK,caller.tenantId(),caller.principalId(),request.submissionKey()).getFirst();
                return replay(winner,intentHash);
            }
            db.update("INSERT INTO cp_dispatch(control_task_id) VALUES (?)",taskId);
            event(taskId,1,"TaskAccepted");
            return new Admission(load(taskId,false).view(),false);
        });
    }

    private Admission replay(TaskRow row, String intentHash) {
        if (!row.intentHash().equals(intentHash)) throw Failure.conflict("Submission key is already bound to a different intent");
        return new Admission(row.view(),true);
    }
    private TaskRow load(String taskId,boolean lock) {
        return db.query("SELECT * FROM cp_task WHERE control_task_id=?" + (lock ? " FOR UPDATE" : ""), TASK,taskId)
            .stream().findFirst().orElseThrow(Failure::missing);
    }
    private void owner(Principal caller,TaskRow task) {
        if (!caller.tenantId().equals(task.tenant()) || !caller.principalId().equals(task.caller())) throw Failure.missing();
    }
    public TaskView get(Principal caller,String taskId) {
        TaskRow task = load(taskId,false);
        owner(caller,task);
        return task.view();
    }
    private void event(String taskId,long revision,String event) {
        db.update("INSERT INTO cp_task_event(control_task_id,task_revision,event_type) VALUES (?,?,?)",taskId,revision,event);
    }

    public Optional<Lease> acquire(Principal worker,String profile) {
        if(managedM1Required&&List.of("m1","graph-v1").contains(profile))throw Failure.forbidden();
        return acquireFixture(worker,profile,"ANY",false);
    }
    /** Internal M9 gateway call; transaction joins the gateway's binding transaction. */
    public Optional<Lease> acquireManagedM1(Principal worker){return acquireFixture(worker,"m1","ANY",true);}
    public Optional<Lease> acquireManagedGraph(Principal worker,boolean remote){return acquireFixture(worker,"graph-v1",remote?"REMOTE":"LOCAL",true);}
    private Optional<Lease> acquireFixture(Principal worker,String profile,String route,boolean managed) {
        String binding=switch(profile){
            case "m1" -> FixtureRegistry.BINDING;
            case "graph-v1" -> GraphService.BINDING;
            case "governed-v1" -> GovernanceService.BINDING;
            default -> throw Failure.bad("Unknown fixture worker profile");
        };
        policy.checkExecution(worker,binding);
        return tx.execute(s -> {
            List<TaskRow> rows = db.query("""
                SELECT t.* FROM cp_task t JOIN cp_dispatch d USING(control_task_id)
                WHERE t.tenant_id=? AND t.binding_ref=? AND t.status='ACCEPTED' AND NOT d.consumed
                AND (?='ANY' OR (?='REMOTE' AND t.capability_id IN ('cap.analyze','cap.validate'))
                    OR (?='LOCAL' AND t.capability_id IN ('cap.prepare','cap.analyze-local','cap.combine')))
                AND NOT EXISTS(SELECT 1 FROM cp_graph_node n JOIN cp_plan_node p USING(graph_id,node_id)
                  JOIN cp_planning_catalog c USING(action_id) WHERE n.control_task_id=t.control_task_id AND (n.retired_revision IS NOT NULL OR NOT c.enabled OR c.revision<>p.catalog_revision))
                AND NOT EXISTS(SELECT 1 FROM cp_workspace_task_delegation td JOIN cp_workspace_delegation wd USING(delegation_id)
                    WHERE td.control_task_id=t.control_task_id AND (NOT ? OR wd.revoked_at IS NOT NULL OR wd.expires_at<=clock_timestamp()))
                ORDER BY d.created_at,t.control_task_id LIMIT 1 FOR UPDATE OF d SKIP LOCKED
                """,TASK,worker.tenantId(),binding,route,route,route,managed);
            if (rows.isEmpty()) return Optional.empty();
            TaskRow selected = rows.getFirst();
            policy.checkExecution(worker,selected.bindingRef());
            String taskId = selected.view().controlTaskId();
            TaskRow task=load(taskId,true);
            graphs.checkCurrentCapability(taskId);
            var delegated=workspaceDelegations.requireForTask(taskId);
            if(delegated!=null&&(!managed||!"m1".equals(profile)))throw Failure.forbidden();
            if (task.view().status()!=TaskState.ACCEPTED) throw Failure.conflict("Task is not claimable");
            String attemptId=id();
            long epoch=db.queryForObject("SELECT COALESCE(max(lease_epoch),0)+1 FROM cp_attempt WHERE control_task_id=?",Long.class,taskId);
            long revision=task.view().revision()+1;
            // Database clock is the lease source; M3 governed rebind explicitly expires the preceding attempt.
            db.update("""
                INSERT INTO cp_attempt(attempt_id,control_task_id,worker_id,lease_epoch,expires_at,status)
                VALUES (?,?,?,?,clock_timestamp() + interval '60 seconds','RUNNING')
                """,attemptId,taskId,worker.principalId(),epoch);
            int updated=db.update("UPDATE cp_task SET status='RUNNING',revision=? WHERE control_task_id=? AND revision=? AND status='ACCEPTED'",revision,taskId,task.view().revision());
            if(updated!=1) throw Failure.conflict("Task revision changed");
            db.update("UPDATE cp_dispatch SET consumed=true WHERE control_task_id=?",taskId);
            event(taskId,revision,"AttemptStarted");
            Instant expiry=db.queryForObject("SELECT expires_at FROM cp_attempt WHERE attempt_id=?",OffsetDateTime.class,attemptId).toInstant();
            return Optional.of(new Lease(attemptId,taskId,worker.principalId(),epoch,expiry,task.view().capabilityId(),
                task.view().capabilityVersion(),task.view().inputArtifactRef(),graphs.work(taskId)));
        });
    }

    public CompletionReceipt complete(Principal worker,String attemptId,Completion completion) {
        return complete(worker,attemptId,completion,null);
    }
    public CompletionReceipt completeManaged(Principal worker,String attemptId,Completion completion,String registrationId){
        if(registrationId==null)throw Failure.bad("Worker registration required");
        return complete(worker,attemptId,completion,registrationId);
    }
    private CompletionReceipt complete(Principal worker,String attemptId,Completion completion,String registrationId) {
        if (completion==null || completion.eventId()==null || !KEY.matcher(completion.eventId()).matches()
                || completion.leaseEpoch()<1 || completion.producerSequence()!=1 || completion.result()==null
                || completion.result().length()>512) throw Failure.bad("A valid fixture completion envelope is required");
        var governed=db.query("""
            SELECT t.tenant_id,a.worker_id FROM cp_attempt a JOIN cp_task t USING(control_task_id)
            WHERE a.attempt_id=? AND t.binding_ref=?
            """,(r,n)->List.of(r.getString(1),r.getString(2)),attemptId,GovernanceService.BINDING);
        if(!governed.isEmpty()){
            if(!governed.getFirst().equals(List.of(worker.tenantId(),worker.principalId())))throw Failure.missing();
            throw Failure.forbidden();
        }
        return tx.execute(s -> {
            AttemptRow attempt=db.query("SELECT * FROM cp_attempt WHERE attempt_id=? FOR UPDATE",ATTEMPT,attemptId)
                    .stream().findFirst().orElseThrow(Failure::missing);
            TaskRow task=load(attempt.taskId(),true);
            if (!worker.tenantId().equals(task.tenant()) || !worker.principalId().equals(attempt.workerId())) throw Failure.missing();
            policy.checkExecution(worker,task.bindingRef());
            var managed=db.query("SELECT registration_id FROM cp_worker_execution_binding WHERE attempt_id=?",(r,n)->r.getString(1),attemptId);
            if(managed.isEmpty()?registrationId!=null:!managed.getFirst().equals(registrationId))throw Failure.forbidden();
            String resultHash=hash(completion.a2aReceipt()==null ? completion.result() : completion.result()+"\n"+json.writeValueAsString(completion.a2aReceipt()));
            var prior=db.query("SELECT lease_epoch,producer_seq,result_hash,applied_revision FROM cp_runtime_event WHERE attempt_id=? AND event_id=?",
                (r,n)->new AppliedEvent(r.getLong(1),r.getLong(2),r.getString(3),r.getLong(4)),attemptId,completion.eventId());
            if(!prior.isEmpty()){
                AppliedEvent applied=prior.getFirst();
                if(applied.epoch()!=completion.leaseEpoch() || applied.seq()!=completion.producerSequence() || !applied.hash().equals(resultHash))
                    throw Failure.conflict("Event identity reused with different contents");
                return new CompletionReceipt(attempt.taskId(),attemptId,applied.revision(),true);
            }
            // A managed registration must also be live/current at intake. Exact historical event replay above is read-only.
            if(registrationId!=null&&!Boolean.TRUE.equals(db.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM cp_worker_registration r JOIN cp_worker_slot s
                  ON r.tenant_id=s.tenant_id AND r.worker_id=s.worker_id
                  WHERE r.registration_id=? AND r.tenant_id=? AND r.worker_id=?
                    AND s.current_registration_id=r.registration_id AND r.expires_at>clock_timestamp())
                """,Boolean.class,registrationId,worker.tenantId(),worker.principalId())))throw Failure.conflict("Worker registration is stale");
            // Never accept a new event from a stale lease. Database clock controls expiry.
            Boolean live=db.queryForObject("SELECT expires_at > clock_timestamp() FROM cp_attempt WHERE attempt_id=?",Boolean.class,attemptId);
            if (!Boolean.TRUE.equals(live) || completion.leaseEpoch()!=attempt.epoch()
                    || !"RUNNING".equals(attempt.status()) || task.view().status()!=TaskState.RUNNING) {
                throw Failure.conflict("Attempt or lease is stale");
            }
            // A new completion under delegated workspace access must still have live authorization.
            // Exact historical receipt replay above emits no new result or business effect.
            workspaceDelegations.requireForTask(attempt.taskId());
            // Real M1 result contract is synthetic, read-only and deterministic; not a business side effect.
            graphs.checkCurrentCapability(attempt.taskId());
            GraphWork graphWork=graphs.work(attempt.taskId());
            String expected=graphWork==null ? FixtureRegistry.expectedResult(task.view().inputArtifactRef())
                : GraphService.expected(task.view().capabilityId(),task.view().inputArtifactRef(),graphWork);
            if(!expected.equals(completion.result()))
                throw Failure.bad("Result does not satisfy fixture output contract");
            if(graphWork!=null && GraphService.remote(task.view().capabilityId())) a2a.requireCompletion(attempt.taskId(),completion);
            if(graphWork!=null) graphs.recordRemote(attempt.taskId(),task.tenant(),task.view().capabilityId(),completion.a2aReceipt());
            else if(completion.a2aReceipt()!=null) throw Failure.bad("Unexpected A2A report");
            long revision=task.view().revision()+1;
            String artifactId="result-"+attempt.taskId();
            db.update("INSERT INTO cp_artifact(artifact_id,control_task_id,version,contents) VALUES (?,?,1,?)",
                artifactId,attempt.taskId(),completion.result());
            db.update("INSERT INTO cp_runtime_event(attempt_id,event_id,producer_seq,lease_epoch,result_hash,applied_revision) VALUES (?,?,?,?,?,?)",
                attemptId,completion.eventId(),completion.producerSequence(),completion.leaseEpoch(),resultHash,revision);
            db.update("UPDATE cp_attempt SET status='SUCCEEDED' WHERE attempt_id=?",attemptId);
            int updated=db.update("UPDATE cp_task SET status='COMPLETED',revision=?,artifact_id=? WHERE control_task_id=? AND status='RUNNING' AND revision=?",
                revision,artifactId,attempt.taskId(),task.view().revision());
            if(updated!=1) throw Failure.conflict("Task revision changed");
            event(attempt.taskId(),revision,"TaskCompleted");
            if(!graphs.childCompleted(attempt.taskId(),completion.result()))
                db.update("INSERT INTO cp_inbox(delivery_id,control_task_id,artifact_id) VALUES (?,?,?)",id(),attempt.taskId(),artifactId);
            return new CompletionReceipt(attempt.taskId(),attemptId,revision,false);
        });
    }

    public ArtifactView artifact(Principal caller,String artifactId) {
        return db.query("""
            SELECT a.* FROM cp_artifact a JOIN cp_task t USING(control_task_id)
            WHERE t.tenant_id=? AND t.caller_principal_id=? AND a.artifact_id=?
            """,(r,n)->new ArtifactView(r.getString("artifact_id"),r.getInt("version"),r.getString("contents")),
            caller.tenantId(),caller.principalId(),artifactId).stream().findFirst().orElseThrow(Failure::missing);
    }
    private static final RowMapper<InboxResult> INBOX=(r,n)->new InboxResult(r.getString("delivery_id"),r.getString("control_task_id"),r.getString("artifact_id"),r.getBoolean("acknowledged"));
    public List<InboxResult> inbox(Principal caller) {
        return db.query("""
            SELECT i.* FROM cp_inbox i JOIN cp_task t USING(control_task_id)
            WHERE t.tenant_id=? AND t.caller_principal_id=? ORDER BY i.delivery_id
            """,INBOX,caller.tenantId(),caller.principalId());
    }
    public InboxResult acknowledge(Principal caller,String deliveryId) {
        return tx.execute(s -> {
            int count=db.update("""
                UPDATE cp_inbox i SET acknowledged=true FROM cp_task t
                WHERE i.control_task_id=t.control_task_id AND i.delivery_id=? AND t.tenant_id=? AND t.caller_principal_id=?
                """,deliveryId,caller.tenantId(),caller.principalId());
            if(count!=1) throw Failure.missing();
            return db.query("SELECT * FROM cp_inbox WHERE delivery_id=?",INBOX,deliveryId).getFirst();
        });
    }
}
