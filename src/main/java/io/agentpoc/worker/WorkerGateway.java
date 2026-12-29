package io.agentpoc.worker;

import io.agentpoc.domain.Contracts.*;
import io.agentpoc.worker.CheckpointContract.*;
import io.agentpoc.worker.WorkspaceContract.*;
import io.agentpoc.worker.WorkspaceDelegationContract.*;
import io.agentpoc.domain.Failure;
import io.agentpoc.registry.FixtureRegistry;
import io.agentpoc.graph.GraphService;
import io.agentpoc.policy.FixturePolicy;
import io.agentpoc.task.TaskService;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.*;

/** Registered pull Worker Gateway; model-free read-only validation slice. No generic reclaim of governed or A2A effects. */
@Service
public class WorkerGateway {
    public static final String WORKER_TYPE="TOOL_EXECUTOR";
    public static final String DIRECT="IN_PROCESS_TOOL", PROCESS="JAVA_SUBPROCESS", HARNESS="AGENTSCOPE_HARNESS", REMOTE="A2A_OUTBOUND", DSH="DSH_HARNESS";
    public static final String VERSION="1.0.0", HARNESS_VERSION="2.0.5", DSH_VERSION="0.4.0-rc.1", PROFILE="read-only-validation@1", LOCAL_GRAPH="graph-local@1", REMOTE_GRAPH="graph-a2a@1";
    public record Register(String instanceKey,String runtimeKind,String runtimeVersion) {}
    public record Heartbeat(long sequence) {}
    public record Claim(String claimKey,String runtimeProfile) {public Claim(String claimKey){this(claimKey,null);}}
    public record Reclaim(String claimKey,String previousAttemptId,long expectedLeaseEpoch) {}
    public record LeaseHeartbeat(long leaseEpoch,long sequence) {}
    public record Release(long leaseEpoch) {}
    public record Registration(String registrationId,String workerId,long generation,String instanceKey,String runtimeKind,
                               String runtimeVersion,long heartbeatSequence,Instant expiresAt,String runtimeProfile,String workerType,boolean live,List<String> supportedProfiles) {}
    public record Binding(String bindingId,String registrationId,String sessionId,String workspaceId,String workspaceAccess,
                          String runtimeProfile,String runtimeKind,String runtimeVersion,String workerType,String recoveryMode,String previousAttemptId,
                          long workspaceRevision,Descriptor resumeCheckpoint,String workspaceDelegationId) {}
    public record ManagedLease(Lease lease,Binding binding,boolean replayed) {}
    public record LeaseStatus(String attemptId,long leaseEpoch,long heartbeatSequence,Instant expiresAt,String state) {}
    private record Reg(String id,String tenant,String worker,long generation,String instance,String kind,String version,
                       long sequence,Instant expiry,boolean live) {}
    private record Work(String attempt,String task,String worker,long epoch,Instant expires,String status,boolean live,
                        String tenant,String caller,String capability,String version,String seed,String taskStatus,long revision,
                        String registration,String session,long heartbeatSeq,String bindingRef) {}
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final TaskService tasks;
    private final GraphService graphs;
    private final FixturePolicy policy;
    private final WorkspaceStore workspaces;
    private final WorkspaceDelegationStore workspaceDelegations;
    public WorkerGateway(JdbcTemplate db,TransactionTemplate tx,TaskService tasks,FixturePolicy policy,GraphService graphs,WorkspaceStore workspaces,WorkspaceDelegationStore workspaceDelegations){
        this.db=db;this.tx=tx;this.tasks=tasks;this.policy=policy;this.graphs=graphs;this.workspaces=workspaces;this.workspaceDelegations=workspaceDelegations;
    }
    private static String id(){return UUID.randomUUID().toString();}
    private static boolean key(String x){return x!=null&&x.matches("[A-Za-z0-9._:-]{1,128}");}
    private static Instant instant(java.sql.ResultSet r,String field)throws java.sql.SQLException{return r.getObject(field,OffsetDateTime.class).toInstant();}
    private static final RowMapper<Reg> REG=(r,n)->new Reg(r.getString("registration_id"),r.getString("tenant_id"),r.getString("worker_id"),
        r.getLong("generation"),r.getString("instance_key"),r.getString("runtime_kind"),r.getString("runtime_version"),
        r.getLong("heartbeat_seq"),instant(r,"expires_at"),r.getBoolean("live"));
    private static String approvedKind(Principal worker){
        return switch(worker.principalId()){case "worker-01"->DIRECT;case "worker-02"->PROCESS;case "worker-03"->HARNESS;case "worker-04"->REMOTE;case "worker-05"->DSH;default->throw Failure.forbidden();};
    }
    private static List<String> profiles(String kind){return switch(kind){
        case DIRECT -> List.of(PROFILE,LOCAL_GRAPH);case PROCESS -> List.of(PROFILE);
        case HARNESS,DSH -> List.of(LOCAL_GRAPH);case REMOTE -> List.of(REMOTE_GRAPH);default -> throw Failure.forbidden();
    };}
    private static String workerType(String kind){return switch(kind){case HARNESS,REMOTE,DSH -> "GENERAL_AGENT";default -> WORKER_TYPE;};}
    public static String runtimeVersion(String kind){return switch(kind){case HARNESS -> HARNESS_VERSION;case DSH -> DSH_VERSION;default -> VERSION;};}
    private void checkWorker(Principal worker){policy.checkExecution(worker,FixtureRegistry.BINDING);approvedKind(worker);}
    private String lockSlot(Principal worker,boolean create){
        checkWorker(worker);
        if(create)db.update("INSERT INTO cp_worker_slot(tenant_id,worker_id) VALUES (?,?) ON CONFLICT DO NOTHING",worker.tenantId(),worker.principalId());
        var rows=db.query("SELECT COALESCE(current_registration_id,'') FROM cp_worker_slot WHERE tenant_id=? AND worker_id=? FOR UPDATE",
            (r,n)->r.getString(1),worker.tenantId(),worker.principalId());
        if(rows.isEmpty())throw Failure.missing();
        return rows.getFirst();
    }
    private Reg getReg(String id,boolean share){
        return db.query("SELECT *,expires_at>clock_timestamp() AS live FROM cp_worker_registration WHERE registration_id=?"+(share?" FOR SHARE":""),
            REG,id).stream().findFirst().orElseThrow(Failure::missing);
    }
    private Reg current(Principal worker,String id){
        String current=lockSlot(worker,false);
        Reg r=getReg(id,false);
        if(!worker.tenantId().equals(r.tenant())||!worker.principalId().equals(r.worker()))throw Failure.missing();
        if(!current.equals(id)||!r.live())throw Failure.conflict("Worker registration expired or superseded");
        return r;
    }
    private static Registration view(Reg r){return new Registration(r.id(),r.worker(),r.generation(),r.instance(),r.kind(),r.version(),
        r.sequence(),r.expiry(),profiles(r.kind()).getFirst(),workerType(r.kind()),r.live(),profiles(r.kind()));}
    public Registration register(Principal worker,Register b){
        if(b==null||!key(b.instanceKey())||b.runtimeKind()==null||!runtimeVersion(b.runtimeKind()).equals(b.runtimeVersion()))throw Failure.bad("Invalid fixture runtime registration");
        checkWorker(worker);
        if(!approvedKind(worker).equals(b.runtimeKind()))throw Failure.forbidden();
        return tx.execute(s->{
            String head=lockSlot(worker,true);Reg prior=head.isEmpty()?null:getReg(head,false);
            var same=db.query("SELECT *,expires_at>clock_timestamp() AS live FROM cp_worker_registration WHERE tenant_id=? AND worker_id=? AND instance_key=?",
                REG,worker.tenantId(),worker.principalId(),b.instanceKey());
            if(!same.isEmpty()){
                Reg r=same.getFirst();
                if(!head.equals(r.id())||!r.live()||!r.kind().equals(b.runtimeKind())||!r.version().equals(b.runtimeVersion()))
                    throw Failure.conflict("Worker instance expired, changed or superseded; use a fresh instance key");
                return view(r); // registration replay does not renew liveness
            }
            if(prior!=null&&prior.live())throw Failure.conflict("Previous Worker registration still live");
            String registration=id();long generation=prior==null?1:prior.generation()+1;
            db.update("""
                INSERT INTO cp_worker_registration(registration_id,tenant_id,worker_id,generation,instance_key,runtime_kind,runtime_version,expires_at)
                VALUES (?,?,?,?,?,?,?,clock_timestamp()+interval '60 seconds')
                """,registration,worker.tenantId(),worker.principalId(),generation,b.instanceKey(),b.runtimeKind(),b.runtimeVersion());
            db.update("UPDATE cp_worker_slot SET current_registration_id=? WHERE tenant_id=? AND worker_id=?",
                registration,worker.tenantId(),worker.principalId());
            return view(getReg(registration,false));
        });
    }
    public Registration heartbeat(Principal worker,String registration,Heartbeat beat){
        if(beat==null||beat.sequence()<1)throw Failure.bad("Positive heartbeat sequence required");
        return tx.execute(s->{
            Reg r=current(worker,registration);
            if(beat.sequence()==r.sequence())return view(r);
            if(beat.sequence()!=r.sequence()+1)throw Failure.conflict("Worker heartbeat sequence gap");
            int changed=db.update("""
                UPDATE cp_worker_registration SET heartbeat_seq=?,expires_at=clock_timestamp()+interval '60 seconds'
                WHERE registration_id=? AND expires_at>clock_timestamp()
                """,beat.sequence(),registration);
            if(changed!=1)throw Failure.conflict("Worker registration expired");
            return view(getReg(registration,false));
        });
    }
    private void capacity(Reg r){
        // Expired logical leases cannot authorize execution and do not occupy capacity.
        if(Boolean.TRUE.equals(db.queryForObject("""
            SELECT EXISTS(SELECT 1 FROM cp_worker_execution_binding b JOIN cp_attempt a USING(attempt_id)
                WHERE b.registration_id=? AND a.status='RUNNING' AND a.expires_at>clock_timestamp())
            """,Boolean.class,r.id())))throw Failure.conflict("Worker logical capacity exhausted (one live lease)");
    }
    private static final String WORK_SELECT="""
        SELECT a.attempt_id,a.control_task_id,a.worker_id,a.lease_epoch,a.expires_at,a.status,
               a.expires_at>clock_timestamp() AS live,t.tenant_id,t.caller_principal_id,t.capability_id,t.capability_version,
               t.input_artifact_ref,t.status AS task_status,t.revision,t.binding_ref,b.registration_id,b.session_id,b.heartbeat_seq
        FROM cp_attempt a JOIN cp_task t USING(control_task_id) JOIN cp_worker_execution_binding b USING(attempt_id)
        """;
    private static final RowMapper<Work> WORK=(r,n)->new Work(r.getString("attempt_id"),r.getString("control_task_id"),r.getString("worker_id"),
        r.getLong("lease_epoch"),instant(r,"expires_at"),r.getString("status"),r.getBoolean("live"),r.getString("tenant_id"),
        r.getString("caller_principal_id"),r.getString("capability_id"),r.getString("capability_version"),r.getString("input_artifact_ref"),
        r.getString("task_status"),r.getLong("revision"),r.getString("registration_id"),r.getString("session_id"),
        r.getLong("heartbeat_seq"),r.getString("binding_ref"));
    private Work work(String attempt,boolean lock){
        if(lock){
            // Same lock order as TaskService.complete: attempt, then Task.
            if(db.query("SELECT attempt_id FROM cp_attempt WHERE attempt_id=? FOR UPDATE",(r,n)->r.getString(1),attempt).isEmpty())
                throw Failure.missing();
            db.query("SELECT t.control_task_id FROM cp_task t JOIN cp_attempt a USING(control_task_id) WHERE a.attempt_id=? FOR UPDATE OF t",
                (r,n)->r.getString(1),attempt);
        }
        return db.query(WORK_SELECT+" WHERE a.attempt_id=?",WORK,attempt).stream().findFirst().orElseThrow(Failure::missing);
    }
    private Binding binding(String attempt){return db.query("""
        SELECT b.*,s.workspace_id,w.access_mode,td.delegation_id AS workspace_delegation_id
        FROM cp_worker_execution_binding b JOIN cp_runtime_session s USING(session_id)
        JOIN cp_workspace w USING(workspace_id) LEFT JOIN cp_workspace_task_delegation td ON td.control_task_id=s.control_task_id
        WHERE b.attempt_id=?
        """,(r,n)->new Binding(r.getString("binding_id"),r.getString("registration_id"),r.getString("session_id"),
        r.getString("workspace_id"),r.getString("access_mode"),r.getString("runtime_profile"),r.getString("runtime_kind"),
        r.getString("runtime_version"),workerType(r.getString("runtime_kind")),r.getString("recovery_mode"),r.getString("previous_attempt_id"),r.getLong("workspace_revision"),
        descriptor(r.getString("resume_checkpoint_id")),r.getString("workspace_delegation_id")),attempt).getFirst();}
    private ManagedLease envelope(String attempt,boolean replayed){
        Work w=work(attempt,false);
        return new ManagedLease(new Lease(w.attempt(),w.task(),w.worker(),w.epoch(),w.expires(),w.capability(),w.version(),w.seed(),graphs.work(w.task())),binding(attempt),replayed);
    }
    private String claimReplay(Reg r,String claim){
        return db.query("SELECT attempt_id FROM cp_worker_execution_binding WHERE registration_id=? AND claim_key=?",
            (rs,n)->rs.getString(1),r.id(),claim).stream().findFirst().orElse(null);
    }
    private void bind(Reg r,String attempt,String session,String claim,String previous,String profile,String recovery,long workspaceRevision,String checkpoint){
        db.update("""
            INSERT INTO cp_worker_execution_binding(binding_id,attempt_id,registration_id,session_id,claim_key,previous_attempt_id,
                runtime_profile,runtime_kind,runtime_version,recovery_mode,workspace_revision,resume_checkpoint_id) VALUES (?,?,?,?,?,?,?,?,?,?,?,?)
            """,id(),attempt,r.id(),session,claim,previous,profile,r.kind(),r.version(),recovery,workspaceRevision,checkpoint);
    }
    public Optional<ManagedLease> acquire(Principal worker,String registration,Claim claim){
        if(claim==null||!key(claim.claimKey()))throw Failure.bad("Valid claimKey required");
        return tx.execute(s->{
            Reg r=current(worker,registration);
            String profile=claim.runtimeProfile()==null?profiles(r.kind()).getFirst():claim.runtimeProfile();
            if(!profiles(r.kind()).contains(profile))throw Failure.forbidden();
            String replay=claimReplay(r,claim.claimKey());
            if(replay!=null){
                if(binding(replay).previousAttemptId()!=null||!profile.equals(binding(replay).runtimeProfile()))throw Failure.conflict("claimKey was used for another operation or profile");
                workspaceDelegations.requireForTask(work(replay,false).task());
                return Optional.of(envelope(replay,true));
            }
            capacity(r);
            Optional<Lease> leased=PROFILE.equals(profile)?tasks.acquireManagedM1(worker):tasks.acquireManagedGraph(worker,REMOTE_GRAPH.equals(profile));
            if(leased.isEmpty())return Optional.empty();
            Lease l=leased.get();
            var task=db.queryForMap("SELECT caller_principal_id,input_artifact_ref FROM cp_task WHERE control_task_id=?",l.controlTaskId());
            Delegation delegated=workspaceDelegations.requireForTask(l.controlTaskId());
            String workspace;long selectedRevision;
            if(delegated!=null){
                if(!PROFILE.equals(profile)||!Objects.equals(task.get("input_artifact_ref"),workspaceDelegations.seed(delegated)))
                    throw Failure.forbidden();
                workspace=delegated.workspaceId();selectedRevision=delegated.snapshotRevision();
            }else{
                db.update("""
                    INSERT INTO cp_workspace(workspace_id,tenant_id,owner_principal_id,seed_artifact_ref,access_mode)
                    VALUES (?,?,?,?,'READ_ONLY') ON CONFLICT(tenant_id,owner_principal_id,seed_artifact_ref) DO NOTHING
                    """,id(),r.tenant(),task.get("caller_principal_id"),task.get("input_artifact_ref"));
                workspace=db.queryForObject("SELECT workspace_id FROM cp_workspace WHERE tenant_id=? AND owner_principal_id=? AND seed_artifact_ref=?",
                    String.class,r.tenant(),task.get("caller_principal_id"),task.get("input_artifact_ref"));
                workspaces.initialize(workspace);selectedRevision=workspaceRevision(workspace);
            }
            String session=id();
            db.update("INSERT INTO cp_runtime_session(session_id,control_task_id,workspace_id,context_format) VALUES (?,?,?,'fixture-input-v1')",
                session,l.controlTaskId(),workspace);
            bind(r,l.attemptId(),session,claim.claimKey(),null,profile,"FRESH",selectedRevision,null);
            if(!getReg(r.id(),false).live())throw Failure.conflict("Registration expired during acquisition");
            return Optional.of(envelope(l.attemptId(),false));
        });
    }
    private static void owner(Principal worker,Reg r,Work w,long epoch){
        if(!worker.tenantId().equals(w.tenant())||!worker.principalId().equals(w.worker())||!r.id().equals(w.registration()))
            throw Failure.missing();
        if(w.epoch()!=epoch)throw Failure.conflict("Lease epoch changed");
    }
    private static LeaseStatus status(Work w){return new LeaseStatus(w.attempt(),w.epoch(),w.heartbeatSeq(),w.expires(),
        "RUNNING".equals(w.status())&&!w.live()?"EXPIRED":w.status());}
    public LeaseStatus heartbeatLease(Principal worker,String registration,String attempt,LeaseHeartbeat beat){
        if(beat==null||beat.sequence()<1||beat.leaseEpoch()<1)throw Failure.bad("Invalid lease heartbeat");
        return tx.execute(s->{
            Reg r=current(worker,registration);Work w=work(attempt,true);owner(worker,r,w,beat.leaseEpoch());
            if(!w.live()||!"RUNNING".equals(w.status())||!"RUNNING".equals(w.taskStatus()))throw Failure.conflict("Lease expired or closed");
            workspaceDelegations.requireForTask(w.task());
            if(beat.sequence()==w.heartbeatSeq())return status(w);
            if(beat.sequence()!=w.heartbeatSeq()+1)throw Failure.conflict("Execution heartbeat sequence gap");
            if(!getReg(r.id(),false).live())throw Failure.conflict("Worker registration expired");
            int changed=db.update("UPDATE cp_attempt SET expires_at=clock_timestamp()+interval '60 seconds' WHERE attempt_id=? AND expires_at>clock_timestamp()",attempt);
            if(changed!=1)throw Failure.conflict("Lease expired during heartbeat");
            db.update("UPDATE cp_worker_execution_binding SET heartbeat_seq=? WHERE attempt_id=?",beat.sequence(),attempt);
            return status(work(attempt,false));
        });
    }
    /** Read-only control signal. A matching live registration may observe a closed attempt without renewing it. */
    public LeaseStatus executionStatus(Principal worker,String registration,String attempt,long epoch){
        if(epoch<1)throw Failure.bad("Lease epoch required");
        return tx.execute(s->{
            Reg r=current(worker,registration);Work w=work(attempt,true);owner(worker,r,w,epoch);
            LeaseStatus view=status(w);
            if("RUNNING".equals(view.state())){
                Delegation d=workspaceDelegations.forTask(w.task());
                if(d!=null&&!"ACTIVE".equals(d.state()))
                    return new LeaseStatus(w.attempt(),w.epoch(),w.heartbeatSeq(),w.expires(),"AUTHORITY_LOST");
            }
            return view;
        });
    }
    public LeaseStatus release(Principal worker,String registration,String attempt,Release r){
        if(r==null||r.leaseEpoch()<1)throw Failure.bad("Lease epoch required");
        return tx.execute(s->{
            Reg workerReg=current(worker,registration);Work w=work(attempt,true);owner(worker,workerReg,w,r.leaseEpoch());
            // Release does not destroy Session/Workspace and never proves arbitrary external effects stopped.
            if(w.live()&&"RUNNING".equals(w.status()))db.update("UPDATE cp_attempt SET expires_at=clock_timestamp() WHERE attempt_id=?",attempt);
            return status(work(attempt,false));
        });
    }
    public ManagedLease reclaim(Principal worker,String registration,Reclaim claim){
        if(claim==null||!key(claim.claimKey())||!key(claim.previousAttemptId())||claim.expectedLeaseEpoch()<1||claim.expectedLeaseEpoch()==Long.MAX_VALUE)
            throw Failure.bad("Valid reclaim request required");
        return tx.execute(s->{
            Reg r=current(worker,registration);
            String replay=claimReplay(r,claim.claimKey());
            if(replay!=null){
                if(!claim.previousAttemptId().equals(binding(replay).previousAttemptId())||
                    envelope(replay,true).lease().leaseEpoch()!=claim.expectedLeaseEpoch()+1)
                    throw Failure.conflict("claimKey bound to another recovery");
                workspaceDelegations.requireForTask(work(replay,false).task());
                return envelope(replay,true);
            }
            Work old=work(claim.previousAttemptId(),true);
            if(!r.tenant().equals(old.tenant()))throw Failure.missing();
            Binding oldBinding=binding(old.attempt());
            String profile=oldBinding.runtimeProfile();
            if(!profiles(r.kind()).contains(profile)||!FixtureRegistry.VERSION.equals(old.version()))throw Failure.forbidden();
            String recovery="REBUILD_FROM_IMMUTABLE_INPUT";
            if(PROFILE.equals(profile)){
                if(!FixtureRegistry.BINDING.equals(old.bindingRef())||!FixtureRegistry.CAPABILITY.equals(old.capability()))throw Failure.forbidden();
            }else if(LOCAL_GRAPH.equals(profile)){
                if(!GraphService.BINDING.equals(old.bindingRef())||!Set.of(GraphService.PREPARE,GraphService.ANALYZE_LOCAL,GraphService.COMBINE).contains(old.capability()))
                    throw Failure.forbidden();
                graphs.checkCurrentCapability(old.task());
            }else if(REMOTE_GRAPH.equals(profile)){
                if(!GraphService.BINDING.equals(old.bindingRef())||!GraphService.remote(old.capability()))throw Failure.forbidden();
                var observed=db.query("SELECT state FROM cp_a2a_dispatch WHERE control_task_id=?",(rs,n)->rs.getString(1),old.task());
                if(observed.isEmpty()||!Set.of("KNOWN","COMPLETED").contains(observed.getFirst()))
                    throw Failure.conflict("Remote dispatch unknown, blocked, or not journaled; reconcile before reclaim");
                recovery="REMOTE_OBSERVE_ONLY";
            }else throw Failure.forbidden();
            Reg oldReg=getReg(old.registration(),true);
            if(old.epoch()!=claim.expectedLeaseEpoch()||!"RUNNING".equals(old.status())||!"RUNNING".equals(old.taskStatus())||
                (old.live()&&oldReg.live()))throw Failure.conflict("Previous attempt not expired or no longer current");
            capacity(r);
            Delegation delegated=boundDelegation(old,oldBinding);
            long workspaceRevision=delegated==null?workspaceRevision(oldBinding.workspaceId()):delegated.snapshotRevision();
            Descriptor prior=checkpointForAttempt(old.attempt());
            String checkpoint=null;
            if(LOCAL_GRAPH.equals(profile)&&prior!=null&&old.attempt().equals(prior.sourceAttemptId())&&old.epoch()==prior.leaseEpoch()
                && compatible(prior,r,oldBinding,workspaceRevision,envelope(old.attempt(),false).lease())){
                recovery=CheckpointContract.RESUME;checkpoint=prior.checkpointId();
            }
            if(!getReg(r.id(),false).live())throw Failure.conflict("Replacement registration expired");
            String attempt=id();long epoch=old.epoch()+1,revision=old.revision()+1;
            db.update("UPDATE cp_attempt SET status='EXPIRED' WHERE attempt_id=?",old.attempt());
            db.update("INSERT INTO cp_attempt(attempt_id,control_task_id,worker_id,lease_epoch,expires_at,status) VALUES (?,?,?,?,clock_timestamp()+interval '60 seconds','RUNNING')",
                attempt,old.task(),r.worker(),epoch);
            db.update("UPDATE cp_task SET revision=? WHERE control_task_id=?",revision,old.task());
            db.update("INSERT INTO cp_task_event(control_task_id,task_revision,event_type) VALUES (?,?,'WorkerRebound')",old.task(),revision);
            bind(r,attempt,old.session(),claim.claimKey(),old.attempt(),profile,recovery,workspaceRevision,checkpoint);
            return envelope(attempt,false);
        });
    }
    private long workspaceRevision(String workspace){
        return db.queryForObject("SELECT revision FROM cp_workspace WHERE workspace_id=? FOR SHARE",Long.class,workspace);
    }
    private static final RowMapper<Descriptor> CHECKPOINT=(r,n)->new Descriptor(r.getString("checkpoint_id"),r.getString("attempt_id"),
        r.getLong("lease_epoch"),r.getString("session_id"),r.getString("control_task_id"),r.getString("workspace_id"),
        r.getLong("workspace_revision"),r.getString("runtime_kind"),r.getString("runtime_version"),r.getString("format"),
        r.getString("input_digest"),r.getString("content_digest"));
    private Descriptor descriptor(String checkpoint){
        if(checkpoint==null)return null;
        return db.query("SELECT * FROM cp_session_checkpoint WHERE checkpoint_id=?",CHECKPOINT,checkpoint)
            .stream().findFirst().orElseThrow(Failure::missing);
    }
    private Descriptor checkpointForAttempt(String attempt){
        return db.query("SELECT * FROM cp_session_checkpoint WHERE attempt_id=?",CHECKPOINT,attempt).stream().findFirst().orElse(null);
    }
    private static boolean compatible(Descriptor c,Reg r,Binding b,long revision,Lease l){
        return CheckpointContract.supports(r.kind(),r.version(),c.format())&&r.kind().equals(c.runtimeKind())&&r.version().equals(c.runtimeVersion())
            &&c.sessionId().equals(b.sessionId())&&c.controlTaskId().equals(l.controlTaskId())&&c.workspaceId().equals(b.workspaceId())
            &&c.workspaceRevision()==revision&&c.inputDigest().equals(CheckpointContract.inputDigest(l));
    }
    private void requireLiveExecutionLease(Reg r,Work w){
        if(!w.live()||!"RUNNING".equals(w.status())||!"RUNNING".equals(w.taskStatus())||!getReg(r.id(),false).live())
            throw Failure.conflict("Execution lease expired or closed");
    }
    public Descriptor publishCheckpoint(Principal worker,String registration,String attempt,Publish request){
        if(request==null||request.leaseEpoch()<1||request.workspaceRevision()<1||!CheckpointContract.FORMAT.equals(request.format()))
            throw Failure.bad("Unsupported checkpoint request or format");
        final byte[] content;
        try{content=CheckpointContract.decode(request.contentBase64(),request.contentDigest());}
        catch(IllegalArgumentException e){throw Failure.bad("Invalid checkpoint bytes or digest");}
        return tx.execute(s->{
            Reg r=current(worker,registration);Work w=work(attempt,true);owner(worker,r,w,request.leaseEpoch());
            requireLiveExecutionLease(r,w);
            Binding b=binding(attempt);
            if(!LOCAL_GRAPH.equals(b.runtimeProfile())||!CheckpointContract.supports(r.kind(),r.version(),request.format())
                ||!GraphService.BINDING.equals(w.bindingRef())||!Set.of(GraphService.PREPARE,GraphService.ANALYZE_LOCAL,GraphService.COMBINE).contains(w.capability()))
                throw Failure.forbidden();
            graphs.checkCurrentCapability(w.task());
            long revision=workspaceRevision(b.workspaceId());
            if(revision!=b.workspaceRevision()||revision!=request.workspaceRevision())throw Failure.conflict("Workspace revision changed");
            String input=CheckpointContract.inputDigest(envelope(attempt,false).lease());
            Descriptor existing=checkpointForAttempt(attempt);
            if(existing!=null){
                if(!existing.contentDigest().equals(request.contentDigest())||!existing.inputDigest().equals(input)
                    ||existing.workspaceRevision()!=revision)throw Failure.conflict("Checkpoint already committed with different content");
                return existing;
            }
            String checkpoint=id();
            requireLiveExecutionLease(r,work(attempt,false));
            db.update("""
                INSERT INTO cp_session_checkpoint(checkpoint_id,attempt_id,session_id,control_task_id,workspace_id,workspace_revision,
                  lease_epoch,runtime_kind,runtime_version,format,input_digest,content_digest,content) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)
                """,checkpoint,attempt,b.sessionId(),w.task(),b.workspaceId(),revision,w.epoch(),r.kind(),r.version(),request.format(),
                input,request.contentDigest(),content);
            return descriptor(checkpoint);
        });
    }
    public Payload loadCheckpoint(Principal worker,String registration,String attempt,long epoch){
        return tx.execute(s->{
            Reg r=current(worker,registration);Work w=work(attempt,true);owner(worker,r,w,epoch);requireLiveExecutionLease(r,w);
            Binding b=binding(attempt);Descriptor c=b.resumeCheckpoint();
            if(!CheckpointContract.RESUME.equals(b.recoveryMode())||c==null)throw Failure.conflict("No compatible checkpoint selected");
            graphs.checkCurrentCapability(w.task());
            if(!compatible(c,r,b,workspaceRevision(b.workspaceId()),envelope(attempt,false).lease())||
                !Objects.equals(c.sourceAttemptId(),b.previousAttemptId())||c.leaseEpoch()+1!=w.epoch())
                throw Failure.conflict("Checkpoint no longer compatible");
            byte[] content=db.queryForObject("SELECT content FROM cp_session_checkpoint WHERE checkpoint_id=?",byte[].class,c.checkpointId());
            if(content==null||!CheckpointContract.digest(content).equals(c.contentDigest()))throw Failure.conflict("Checkpoint integrity failed");
            return new Payload(c,Base64.getEncoder().encodeToString(content));
        });
    }
    private Delegation boundDelegation(Work w,Binding b){
        Delegation d=workspaceDelegations.requireForTask(w.task());
        if(d==null){
            if(b.workspaceDelegationId()!=null)throw Failure.forbidden();
        }else if(!d.delegationId().equals(b.workspaceDelegationId())||!d.workspaceId().equals(b.workspaceId())||
            d.snapshotRevision()!=b.workspaceRevision()||!PROFILE.equals(b.runtimeProfile())||!w.seed().equals(workspaceDelegations.seed(d)))
            throw Failure.forbidden();
        return d;
    }
    public Delegation issueWorkspaceDelegation(Principal caller,String workspace,Issue request){
        policy.checkAdmission(caller);
        if(request==null||!key(request.grantKey())||request.delegatePrincipalId()==null||
            !Set.of("agent-01","agent-02").contains(request.delegatePrincipalId())||caller.principalId().equals(request.delegatePrincipalId())||
            request.snapshotRevision()<1||!WorkspaceContract.readPath(request.readPath())||
            request.writePath()!=null&&!WorkspaceContract.outputPath(request.writePath())||request.ttlSeconds()<1||request.ttlSeconds()>600)
            throw Failure.bad("Valid one-hop delegate, revision, exact paths and bounded TTL required");
        return tx.execute(s->workspaceDelegations.issue(caller,workspace,request,workspaces));
    }
    public Delegation revokeWorkspaceDelegation(Principal caller,String workspace,String delegation){
        policy.checkAdmission(caller);
        return tx.execute(s->workspaceDelegations.revoke(caller,workspace,delegation));
    }
    public Snapshot delegatedWorkspaceSnapshot(Principal caller,String workspace,String delegation,String path){
        policy.checkAdmission(caller);
        if(!WorkspaceContract.readPath(path))throw Failure.bad("Invalid snapshot path");
        return tx.execute(s->{
            Delegation d=workspaceDelegations.delegate(caller,workspace,delegation);
            WorkspaceDelegationStore.read(d,path);
            return workspaces.snapshot(workspace,d.snapshotRevision(),path);
        });
    }
    public DelegatedTask admitDelegatedTask(Principal caller,String workspace,DelegatedTaskRequest request){
        policy.checkAdmission(caller);
        if(request==null||!key(request.delegationId())||request.task()==null)throw Failure.bad("Delegation and Task required");
        return tx.execute(s->{
            Delegation d=workspaceDelegations.delegate(caller,workspace,request.delegationId());
            CreateTask body=request.task();
            if(!FixtureRegistry.CAPABILITY.equals(body.requestedCapabilityId())||!FixtureRegistry.VERSION.equals(body.capabilityVersion())||
                !workspaceDelegations.seed(d).equals(body.inputArtifactRef()))throw Failure.forbidden();
            Admission admitted=tasks.admit(caller,body);
            String taskId=admitted.task().controlTaskId();
            if(admitted.replayed()){
                Delegation prior=workspaceDelegations.requireForTask(taskId);
                if(prior==null||!prior.delegationId().equals(d.delegationId()))throw Failure.conflict("Task already admitted with different workspace authority");
            }else workspaceDelegations.bindTask(taskId,d.delegationId());
            workspaceDelegations.requireForTask(taskId);
            return new DelegatedTask(admitted,d.delegationId(),workspace,d.snapshotRevision());
        });
    }
    // M13 explicit workspace file staging/promotion, separate from native checkpoints and Task completion.
    private void localWorkspace(Work w,Binding b){
        if(!"READ_ONLY".equals(b.workspaceAccess())||!FixtureRegistry.VERSION.equals(w.version()))throw Failure.forbidden();
        if(PROFILE.equals(b.runtimeProfile())){
            if(!FixtureRegistry.BINDING.equals(w.bindingRef())||!FixtureRegistry.CAPABILITY.equals(w.capability()))throw Failure.forbidden();
        }else if(LOCAL_GRAPH.equals(b.runtimeProfile())){
            if(!GraphService.BINDING.equals(w.bindingRef())||!Set.of(GraphService.PREPARE,GraphService.ANALYZE_LOCAL,GraphService.COMBINE).contains(w.capability()))
                throw Failure.forbidden();
            graphs.checkCurrentCapability(w.task());
        }else throw Failure.forbidden();
    }
    public Grant grantWorkspace(Principal caller,String workspace,GrantRequest request){
        policy.checkAdmission(caller);
        if(request==null||!key(request.attemptId())||request.leaseEpoch()<1||request.baseRevision()<1||!WorkspaceContract.outputPath(request.path()))
            throw Failure.bad("Valid attempt, revision and bounded outputs/*.txt path required");
        return tx.execute(s->{
            Work w=work(request.attemptId(),true);
            Binding b=binding(w.attempt());
            // Same lock order as execution; never lock Workspace first and then attempt.
            if(!caller.tenantId().equals(w.tenant())||!caller.principalId().equals(w.caller())||!workspace.equals(b.workspaceId()))
                throw Failure.missing();
            Reg r=getReg(w.registration(),false);
            if(w.epoch()!=request.leaseEpoch())throw Failure.conflict("Lease epoch changed");
            requireLiveExecutionLease(r,w);localWorkspace(w,b);
            Delegation d=boundDelegation(w,b);
            WorkspaceDelegationStore.write(d,request.path());
            long head=d==null?workspaces.ownerHead(caller,workspace):workspaceRevision(workspace);
            if(head!=request.baseRevision()||b.workspaceRevision()!=head)throw Failure.conflict("Workspace base changed");
            if(d!=null)boundDelegation(w,b);
            return workspaces.issue(workspace,b.sessionId(),w.task(),w.attempt(),w.epoch(),head,request.path());
        });
    }
    public Snapshot ownerWorkspaceSnapshot(Principal caller,String workspace,Long revision,String path){
        policy.checkAdmission(caller);
        if(!WorkspaceContract.readPath(path)||revision!=null&&revision<1)throw Failure.bad("Invalid snapshot path or revision");
        return tx.execute(s->{
            long head=workspaces.ownerHead(caller,workspace),selected=revision==null?head:revision;
            if(selected>head)throw Failure.missing();
            return workspaces.snapshot(workspace,selected,path);
        });
    }
    public Snapshot workerWorkspaceSnapshot(Principal worker,String registration,String attempt,long epoch,String path){
        if(epoch<1||!WorkspaceContract.readPath(path))throw Failure.bad("Invalid snapshot path or lease epoch");
        return tx.execute(s->{
            Reg r=current(worker,registration);Work w=work(attempt,true);owner(worker,r,w,epoch);
            Binding b=binding(attempt);requireLiveExecutionLease(r,w);localWorkspace(w,b);
            WorkspaceDelegationStore.read(boundDelegation(w,b),path);
            return workspaces.snapshot(b.workspaceId(),b.workspaceRevision(),path);
        });
    }
    private Grant boundGrant(Work w,Binding b,String grantId){
        Grant g=workspaces.grant(grantId);
        if(!g.attemptId().equals(w.attempt())||!g.controlTaskId().equals(w.task())||g.leaseEpoch()!=w.epoch()||
            !g.sessionId().equals(b.sessionId())||!g.workspaceId().equals(b.workspaceId())||g.baseRevision()!=b.workspaceRevision())
            throw Failure.missing();
        WorkspaceDelegationStore.write(boundDelegation(w,b),g.path());
        return g;
    }
    public Stage stageWorkspace(Principal worker,String registration,String attempt,StageRequest request){
        if(request==null||request.leaseEpoch()<1||!key(request.grantId()))throw Failure.bad("Valid staging grant required");
        final byte[] content;
        try{content=WorkspaceContract.decode(request.contentBase64(),request.contentDigest());}
        catch(IllegalArgumentException e){throw Failure.bad("Invalid bounded workspace content or SHA-256");}
        return tx.execute(s->{
            Reg r=current(worker,registration);Work w=work(attempt,true);owner(worker,r,w,request.leaseEpoch());
            Binding b=binding(attempt);requireLiveExecutionLease(r,w);localWorkspace(w,b);
            Grant g=boundGrant(w,b,request.grantId());
            return workspaces.stage(g,content,request.contentDigest());
        });
    }
    public Promotion promoteWorkspace(Principal worker,String registration,String attempt,Promote request){
        if(request==null||request.leaseEpoch()<1||request.expectedRevision()<1||!key(request.grantId())||
            request.contentDigest()==null||!request.contentDigest().matches("[0-9a-f]{64}"))
            throw Failure.bad("Valid grant, expected revision and content digest required");
        return tx.execute(s->{
            Reg r=current(worker,registration);Work w=work(attempt,true);owner(worker,r,w,request.leaseEpoch());
            Binding b=binding(attempt);requireLiveExecutionLease(r,w);localWorkspace(w,b);
            Grant g=boundGrant(w,b,request.grantId());
            return workspaces.promote(g,request.expectedRevision(),request.contentDigest(),
                ()->{requireLiveExecutionLease(r,work(attempt,false));boundDelegation(w,b);});
        });
    }
    public CompletionReceipt complete(Principal worker,String registration,String attempt,Completion event){
        checkWorker(worker);
        // TaskService checks matching historical binding before replay, and current registration/lease before new events.
        return tasks.completeManaged(worker,attempt,event,registration);
    }
}
