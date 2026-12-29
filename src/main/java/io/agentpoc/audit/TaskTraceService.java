package io.agentpoc.audit;

import io.agentpoc.domain.Contracts.Principal;
import io.agentpoc.domain.Failure;
import io.agentpoc.policy.FixturePolicy;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Types;
import java.time.OffsetDateTime;
import java.util.*;

/**
 * Read model over committed control-plane facts, not a second event store.
 * Every section is explicitly allow-listed. No resource contents, prompt, request
 * bodies, auth material, or shared Workspace-wide history are queried.
 */
@Service
public class TaskTraceService {
    private static final int MAX_ROWS=1000, MAX_TASKS=100;
    private final JdbcTemplate db;
    private final FixturePolicy policy;
    public TaskTraceService(JdbcTemplate db, FixturePolicy policy){this.db=db;this.policy=policy;}

    public record Trace(String requestedTaskId, String scope, Map<String,Object> graph,
                        List<Map<String,Object>> graphNodes, List<Map<String,Object>> graphEdges,
                        List<Map<String,Object>> graphRevisions, List<Map<String,Object>> graphInputs,
                        Map<String,List<Map<String,Object>>> sections){}

    private List<Map<String,Object>> rows(String sql,Object... args){
        var rows=db.query(sql+" LIMIT "+(MAX_ROWS+1),(r,n)->{
            var row=new LinkedHashMap<String,Object>();
            var meta=r.getMetaData();
            for(int i=1;i<=meta.getColumnCount();i++){
                Object value=(meta.getColumnType(i)==Types.TIMESTAMP_WITH_TIMEZONE || "timestamptz".equals(meta.getColumnTypeName(i)))
                    ? r.getObject(i,OffsetDateTime.class):r.getObject(i);
                row.put(meta.getColumnLabel(i),value instanceof OffsetDateTime time?time.toInstant():value);
            }
            return (Map<String,Object>)row;
        },args);
        if(rows.size()>MAX_ROWS)throw Failure.conflict("Trace exceeds prototype section limit; no partial trace returned");
        return rows;
    }

    // Each section is keyed by control_task_id; IDs are acquired only from caller-scoped Tasks
    // inside this snapshot. SQL literals below are internal constants (never request fragments).
    private void section(Map<String,List<Map<String,Object>>> out,String name,List<String> ids,String select,String order){
        String slots=String.join(",",Collections.nCopies(ids.size(),"?"));
        out.put(name,rows("SELECT * FROM ("+select+") facts WHERE control_task_id IN ("+slots+") ORDER BY control_task_id,"+order,ids.toArray()));
    }

