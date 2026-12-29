package io.agentpoc.lifecycle;

import io.agentpoc.domain.Contracts.Principal;
import io.agentpoc.domain.Failure;
import io.agentpoc.policy.FixturePolicy;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.*;

/** Bounded internal patrol. Findings are not execution authorization or a terminal Task event.
 * Purges only old unreferenced stage payloads of closed Tasks; never deletes Sessions, Workspaces,
 * checkpoints, published artifacts, grants, receipts, effect journals, or evidence metadata. */
@Service
public class LifecycleSweepService {
    public record Finding(String controlTaskId,String attemptId,Long leaseEpoch,long taskRevision,String classification,String state,
                          Instant firstObservedAt,Instant lastCheckedAt,Instant resolvedAt) {}
    public record SweepResult(int inspected,int changed,int resolved,int reclaimedStages,int busy) {}
    private record Candidate(String task,String attempt,Long epoch,long revision,String classification) {}
    private record Stage(String grant,String attempt,String task,String digest,int length,OffsetDateTime created,OffsetDateTime terminal) {}
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final FixturePolicy policy;
    private final int batch,retention;
    public LifecycleSweepService(JdbcTemplate db,TransactionTemplate tx,FixturePolicy policy,
        @Value("${poc.lifecycle.sweep.batch-size:50}") int batch,@Value("${poc.lifecycle.stage-retention-seconds:86400}") int retention){
        if(batch<1||batch>100||retention<60)throw new IllegalArgumentException("Bounded sweep size and >=60s stage retention required");
        this.db=db;this.tx=tx;this.policy=policy;this.batch=batch;this.retention=retention;
    }
    private static final String SOURCE="""
        SELECT t.control_task_id,t.revision,a.attempt_id,a.lease_epoch,
            CASE
              WHEN t.status NOT IN ('ACCEPTED','RUNNING','RECONCILING') THEN NULL
              WHEN wd.delegation_id IS NOT NULL AND (wd.revoked_at IS NOT NULL OR wd.expires_at<=clock_timestamp())
                THEN 'WORKSPACE_AUTHORITY_LOST'
              WHEN ga.status='OUTCOME_UNKNOWN' OR t.status='RECONCILING'
                THEN 'GOVERNED_RECONCILIATION_REQUIRED'
              WHEN t.status='RUNNING' AND a.attempt_id IS NOT NULL AND
                (a.expires_at<=clock_timestamp() OR (b.registration_id IS NOT NULL AND
                  (r.expires_at<=clock_timestamp() OR s.current_registration_id IS DISTINCT FROM b.registration_id)))
              THEN CASE
                WHEN ga.status='DISPATCHED' THEN 'GOVERNED_RECONCILIATION_REQUIRED'
                WHEN ga.action_id IS NOT NULL THEN 'GOVERNED_RECOVERY_REVIEW'
                WHEN t.capability_id IN ('cap.analyze','cap.validate') THEN
                  CASE WHEN j.state IN ('KNOWN','COMPLETED') AND a.a2a_journal_enabled
                    THEN 'REMOTE_OBSERVE_CANDIDATE' ELSE 'REMOTE_RECONCILIATION_REQUIRED' END
                WHEN b.runtime_profile IN ('read-only-validation@1','graph-local@1') THEN 'LOCAL_RECOVERY_CANDIDATE'
                ELSE 'LEGACY_RECOVERY_REVIEW' END
              ELSE NULL END AS classification
        FROM cp_task t
        LEFT JOIN cp_attempt a ON a.control_task_id=t.control_task_id AND a.status='RUNNING'
        LEFT JOIN cp_worker_execution_binding b ON b.attempt_id=a.attempt_id
        LEFT JOIN cp_worker_registration r ON r.registration_id=b.registration_id
        LEFT JOIN cp_worker_slot s ON s.tenant_id=r.tenant_id AND s.worker_id=r.worker_id
        LEFT JOIN cp_workspace_task_delegation td ON td.control_task_id=t.control_task_id
        LEFT JOIN cp_workspace_delegation wd ON wd.delegation_id=td.delegation_id
        LEFT JOIN cp_governed_action ga ON ga.task_id=t.control_task_id
        LEFT JOIN cp_a2a_dispatch j ON j.control_task_id=t.control_task_id
        """;
    private static final RowMapper<Candidate> CANDIDATE=(r,n)->new Candidate(r.getString("control_task_id"),
        r.getString("attempt_id"),r.getObject("lease_epoch",Long.class),r.getLong("revision"),r.getString("classification"));
    private static Instant instant(java.sql.ResultSet r,String name)throws SQLException{
        OffsetDateTime t=r.getObject(name,OffsetDateTime.class);return t==null?null:t.toInstant();
    }
    private static final RowMapper<Finding> FINDING=(r,n)->new Finding(r.getString("control_task_id"),r.getString("attempt_id"),
        r.getObject("lease_epoch",Long.class),r.getLong("task_revision"),r.getString("classification"),r.getString("state"),
        instant(r,"first_observed_at"),instant(r,"last_checked_at"),instant(r,"resolved_at"));
    private Finding prior(String task){
        return db.query("SELECT * FROM cp_lifecycle_finding WHERE control_task_id=?",FINDING,task).stream().findFirst().orElse(null);
    }
    public Finding finding(Principal caller,String task){
        policy.checkAdmission(caller);
        return db.query("""
            SELECT f.* FROM cp_lifecycle_finding f JOIN cp_task t USING(control_task_id)
            WHERE f.control_task_id=? AND t.tenant_id=? AND t.caller_principal_id=?
            """,FINDING,task,caller.tenantId(),caller.principalId()).stream().findFirst().orElseThrow(Failure::missing);
    }
    private static boolean busy(DataAccessException e){
        for(Throwable cause=e;cause!=null;cause=cause.getCause())if(cause instanceof SQLException sql&&"55P03".equals(sql.getSQLState()))return true;
        return false;
    }
    /** One bounded pass. No arbitrary timestamps or task IDs accepted from external callers. */
    public SweepResult sweepOnce(){
        var candidates=db.query("""
            SELECT q.control_task_id FROM (
            """+SOURCE+"""
            ) q LEFT JOIN cp_lifecycle_finding f USING(control_task_id)
            WHERE q.classification IS NOT NULL OR f.state='ACTIVE'
            ORDER BY f.last_checked_at NULLS FIRST,q.control_task_id LIMIT ?
            """,(r,n)->r.getString(1),batch);
        int inspected=0,changed=0,resolved=0,reclaimed=0,locked=0;
        for(String task:candidates){
            try{int outcome=tx.execute(s->observe(task));inspected++;if(outcome==1)changed++;if(outcome==2)resolved++;}
            catch(DataAccessException e){if(busy(e))locked++;else throw e;}
        }
        var stages=db.query(STAGES+" ORDER BY s.created_at,s.grant_id LIMIT ?",STAGE,retention,batch);
        for(Stage stage:stages){
            try{if(Boolean.TRUE.equals(tx.execute(s->collect(stage))))reclaimed++;}
            catch(DataAccessException e){if(busy(e))locked++;else throw e;}
        }
        return new SweepResult(inspected,changed,resolved,reclaimed,locked);
    }
    private int observe(String task){
        // Match execution attempt -> task ordering. NOWAIT means an active transition is skipped rather than blocked.
        db.query("SELECT attempt_id FROM cp_attempt WHERE control_task_id=? ORDER BY lease_epoch FOR UPDATE NOWAIT",(r,n)->r.getString(1),task);
        if(db.query("SELECT control_task_id FROM cp_task WHERE control_task_id=? FOR UPDATE NOWAIT",(r,n)->r.getString(1),task).isEmpty())return 0;
        // Serialize with revoke but do not mutate authorization or grant state.
        db.query("""
            SELECT d.delegation_id FROM cp_workspace_delegation d JOIN cp_workspace_task_delegation td USING(delegation_id)
            WHERE td.control_task_id=? FOR SHARE OF d NOWAIT
            """,(r,n)->r.getString(1),task);
        var c=db.query(SOURCE+" WHERE t.control_task_id=?",CANDIDATE,task).getFirst();
        Finding old=prior(task);
        if(c.classification()==null){
            if(old!=null&&"ACTIVE".equals(old.state())){
                db.update("""
                    UPDATE cp_lifecycle_finding SET state='RESOLVED',last_checked_at=clock_timestamp(),resolved_at=clock_timestamp()
                    WHERE control_task_id=?
                    """,task);
                return 2;
            }
            return 0;
        }
        boolean same=old!=null&&"ACTIVE".equals(old.state())&&Objects.equals(old.attemptId(),c.attempt())&&
            Objects.equals(old.leaseEpoch(),c.epoch())&&old.taskRevision()==c.revision()&&old.classification().equals(c.classification());
        if(same){db.update("UPDATE cp_lifecycle_finding SET last_checked_at=clock_timestamp() WHERE control_task_id=?",task);return 0;}
        db.update("""
            INSERT INTO cp_lifecycle_finding(control_task_id,attempt_id,lease_epoch,task_revision,classification,state)
            VALUES (?,?,?,?,?,'ACTIVE') ON CONFLICT(control_task_id) DO UPDATE
            SET attempt_id=EXCLUDED.attempt_id,lease_epoch=EXCLUDED.lease_epoch,task_revision=EXCLUDED.task_revision,
                classification=EXCLUDED.classification,state='ACTIVE',first_observed_at=clock_timestamp(),last_checked_at=clock_timestamp(),resolved_at=NULL
            """,task,c.attempt(),c.epoch(),c.revision(),c.classification());
        return 1;
    }
    private static final String STAGES="""
        SELECT s.grant_id,g.attempt_id,g.control_task_id,s.content_digest,octet_length(s.content) AS byte_length,
                s.created_at,e.accepted_at AS terminal_at
        FROM cp_workspace_stage s JOIN cp_workspace_write_grant g USING(grant_id)
        JOIN cp_attempt a USING(attempt_id) JOIN cp_task t ON t.control_task_id=g.control_task_id
        JOIN cp_task_event e ON e.control_task_id=t.control_task_id AND e.task_revision=t.revision
        WHERE t.status IN ('COMPLETED','FAILED','CANCELED') AND a.status IN ('SUCCEEDED','FAILED','CANCELED','EXPIRED')
        AND GREATEST(s.created_at,e.accepted_at)<=clock_timestamp()-make_interval(secs=>?)
        AND NOT EXISTS(SELECT 1 FROM cp_attempt active WHERE active.control_task_id=t.control_task_id AND active.status='RUNNING')
        AND NOT EXISTS(SELECT 1 FROM cp_workspace_artifact published WHERE published.grant_id=s.grant_id)
        AND NOT EXISTS(SELECT 1 FROM cp_session_checkpoint checkpoint WHERE checkpoint.session_id=g.session_id)
        AND NOT EXISTS(SELECT 1 FROM cp_workspace_stage_gc tombstone WHERE tombstone.grant_id=s.grant_id)
        AND encode(sha256(s.content),'hex')=s.content_digest
        """;
    private static final RowMapper<Stage> STAGE=(r,n)->new Stage(r.getString("grant_id"),r.getString("attempt_id"),r.getString("control_task_id"),
        r.getString("content_digest"),r.getInt("byte_length"),r.getObject("created_at",OffsetDateTime.class),r.getObject("terminal_at",OffsetDateTime.class));
    private boolean collect(Stage initial){
        // No stage/promotion/checkpoint may become authoritative without the attempt/Task lock.
        db.query("SELECT attempt_id FROM cp_attempt WHERE attempt_id=? FOR UPDATE NOWAIT",(r,n)->r.getString(1),initial.attempt());
        db.query("SELECT control_task_id FROM cp_task WHERE control_task_id=? FOR UPDATE NOWAIT",(r,n)->r.getString(1),initial.task());
        var eligible=db.query(STAGES+" AND s.grant_id=? FOR UPDATE OF s NOWAIT",STAGE,retention,initial.grant());
        if(eligible.isEmpty())return false;
        Stage c=eligible.getFirst();
        db.update("""
            INSERT INTO cp_workspace_stage_gc(grant_id,content_digest,byte_length,stage_created_at,terminal_at)
            VALUES (?,?,?,?,?)
            """,c.grant(),c.digest(),c.length(),c.created(),c.terminal());
        if(db.update("DELETE FROM cp_workspace_stage WHERE grant_id=?",c.grant())!=1)
            throw new IllegalStateException("Stage vanished during collection");
        return true;
    }
}
