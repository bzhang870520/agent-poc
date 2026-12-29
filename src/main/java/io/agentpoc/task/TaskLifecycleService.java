package io.agentpoc.task;

import io.agentpoc.domain.Contracts.*;
import io.agentpoc.domain.Failure;
import io.agentpoc.graph.GraphService;
import io.agentpoc.policy.FixturePolicy;
import io.agentpoc.registry.FixtureRegistry;
import io.agentpoc.worker.WorkspaceDelegationStore;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import java.sql.SQLException;
import java.util.*;

/** Explicit local disposition; external effects require their own reconciliation, never generic undo.
 * Root locks serialize graph structural changes; conflicting child/attempt/dispatch locks are NOWAIT. */
@Service
public class TaskLifecycleService {
    public record Cancel(String operationKey,long expectedRevision) {}
    public record Dispose(String operationKey,long expectedRevision,String reason) {}
    public record Receipt(String controlTaskId,String operationKey,long expectedRevision,long terminalRevision,String status,
                          String reason,int fencedAttempts,int canceledChildren,boolean replayed) {}
    private record Task(String id,String tenant,String caller,String binding,String capability,String status,long revision) {}
    private static final RowMapper<Task> TASK=(r,n)->new Task(r.getString("control_task_id"),r.getString("tenant_id"),
        r.getString("caller_principal_id"),r.getString("binding_ref"),r.getString("capability_id"),r.getString("status"),r.getLong("revision"));
    private static final RowMapper<Receipt> RECEIPT=(r,n)->new Receipt(r.getString("control_task_id"),r.getString("operation_key"),
        r.getLong("expected_revision"),r.getLong("terminal_revision"),r.getString("terminal_status"),r.getString("reason"),
        r.getInt("fenced_attempts"),r.getInt("canceled_children"),false);
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final FixturePolicy policy;
    private final WorkspaceDelegationStore delegations;
    public TaskLifecycleService(JdbcTemplate db,TransactionTemplate tx,FixturePolicy policy,WorkspaceDelegationStore delegations){
        this.db=db;this.tx=tx;this.policy=policy;this.delegations=delegations;
    }
    private Task load(Principal caller,String id,boolean lock){
        return db.query("SELECT * FROM cp_task WHERE control_task_id=? AND tenant_id=? AND caller_principal_id=?"+(lock?" FOR UPDATE":""),
            TASK,id,caller.tenantId(),caller.principalId()).stream().findFirst().orElseThrow(Failure::missing);
    }
    private Receipt prior(String id){
        return db.query("SELECT * FROM cp_task_termination WHERE control_task_id=?",RECEIPT,id).stream().findFirst().orElse(null);
    }
    public Receipt get(Principal caller,String id){
        policy.checkAdmission(caller);load(caller,id,false);
        var r=prior(id);if(r==null)throw Failure.missing();return r;
    }
    public Receipt cancel(Principal caller,String id,Cancel request){
        if(request==null)throw Failure.bad("Cancellation request required");
        return terminate(caller,id,request.operationKey(),request.expectedRevision(),"REQUESTED");
    }
    public Receipt dispose(Principal caller,String id,Dispose request){
        if(request==null||request.reason()==null||!Set.of("WORKSPACE_AUTHORITY_LOST","LEASE_EXPIRED").contains(request.reason()))
            throw Failure.bad("Valid disposition reason required");
        return terminate(caller,id,request.operationKey(),request.expectedRevision(),request.reason());
    }
    private static Failure external(){return Failure.conflict("External or governed execution requires dedicated effect reconciliation; no generic termination");}
    private Receipt terminate(Principal caller,String id,String key,long expected,String reason){
        policy.checkAdmission(caller);
        if(key==null||!key.matches("[A-Za-z0-9._:-]{1,128}")||expected<1||expected==Long.MAX_VALUE)
            throw Failure.bad("Valid operation key and expected Task revision required");
        try{return tx.execute(s->{
            Task initial=load(caller,id,false);
            var graphs=db.query("SELECT graph_id FROM cp_graph WHERE root_task_id=?",(r,n)->r.getString(1),id);
            if(graphs.isEmpty()){
                if(!FixtureRegistry.BINDING.equals(initial.binding())||!FixtureRegistry.CAPABILITY.equals(initial.capability())){
                    if(GraphService.BINDING.equals(initial.binding())&&!GraphService.remote(initial.capability()))
                        throw Failure.conflict("Terminate the graph root, not an individual child");
                    throw external();
                }
                // Dispatch first matches claim order; attempts before Task matches completion/Worker order.
                db.query("SELECT control_task_id FROM cp_dispatch WHERE control_task_id=? FOR UPDATE",(r,n)->r.getString(1),id);
                db.query("SELECT attempt_id FROM cp_attempt WHERE control_task_id=? ORDER BY lease_epoch FOR UPDATE",(r,n)->r.getString(1),id);
            }else if(!"REQUESTED".equals(reason))throw Failure.conflict("Graph failure disposition requires graph-specific handling");
            Task task=load(caller,id,true);
            Receipt old=prior(id);
            if(old!=null){
                if(!key.equals(old.operationKey())||expected!=old.expectedRevision()||!reason.equals(old.reason()))
                    throw Failure.conflict("Task already has a different terminal disposition");
                return new Receipt(id,key,expected,old.terminalRevision(),old.status(),reason,old.fencedAttempts(),old.canceledChildren(),true);
            }
            if(task.revision()!=expected||!Set.of("ACCEPTED","RUNNING").contains(task.status()))
                throw Failure.conflict("Task revision changed or Task is terminal");
            int children=0,attempts=0;
            String status="REQUESTED".equals(reason)?"CANCELED":"FAILED";
            if(!graphs.isEmpty()){
                String graph=graphs.getFirst();
                // A completion can own child/attempt and wait on root; NOWAIT prevents deadlock.
                db.query("""
                    SELECT d.control_task_id FROM cp_dispatch d JOIN cp_graph_node n USING(control_task_id)
                    WHERE n.graph_id=? ORDER BY d.control_task_id FOR UPDATE OF d NOWAIT
                    """,(r,n)->r.getString(1),graph);
                db.query("""
                    SELECT a.attempt_id FROM cp_attempt a JOIN cp_graph_node n USING(control_task_id)
                    WHERE n.graph_id=? ORDER BY a.attempt_id FOR UPDATE OF a NOWAIT
                    """,(r,n)->r.getString(1),graph);
                var nodes=db.query("""
                    SELECT t.* FROM cp_task t JOIN cp_graph_node n USING(control_task_id)
                    WHERE n.graph_id=? ORDER BY t.control_task_id FOR UPDATE OF t NOWAIT
                    """,TASK,graph);
                // Even a completed remote attempt may have external effects. Never assume undo.
                if(Boolean.TRUE.equals(db.queryForObject("""
                    SELECT EXISTS(SELECT 1 FROM cp_graph_node n JOIN cp_attempt a USING(control_task_id)
                        WHERE n.graph_id=? AND n.capability_id IN ('cap.analyze','cap.validate'))
                    OR EXISTS(SELECT 1 FROM cp_graph_node n JOIN cp_a2a_dispatch a USING(control_task_id) WHERE n.graph_id=?)
                    """,Boolean.class,graph,graph)))throw external();
                for(Task child:nodes){
                    if(Set.of("ACCEPTED","RUNNING").contains(child.status())){
                        if(!task.tenant().equals(child.tenant())||!task.caller().equals(child.caller()))throw Failure.forbidden();
                        attempts+=fence(child,"CANCELED");transition(child,"CANCELED");children++;
                    }else if(!Set.of("COMPLETED","CANCELED").contains(child.status()))throw Failure.conflict("Graph child unresolved");
                }
            }else if("WORKSPACE_AUTHORITY_LOST".equals(reason)){
                var d=delegations.forTask(id);
                if(d==null||"ACTIVE".equals(d.state()))throw Failure.conflict("Workspace authority is not lost");
            }else if("LEASE_EXPIRED".equals(reason)){
                if(!"RUNNING".equals(task.status())||!Boolean.TRUE.equals(db.queryForObject("""
                    SELECT EXISTS(SELECT 1 FROM cp_attempt a
                    LEFT JOIN cp_worker_execution_binding b USING(attempt_id)
                    LEFT JOIN cp_worker_registration r USING(registration_id)
                    LEFT JOIN cp_worker_slot s ON s.tenant_id=r.tenant_id AND s.worker_id=r.worker_id
                    WHERE a.control_task_id=? AND a.status='RUNNING' AND (a.expires_at<=clock_timestamp()
                        OR (b.registration_id IS NOT NULL AND (r.expires_at<=clock_timestamp()
                            OR s.current_registration_id IS DISTINCT FROM b.registration_id))))
                    """,Boolean.class,id)))throw Failure.conflict("No expired current execution lease");
            }
            attempts+=fence(task,status);
            transition(task,status);
            db.update("""
                INSERT INTO cp_task_termination(control_task_id,operation_key,expected_revision,terminal_revision,terminal_status,
                    reason,fenced_attempts,canceled_children) VALUES (?,?,?,?,?,?,?,?)
                """,id,key,expected,expected+1,status,reason,attempts,children);
            return new Receipt(id,key,expected,expected+1,status,reason,attempts,children,false);
        });}catch(DataAccessException busy){
            for(Throwable cause=busy;cause!=null;cause=cause.getCause())
                if(cause instanceof SQLException sql&&"55P03".equals(sql.getSQLState()))
                    throw Failure.conflict("Graph execution transition in progress; recheck Task revision");
            throw busy;
        }
    }
    private int fence(Task task,String status){
        db.update("UPDATE cp_dispatch SET consumed=true WHERE control_task_id=?",task.id());
        return db.update("""
            UPDATE cp_attempt SET status=?,expires_at=LEAST(expires_at,clock_timestamp())
            WHERE control_task_id=? AND status='RUNNING'
            """,status,task.id());
    }
    private void transition(Task task,String status){
        if(db.update("UPDATE cp_task SET status=?,revision=revision+1 WHERE control_task_id=? AND status=? AND revision=?",
            status,task.id(),task.status(),task.revision())!=1)throw Failure.conflict("Task state changed");
        db.update("INSERT INTO cp_task_event(control_task_id,task_revision,event_type) VALUES (?,?,?)",
            task.id(),task.revision()+1,"CANCELED".equals(status)?"TaskCanceled":"TaskFailed");
    }
}