    @Transactional(readOnly=true,isolation=Isolation.REPEATABLE_READ)
    public Trace trace(Principal caller,String taskId){
        policy.checkAdmission(caller);
        if(rows("SELECT control_task_id FROM cp_task WHERE control_task_id=? AND tenant_id=? AND caller_principal_id=?",
                taskId,caller.tenantId(),caller.principalId()).isEmpty())throw Failure.missing();

        var graphLink=rows("""
            SELECT g.graph_id,g.root_task_id,g.graph_revision,n.node_id AS requested_node_id
            FROM cp_graph g JOIN cp_task root ON root.control_task_id=g.root_task_id
            LEFT JOIN cp_graph_node n ON n.graph_id=g.graph_id AND n.control_task_id=?
            WHERE (g.root_task_id=? OR n.control_task_id=?) AND root.tenant_id=? AND root.caller_principal_id=?
            ORDER BY g.graph_id
            """,taskId,taskId,taskId,caller.tenantId(),caller.principalId());
        if(graphLink.size()>1)throw Failure.conflict("Ambiguous graph lineage");
        Map<String,Object> graph=graphLink.isEmpty()?null:graphLink.getFirst();
        boolean root=graph!=null&&taskId.equals(graph.get("root_task_id"));
        List<Map<String,Object>> nodes=List.of(),edges=List.of(),revisions=List.of(),inputs=List.of();
        List<String> ids=new ArrayList<>(List.of(taskId));
        if(root){
            String graphId=(String)graph.get("graph_id");
            nodes=rows("""
                SELECT n.node_id,n.capability_id,n.control_task_id,n.introduced_revision,n.retired_revision,
                    p.action_id,p.action_version,p.catalog_revision
                FROM cp_graph_node n LEFT JOIN cp_plan_node p USING(graph_id,node_id)
                WHERE n.graph_id=? ORDER BY n.node_id
                """,graphId);
            for(var node:nodes){
                var id=(String)node.get("control_task_id");
                if(id==null)continue;
                if(rows("SELECT control_task_id FROM cp_task WHERE control_task_id=? AND tenant_id=? AND caller_principal_id=?",
                        id,caller.tenantId(),caller.principalId()).isEmpty())throw Failure.conflict("Graph task scope mismatch");
                if(!ids.contains(id))ids.add(id);
            }
            if(ids.size()>MAX_TASKS)throw Failure.conflict("Trace exceeds prototype task limit");
            edges=rows("SELECT source_node_id,target_node_id,input_name FROM cp_graph_edge WHERE graph_id=? ORDER BY target_node_id,input_name",graphId);
            inputs=rows("""
                SELECT i.node_id,i.input_name,i.artifact_id,i.artifact_version,a.control_task_id AS source_task_id
                FROM cp_graph_input i JOIN cp_artifact a USING(artifact_id)
                JOIN cp_task t ON t.control_task_id=a.control_task_id
                WHERE i.graph_id=? AND t.tenant_id=? AND t.caller_principal_id=?
                ORDER BY i.node_id,i.input_name
                """,graphId,caller.tenantId(),caller.principalId());
            revisions=rows("""
                SELECT h.graph_revision,h.plan_id,h.terminal_node_id,h.prior_revision,h.applied_at,p.planner_kind
                FROM cp_graph_revision_history h JOIN cp_plan_proposal p ON p.plan_id=h.plan_id
                WHERE h.graph_id=? AND p.tenant_id=? AND p.caller_id=? ORDER BY h.graph_revision
                """,graphId,caller.tenantId(),caller.principalId());
        }
        var out=new LinkedHashMap<String,List<Map<String,Object>>>();
        section(out,"tasks",ids,"""
            SELECT control_task_id,tenant_id,caller_principal_id,capability_id,capability_version,
                   resolution_evidence_id,binding_ref,status,revision,artifact_id,created_at FROM cp_task
            ""","revision");
        section(out,"taskEvents",ids,"SELECT control_task_id,task_revision,event_type,accepted_at FROM cp_task_event","task_revision");
        section(out,"attempts",ids,"""
            SELECT control_task_id,attempt_id,worker_id,lease_epoch,expires_at,status,a2a_journal_enabled FROM cp_attempt
            ""","lease_epoch");
        section(out,"runtimeReceipts",ids,"""
            SELECT a.control_task_id,e.attempt_id,e.event_id,e.producer_seq,e.lease_epoch,e.applied_revision
            FROM cp_runtime_event e JOIN cp_attempt a USING(attempt_id)
            ""","applied_revision,attempt_id,producer_seq");
        section(out,"agentMessages",ids,"""
            SELECT control_task_id,message_id,skill_id,a2a_task_id,a2a_context_id,accepted_at FROM cp_agent_message
            ""","message_id");
        section(out,"remoteDispatches",ids,"""
            SELECT control_task_id,peer_id,skill_id,capability_version,card_digest,message_id,state,revision,
                   remote_task_id,context_id,remote_state,response_kind FROM cp_a2a_dispatch
            ""","revision");
        section(out,"remoteObservations",ids,"""
            SELECT control_task_id,revision,attempt_id,source,observed_at FROM cp_a2a_observation
            ""","revision");
        section(out,"remoteInteractions",ids,"""
            SELECT control_task_id,remote_agent_id,skill_id,capability_version,message_id,remote_task_id,remote_context_id,response_kind
            FROM cp_a2a_interaction
            ""","message_id");
        section(out,"sessions",ids,"SELECT control_task_id,session_id,workspace_id,context_format FROM cp_runtime_session","session_id");
        section(out,"workerBindings",ids,"""
            SELECT a.control_task_id,b.binding_id,b.attempt_id,b.registration_id,r.generation,b.session_id,
                   b.previous_attempt_id,b.runtime_profile,b.runtime_kind,b.runtime_version,b.recovery_mode,
                   b.heartbeat_seq,b.workspace_revision,b.resume_checkpoint_id
            FROM cp_worker_execution_binding b JOIN cp_attempt a USING(attempt_id)
            JOIN cp_worker_registration r USING(registration_id)
            ""","attempt_id");
        section(out,"checkpoints",ids,"""
            SELECT control_task_id,checkpoint_id,attempt_id,session_id,workspace_id,workspace_revision,
                   lease_epoch,runtime_kind,runtime_version,format,octet_length(content) AS byte_length
            FROM cp_session_checkpoint
            ""","lease_epoch");
        // Scope references and the actually delegated revision, never paths or other Sessions in the Workspace.
        section(out,"workspaceDelegations",ids,"""
            SELECT t.control_task_id,d.delegation_id,d.workspace_id,d.snapshot_revision,
                   (d.write_path IS NOT NULL) AS write_permitted,d.expires_at,d.revoked_at
            FROM cp_workspace_task_delegation t JOIN cp_workspace_delegation d USING(delegation_id)
            ""","delegation_id");
        section(out,"workspaceGrants",ids,"""
            SELECT g.control_task_id,g.grant_id,g.workspace_id,g.session_id,g.attempt_id,g.lease_epoch,g.base_revision,s.created_at AS stage_created_at,
                   CASE WHEN gc.grant_id IS NOT NULL THEN 'RECLAIMED' WHEN p.grant_id IS NOT NULL THEN 'PUBLISHED'
                        WHEN s.grant_id IS NOT NULL THEN 'STAGED' ELSE 'ISSUED' END AS state
            FROM cp_workspace_write_grant g LEFT JOIN cp_workspace_stage s USING(grant_id)
            LEFT JOIN cp_workspace_artifact p USING(grant_id) LEFT JOIN cp_workspace_stage_gc gc USING(grant_id)
            ""","lease_epoch");
        section(out,"workspacePromotions",ids,"""
            SELECT g.control_task_id,p.artifact_id,p.workspace_id,p.revision,p.grant_id,p.source_attempt_id
            FROM cp_workspace_artifact p JOIN cp_workspace_write_grant g USING(grant_id)
            ""","revision");
        section(out,"stageGcReceipts",ids,"""
            SELECT g.control_task_id,c.grant_id,c.byte_length,c.stage_created_at,c.terminal_at,c.reclaimed_at
            FROM cp_workspace_stage_gc c JOIN cp_workspace_write_grant g USING(grant_id)
            ""","reclaimed_at,grant_id");
        section(out,"lifecycleFindings",ids,"""
            SELECT control_task_id,attempt_id,lease_epoch,task_revision,classification,state,
                   first_observed_at,last_checked_at,resolved_at FROM cp_lifecycle_finding
            ""","task_revision");
        section(out,"terminations",ids,"""
            SELECT control_task_id,expected_revision,terminal_revision,terminal_status,reason,
                   fenced_attempts,canceled_children,recorded_at FROM cp_task_termination
            ""","terminal_revision");
        section(out,"governedActions",ids,"""
            SELECT task_id AS control_task_id,action_id,delegation_id,expected_version,status,dispatched_attempt_id
            FROM cp_governed_action
            ""","action_id");
        section(out,"approvals",ids,"""
            SELECT g.task_id AS control_task_id,a.approval_id,a.action_id,a.decision_owner_id,a.decision,
                   a.approver_id,a.policy_version,a.permission_epoch,a.expires_at,a.decided_at
            FROM cp_approval a JOIN cp_governed_action g USING(action_id)
            ""","approval_id");
        // Do not include shared delegation-wide audit rows or unrelated actions.
        section(out,"governanceAudit",ids,"""
            SELECT g.task_id AS control_task_id,a.audit_id,g.action_id,a.actor_id,a.event_type,a.permission_epoch,a.recorded_at
            FROM cp_governance_audit a JOIN cp_governed_action g ON g.action_id=a.subject_ref
            JOIN cp_task t ON t.control_task_id=g.task_id AND t.tenant_id=a.tenant_id
            ""","recorded_at,audit_id");
        section(out,"targetReceipts",ids,"""
            SELECT g.task_id AS control_task_id,r.action_id,r.receipt_id,r.before_version,r.after_version,
                   r.applied_attempt_id,r.applied_at FROM fixture_target_receipt r JOIN cp_governed_action g USING(action_id)
            ""","applied_at,receipt_id");
        section(out,"taskArtifacts",ids,"SELECT control_task_id,artifact_id,version FROM cp_artifact","version");
        section(out,"inboxDeliveries",ids,"SELECT control_task_id,delivery_id,artifact_id,acknowledged FROM cp_inbox","delivery_id");
        return new Trace(taskId,root?"GRAPH_ROOT":graph!=null?"GRAPH_CHILD":"TASK",graph,nodes,edges,revisions,inputs,out);
    }
}
