package io.agentpoc.governance;

import io.agentpoc.domain.Contracts.*;
import io.agentpoc.domain.Failure;
import io.agentpoc.graph.GraphService;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.*;
import java.util.regex.Pattern;

/** M3 single-action, synthetic target. Policy gate and target receipt are independent transactions.
 * A tenant epoch lock serializes permission changes with the simulated target's guarded write.
 * Not a distributed authorization engine or actual external service.
 */
@Service
public class GovernanceService {
    public static final String BINDING="governed-worker@1", CAP="cap.fixture-update", VERSION="1.0.0";
    private static final String POLICY="fixture-policy@1", TARGET="fixture-record", ACTION="UPDATE", SOURCE="employee-01", APPROVER="approver-01";
    private static final Pattern KEY=Pattern.compile("[A-Za-z0-9._:-]{1,128}"), PAYLOAD=Pattern.compile("[A-Za-z0-9 ._-]{1,128}");
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    public GovernanceService(JdbcTemplate db,TransactionTemplate tx){this.db=db;this.tx=tx;}
    public record Issue(String delegateId,String parentDelegationId,String targetRef,String actionType,Instant validUntil,boolean canRedelegate){}
    public record Delegation(String delegationId,String issuerId,String delegateId,String parentDelegationId,String targetRef,String actionType,Instant validUntil,boolean canRedelegate,boolean revoked){}
    public record Submit(String submissionKey,String executionMode,String delegationId,String targetRef,long expectedVersion,String payload){}
    public record Decision(String decision,String payloadHash){}
    public record Apply(long leaseEpoch,Boolean simulateLostReceipt,Boolean simulateLostBeforeTarget){
        public Apply {simulateLostReceipt=Boolean.TRUE.equals(simulateLostReceipt);simulateLostBeforeTarget=Boolean.TRUE.equals(simulateLostBeforeTarget);}
    }
    public record ActionView(String taskId,String actionId,String approvalId,String taskStatus,String actionStatus,String approvalDecision,
                             long taskRevision,String targetRef,long expectedVersion,String payloadHash,String representedSubject,
                             String targetReceiptId,Long targetVersion,String payload,String actorId,String executionMode,String policyVersion,
                             Long approvedPermissionEpoch,Instant approvalExpiresAt){}
    public record Admission(ActionView action,boolean replayed){}
    private record Row(String task,String tenant,String caller,String taskStatus,long revision,String action,String delegation,String represented,
                       String target,long expected,String payload,String hash,String status,String dispatched,String approval,String decision,
                       String owner,String approver,String approvalHash,String policy,Long approvedEpoch,Instant approvalExpires){}
    private record Attempt(String id,String worker,long epoch,String status,boolean live){}
    private record Receipt(String id,String hash,long before,long after,String attempt){}
    private static String id(){return UUID.randomUUID().toString();}
    private static boolean key(String x){return x!=null&&KEY.matcher(x).matches();}
    private Instant now(){return db.queryForObject("SELECT clock_timestamp()",OffsetDateTime.class).toInstant();}
    private long epoch(String tenant){
        return db.query("SELECT permission_epoch FROM cp_permission_epoch WHERE tenant_id=? FOR UPDATE",(r,n)->r.getLong(1),tenant)
                .stream().findFirst().orElseThrow(Failure::forbidden);
    }
    private void audit(Principal p,String subject,String event,long epoch){
        db.update("INSERT INTO cp_governance_audit(audit_id,tenant_id,actor_id,subject_ref,event_type,permission_epoch) VALUES (?,?,?,?,?,?)",
                id(),p.tenantId(),p.principalId(),subject,event,epoch);
    }
    private Delegation delegation(String tenant,String id){
        return db.query("""
            SELECT delegation_id,issuer_id,delegate_id,parent_id,target_ref,action_type,valid_until,can_redelegate,revoked
            FROM cp_delegation WHERE tenant_id=? AND delegation_id=?
            """,(r,n)->new Delegation(r.getString(1),r.getString(2),r.getString(3),r.getString(4),r.getString(5),r.getString(6),
                r.getObject(7,OffsetDateTime.class).toInstant(),r.getBoolean(8),r.getBoolean(9)),tenant,id)
            .stream().findFirst().orElseThrow(Failure::forbidden);
    }
    private List<Delegation> chain(String tenant,String leaf,String delegate){
        if(!key(leaf))throw Failure.forbidden();
        var result=new ArrayList<Delegation>();var visited=new HashSet<String>();
        String current=leaf;String expectedDelegate=delegate;Instant time=now();
        while(current!=null){
            if(result.size()>=2 || !visited.add(current))throw Failure.forbidden();
            var d=delegation(tenant,current);
            if(d.revoked() || !d.validUntil().isAfter(time) || !TARGET.equals(d.targetRef()) || !ACTION.equals(d.actionType())
                || !expectedDelegate.equals(d.delegateId()))throw Failure.forbidden();
            if(!result.isEmpty()){
                var child=result.getLast();
                if(!d.canRedelegate() || child.validUntil().isAfter(d.validUntil()))throw Failure.forbidden();
            }
            result.add(d);
            expectedDelegate=d.issuerId();current=d.parentDelegationId();
        }
        if(!SOURCE.equals(expectedDelegate))throw Failure.forbidden();
        return result;
    }
    public Delegation issue(Principal actor,Issue request){
        if(request==null || !Set.of("agent-01","agent-02").contains(Objects.toString(request.delegateId(),""))
                || actor.principalId().equals(request.delegateId()) || !TARGET.equals(request.targetRef()) || !ACTION.equals(request.actionType())
                || request.validUntil()==null)throw Failure.bad("Invalid fixture delegation scope");
        return tx.execute(s->{
            long e=epoch(actor.tenantId());
            Instant time=now();
            if(!request.validUntil().isAfter(time)||request.validUntil().isAfter(time.plusSeconds(3600)))throw Failure.bad("Delegation validity out of bounds");
            if(request.parentDelegationId()==null){
                if(actor.type()!=PrincipalType.HUMAN || !SOURCE.equals(actor.principalId()))throw Failure.forbidden();
            }else{
                if(actor.type()!=PrincipalType.AGENT)throw Failure.forbidden();
                var links=chain(actor.tenantId(),request.parentDelegationId(),actor.principalId());
                var parent=links.getFirst();
                if(links.size()>=2 || !parent.canRedelegate() || request.validUntil().isAfter(parent.validUntil())
                    || request.canRedelegate() || links.stream().anyMatch(x->x.issuerId().equals(request.delegateId())||x.delegateId().equals(request.delegateId())))
                    throw Failure.forbidden();
            }
            String d=id();
            db.update("INSERT INTO cp_delegation VALUES (?,?,?,?,?,?,?,?,?,false)",d,actor.tenantId(),actor.principalId(),
                request.delegateId(),request.parentDelegationId(),request.targetRef(),request.actionType(),
                OffsetDateTime.ofInstant(request.validUntil(),ZoneOffset.UTC),request.canRedelegate());
            audit(actor,d,"DelegationIssued",e);
            return delegation(actor.tenantId(),d);
        });
    }
    public Delegation revoke(Principal actor,String delegationId){
        return tx.execute(s->{
            long e=epoch(actor.tenantId());var d=delegation(actor.tenantId(),delegationId);
            if(!actor.principalId().equals(d.issuerId()) && !actor.principalId().equals(SOURCE))throw Failure.forbidden();
            if(!d.revoked()){
                db.update("UPDATE cp_delegation SET revoked=true WHERE delegation_id=?",delegationId);
                db.update("UPDATE cp_permission_epoch SET permission_epoch=permission_epoch+1 WHERE tenant_id=?",actor.tenantId());
                audit(actor,delegationId,"DelegationRevoked",e+1);
            }
            return delegation(actor.tenantId(),delegationId);
        });
    }
    public Admission admit(Principal actor,Submit r){
        if(actor.type()!=PrincipalType.AGENT)throw Failure.forbidden();
        if(r==null || !key(r.submissionKey()) || r.submissionKey().startsWith("internal:") || !key(r.delegationId())
                || !"ON_BEHALF_OF".equals(r.executionMode()) || !TARGET.equals(r.targetRef()) || r.expectedVersion()<1
                || r.payload()==null || !PAYLOAD.matcher(r.payload()).matches())throw Failure.bad("Invalid governed fixture intent");
        String hash=GraphService.hash(ACTION+"\n"+TARGET+"\n"+r.expectedVersion()+"\n"+r.payload());
        String intent=GraphService.hash(CAP+"\n"+r.delegationId()+"\n"+hash);
        return tx.execute(s->{
            long e=epoch(actor.tenantId());
            // Admit under the current delegation, but historical reads/reconciliation do not grant a new effect.
            chain(actor.tenantId(),r.delegationId(),actor.principalId());
            String task=id(),action=id(),approval=id();
            int inserted=db.update("""
                INSERT INTO cp_task(control_task_id,tenant_id,caller_principal_id,submission_key,intent_hash,
                capability_id,capability_version,input_artifact_ref,resolution_evidence_id,binding_ref,status,revision)
                VALUES (?,?,?,?,?,?,?,?,?,?,'WAITING_APPROVAL',2)
                ON CONFLICT(tenant_id,caller_principal_id,submission_key) DO NOTHING
                """,task,actor.tenantId(),actor.principalId(),r.submissionKey(),intent,CAP,VERSION,
                "artifact://governance-fixture@v1","fixture-governed@1",BINDING);
            if(inserted==0){
                var old=db.queryForMap("SELECT control_task_id,intent_hash FROM cp_task WHERE tenant_id=? AND caller_principal_id=? AND submission_key=?",
                    actor.tenantId(),actor.principalId(),r.submissionKey());
                if(!intent.equals(old.get("intent_hash")))throw Failure.conflict("Submission key bound to different intent");
                return new Admission(view(row((String)old.get("control_task_id"),true)),true);
            }
            db.update("""
                INSERT INTO cp_governed_action(action_id,task_id,delegation_id,represented_subject,target_ref,expected_version,payload,payload_hash,status)
                VALUES (?,?,?,?,?,?,?,?,'WAITING_APPROVAL')
                """,action,task,r.delegationId(),SOURCE,TARGET,r.expectedVersion(),r.payload(),hash);
            db.update("""
                INSERT INTO cp_approval(approval_id,action_id,decision_owner_id,decision,payload_hash,policy_version,expires_at)
                VALUES (?,?,?,'PENDING',?,?,clock_timestamp()+interval '10 minutes')
                """,approval,action,APPROVER,hash,POLICY);
            event(task,1,"TaskAccepted");event(task,2,"ApprovalRequested");audit(actor,action,"ActionProposed",e);
            return new Admission(view(row(task,true)),false);
        });
    }
    private Row row(String task,boolean lock){
        return db.query("""
            SELECT t.control_task_id,t.tenant_id,t.caller_principal_id,t.status,t.revision,
            a.action_id,a.delegation_id,a.represented_subject,a.target_ref,a.expected_version,a.payload,a.payload_hash,a.status,a.dispatched_attempt_id,
            p.approval_id,p.decision,p.decision_owner_id,p.approver_id,p.payload_hash,p.policy_version,p.permission_epoch,p.expires_at
            FROM cp_task t JOIN cp_governed_action a ON a.task_id=t.control_task_id JOIN cp_approval p ON p.action_id=a.action_id
            WHERE t.control_task_id=?
            """+(lock?" FOR UPDATE OF t":""),(r,n)->new Row(r.getString(1),r.getString(2),r.getString(3),r.getString(4),r.getLong(5),
                r.getString(6),r.getString(7),r.getString(8),r.getString(9),r.getLong(10),r.getString(11),r.getString(12),
                r.getString(13),r.getString(14),r.getString(15),r.getString(16),r.getString(17),r.getString(18),r.getString(19),
                r.getString(20),r.getObject(21,Long.class),r.getObject(22,OffsetDateTime.class).toInstant()),task)
                .stream().findFirst().orElseThrow(Failure::missing);
    }
    private void owner(Principal p,Row r){
        if(!p.tenantId().equals(r.tenant())||!p.principalId().equals(r.caller()))throw Failure.missing();
    }
    public ActionView get(Principal actor,String task){
        return tx.execute(s->{var r=row(task,true);owner(actor,r);return view(r);});
    }
    public ActionView approvalView(Principal actor,String approval){
        return tx.execute(s->{var r=row(taskForApproval(approval),true);
            if(!actor.tenantId().equals(r.tenant())||actor.type()!=PrincipalType.HUMAN||!actor.principalId().equals(r.owner()))throw Failure.missing();
            return view(r);});
    }
    private String taskForApproval(String approval){
        return db.query("SELECT a.task_id FROM cp_approval p JOIN cp_governed_action a USING(action_id) WHERE p.approval_id=?",
            (r,n)->r.getString(1),approval).stream().findFirst().orElseThrow(Failure::missing);
    }
    public ActionView decide(Principal approver,String approval,Decision decision){
        if(decision==null || !Set.of("APPROVED","DENIED").contains(Objects.toString(decision.decision(),"")))throw Failure.bad("Invalid approval decision");
        return tx.execute(s->{
            long e=epoch(approver.tenantId());var r=row(taskForApproval(approval),true);
            if(!approver.tenantId().equals(r.tenant())||approver.type()!=PrincipalType.HUMAN||!approver.principalId().equals(r.owner())
                || approver.principalId().equals(r.caller()))throw Failure.forbidden();
            if(!r.hash().equals(decision.payloadHash()))throw Failure.conflict("Approval payload hash mismatch");
            if(!r.decision().equals("PENDING")){
                if(r.decision().equals(decision.decision())&&approver.principalId().equals(r.approver()))return view(r);
                throw Failure.conflict("Approval already decided");
            }
            if(!r.approvalExpires().isAfter(now()))throw Failure.conflict("Approval expired");
            if("APPROVED".equals(decision.decision()))chain(r.tenant(),r.delegation(),r.caller());
            db.update("UPDATE cp_approval SET decision=?,approver_id=?,decided_at=clock_timestamp(),permission_epoch=? WHERE approval_id=?",
                    decision.decision(),approver.principalId(),e,approval);
            if("APPROVED".equals(decision.decision())){
                db.update("UPDATE cp_governed_action SET status='AUTHORIZED' WHERE action_id=?",r.action());
                transition(r,"ACCEPTED","ApprovalAccepted");
                db.update("INSERT INTO cp_dispatch(control_task_id) VALUES (?)",r.task());
            }else{
                db.update("UPDATE cp_governed_action SET status='REJECTED' WHERE action_id=?",r.action());
                transition(r,"FAILED","ApprovalDenied");
            }
            audit(approver,r.action(),"Approval"+decision.decision(),e);return view(row(r.task(),false));
        });
    }
    private void event(String task,long revision,String type){
        db.update("INSERT INTO cp_task_event(control_task_id,task_revision,event_type) VALUES (?,?,?)",task,revision,type);
    }
    private void transition(Row r,String state,String type){
        if(db.update("UPDATE cp_task SET status=?,revision=revision+1 WHERE control_task_id=? AND revision=?",
                state,r.task(),r.revision())!=1)throw Failure.conflict("Task revision changed");
        event(r.task(),r.revision()+1,type);
    }
    private Attempt attempt(String task,String attempt){
        return db.query("""
            SELECT attempt_id,worker_id,lease_epoch,status,expires_at>clock_timestamp()
            FROM cp_attempt WHERE control_task_id=? AND attempt_id=? FOR UPDATE
            """,(r,n)->new Attempt(r.getString(1),r.getString(2),r.getLong(3),r.getString(4),r.getBoolean(5)),task,attempt)
            .stream().findFirst().orElseThrow(Failure::missing);
    }
    private String taskForAttempt(String attempt){
        return db.query("SELECT control_task_id FROM cp_attempt WHERE attempt_id=?",(r,n)->r.getString(1),attempt)
            .stream().findFirst().orElseThrow(Failure::missing);
    }
    private void live(Principal worker,Row r,Attempt a,long epoch){
        if(!worker.tenantId().equals(r.tenant())||worker.type()!=PrincipalType.WORKER||!worker.principalId().equals(a.worker()))throw Failure.missing();
        if(!a.live()||a.epoch()!=epoch||!"RUNNING".equals(a.status())||!"RUNNING".equals(r.taskStatus()))throw Failure.conflict("Stale lease");
    }
    private void authorize(Row r,long epoch){
        chain(r.tenant(),r.delegation(),r.caller());
        if(!"APPROVED".equals(r.decision())||!APPROVER.equals(r.approver())||!r.hash().equals(r.approvalHash())
                ||!POLICY.equals(r.policy())||!Objects.equals(epoch,r.approvedEpoch())||!r.approvalExpires().isAfter(now()))
            throw Failure.forbidden();
    }
    /** PEP -> independent target transaction -> CP acknowledgment. No outgoing effect on a rejected gate. */
    public ActionView apply(Principal worker,String attemptId,Apply request){
        if(request==null||request.leaseEpoch()<1||(request.simulateLostReceipt()&&request.simulateLostBeforeTarget()))throw Failure.bad("Invalid fixture apply");
        String task=taskForAttempt(attemptId);
        Failure rejected=tx.execute(s->{
            long e=epoch(worker.tenantId());var r=row(task,true);var a=attempt(task,attemptId);
            live(worker,r,a,request.leaseEpoch());
            if(!"AUTHORIZED".equals(r.status()))throw Failure.conflict("Action not dispatchable; reconcile before any retry");
            try{authorize(r,e);}catch(Failure denial){
                // No dispatch exists yet, so terminal rejection is safe and does not erase any effect.
                db.update("UPDATE cp_governed_action SET status='REJECTED' WHERE action_id=?",r.action());
                db.update("UPDATE cp_attempt SET status='FAILED' WHERE attempt_id=?",attemptId);
                transition(r,"FAILED","PolicyDeniedAtDispatch");audit(worker,r.action(),"PolicyDeniedAtDispatch",e);return denial;
            }
            db.update("UPDATE cp_governed_action SET status='DISPATCHED',dispatched_attempt_id=? WHERE action_id=?",attemptId,r.action());
            audit(worker,r.action(),"TargetDispatch",e);return null;
        });
        if(rejected!=null)throw rejected;
        if(request.simulateLostBeforeTarget())return markUnknown(task,attemptId,worker);
        // Deliberately separate transaction; target may commit even when the control-plane response is lost.
        try {
            tx.executeWithoutResult(s->{
                long e=epoch(worker.tenantId());var r=row(task,true);var a=attempt(task,attemptId);
                live(worker,r,a,request.leaseEpoch());authorize(r,e);
                if(!"DISPATCHED".equals(r.status())||!attemptId.equals(r.dispatched()))throw Failure.conflict("Dispatch fencing mismatch");
                Receipt prior=receipt(r.action());
                if(prior!=null){
                    if(!r.hash().equals(prior.hash())||prior.before()!=r.expected())throw Failure.conflict("Target idempotency mismatch");
                    return;
                }
                if(db.update("UPDATE fixture_target SET contents=?,version=version+1 WHERE target_ref=? AND version=?",
                        r.payload(),r.target(),r.expected())!=1)throw Failure.conflict("Target version changed");
                db.update("""
                    INSERT INTO fixture_target_receipt(action_id,receipt_id,target_ref,payload_hash,before_version,after_version,applied_attempt_id)
                    VALUES (?,?,?,?,?,?,?)
                    """,r.action(),id(),r.target(),r.hash(),r.expected(),r.expected()+1,attemptId);
            });
        } catch(Failure failure){
            // This fixture knows the failed target transaction rolled back. No blind re-execution.
            tx.executeWithoutResult(s->{
                long e=epoch(worker.tenantId());var r=row(task,true);
                if("DISPATCHED".equals(r.status())&&attemptId.equals(r.dispatched())&&receipt(r.action())==null){
                    db.update("UPDATE cp_governed_action SET status='REJECTED' WHERE action_id=?",r.action());
                    db.update("UPDATE cp_attempt SET status='FAILED' WHERE attempt_id=? AND status='RUNNING'",attemptId);
                    transition(r,"FAILED","TargetRejected");audit(worker,r.action(),"TargetRejected",e);
                }
            });
            throw failure;
        }
        if(request.simulateLostReceipt())return markUnknown(task,attemptId,worker);
        return tx.execute(s->{
            long e=epoch(worker.tenantId());var r=row(task,true);
            if("CONFIRMED".equals(r.status()))return view(r);
            if(!"DISPATCHED".equals(r.status())||!attemptId.equals(r.dispatched()))throw Failure.conflict("Dispatch changed");
            confirm(r,requireReceipt(r),worker,e);
            return view(row(task,false));
        });
    }
    private ActionView markUnknown(String task,String attemptId,Principal worker){
        return tx.execute(s->{
            long e=epoch(worker.tenantId());var r=row(task,true);
            if("CONFIRMED".equals(r.status()))return view(r);
            if(!"DISPATCHED".equals(r.status())||!attemptId.equals(r.dispatched()))throw Failure.conflict("Dispatch changed");
            db.update("UPDATE cp_governed_action SET status='OUTCOME_UNKNOWN' WHERE action_id=?",r.action());
            transition(r,"RECONCILING","OutcomeUnknown");audit(worker,r.action(),"OutcomeUnknown",e);
            return view(row(task,false));
        });
    }
    private Receipt receipt(String action){
        return db.query("""
            SELECT receipt_id,payload_hash,before_version,after_version,applied_attempt_id FROM fixture_target_receipt WHERE action_id=?
            """,(r,n)->new Receipt(r.getString(1),r.getString(2),r.getLong(3),r.getLong(4),r.getString(5)),action)
            .stream().findFirst().orElse(null);
    }
    private Receipt requireReceipt(Row r){
        Receipt receipt=receipt(r.action());
        if(receipt==null||!r.hash().equals(receipt.hash())||r.expected()!=receipt.before()||receipt.after()!=receipt.before()+1
                ||!Objects.equals(r.dispatched(),receipt.attempt()))throw Failure.conflict("Unverified target receipt");
        return receipt;
    }
    private void confirm(Row r,Receipt receipt,Principal actor,long e){
        db.update("UPDATE cp_governed_action SET status='CONFIRMED' WHERE action_id=?",r.action());
        db.update("UPDATE cp_attempt SET status='SUCCEEDED' WHERE attempt_id=? AND status='RUNNING'",receipt.attempt());
        String artifact="result-"+r.task();
        db.update("INSERT INTO cp_artifact VALUES (?,?,1,?)",artifact,r.task(),"target-receipt:"+receipt.id()+"@v"+receipt.after());
        db.update("UPDATE cp_task SET artifact_id=? WHERE control_task_id=?",artifact,r.task());
        transition(r,"COMPLETED","TargetConfirmed");
        db.update("INSERT INTO cp_inbox(delivery_id,control_task_id,artifact_id) VALUES (?,?,?)",id(),r.task(),artifact);
        audit(actor,r.action(),"TargetConfirmed",e);
    }
    public ActionView reconcile(Principal actor,String task){
        return tx.execute(s->{
            long e=epoch(actor.tenantId());var r=row(task,true);owner(actor,r);
            if("CONFIRMED".equals(r.status()))return view(r);
            if(!Set.of("OUTCOME_UNKNOWN","DISPATCHED").contains(r.status()))throw Failure.conflict("No outstanding dispatch");
            var prior=attempt(task,r.dispatched());
            if("DISPATCHED".equals(r.status())&&prior.live())throw Failure.conflict("Dispatch still in flight");
            Receipt receipt=receipt(r.action());
            if(receipt!=null){confirm(r,requireReceipt(r),actor,e);}
            else{
                // Same-DB target fence: closing the recorded dispatch makes a late target transaction fail.
                // A real remote target requires authoritative no-effect evidence, not merely an absent CP row.
                try{authorize(r,e);}catch(Failure denial){
                    db.update("UPDATE cp_attempt SET status='EXPIRED' WHERE attempt_id=? AND status='RUNNING'",prior.id());
                    db.update("UPDATE cp_governed_action SET status='REJECTED' WHERE action_id=?",r.action());
                    transition(r,"FAILED","NoTargetEffectAuthorityRejected");audit(actor,r.action(),"NoEffectAuthorityRejected",e);
                    return view(row(task,false));
                }
                db.update("UPDATE cp_attempt SET status='EXPIRED' WHERE attempt_id=? AND status='RUNNING'",prior.id());
                db.update("UPDATE cp_governed_action SET status='AUTHORIZED',dispatched_attempt_id=NULL WHERE action_id=?",r.action());
                transition(r,"ACCEPTED","NoTargetEffectRequeued");
                db.update("UPDATE cp_dispatch SET consumed=false WHERE control_task_id=?",task);
                audit(actor,r.action(),"NoEffectRequeued",e);
            }
            return view(row(task,false));
        });
    }
    public ActionView rebind(Principal actor,String task){
        return tx.execute(s->{
            long e=epoch(actor.tenantId());var r=row(task,true);owner(actor,r);
            if(!"AUTHORIZED".equals(r.status())||!"RUNNING".equals(r.taskStatus())||r.dispatched()!=null)
                throw Failure.conflict("Rebind requires undispatched action; reconcile unknown effect first");
            authorize(r,e);
            String current=db.query("SELECT attempt_id FROM cp_attempt WHERE control_task_id=? AND status='RUNNING'",
                (x,n)->x.getString(1),task).stream().findFirst().orElseThrow(Failure::missing);
            var a=attempt(task,current);
            if(a.live())throw Failure.conflict("Current lease is live");
            db.update("UPDATE cp_attempt SET status='EXPIRED' WHERE attempt_id=?",current);
            transition(r,"ACCEPTED","AttemptExpiredRequeued");
            db.update("UPDATE cp_dispatch SET consumed=false WHERE control_task_id=?",task);
            audit(actor,r.action(),"WorkerRebind",e);return view(row(task,false));
        });
    }
    private ActionView view(Row r){
        Receipt target="CONFIRMED".equals(r.status())?receipt(r.action()):null;
        return new ActionView(r.task(),r.action(),r.approval(),r.taskStatus(),r.status(),r.decision(),r.revision(),r.target(),r.expected(),
                r.hash(),r.represented(),target==null?null:target.id(),target==null?null:target.after(),r.payload(),r.caller(),
                "ON_BEHALF_OF",r.policy(),r.approvedEpoch(),r.approvalExpires());
    }
}
