package io.agentpoc.worker;

import io.agentpoc.domain.Contracts.Principal;
import io.agentpoc.domain.Failure;
import io.agentpoc.worker.WorkspaceDelegationContract.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Component;
import java.time.OffsetDateTime;
import java.util.*;

/** Called inside TaskService / WorkerGateway transactions. Revocation serializes on
 * the delegation row; all use/commit operations hold a shared row lock. */
@Component
public class WorkspaceDelegationStore {
    private final JdbcTemplate db;
    public WorkspaceDelegationStore(JdbcTemplate db){this.db=db;}
    private static final String SELECT="""
        SELECT d.*,CASE WHEN d.revoked_at IS NOT NULL THEN 'REVOKED'
             WHEN d.expires_at<=clock_timestamp() THEN 'EXPIRED' ELSE 'ACTIVE' END AS state
        FROM cp_workspace_delegation d
        """;
    private static final RowMapper<Delegation> VIEW=(r,n)->{
        OffsetDateTime revoked=r.getObject("revoked_at",OffsetDateTime.class);
        return new Delegation(r.getString("delegation_id"),r.getString("workspace_id"),r.getString("tenant_id"),
            r.getString("owner_principal_id"),r.getString("delegate_principal_id"),r.getString("grant_key"),
            r.getLong("snapshot_revision"),r.getString("read_path"),r.getString("write_path"),r.getInt("ttl_seconds"),
            r.getObject("expires_at",OffsetDateTime.class).toInstant(),revoked==null?null:revoked.toInstant(),r.getString("state"));
    };
    private Delegation get(String id,String lock){
        return db.query(SELECT+" WHERE d.delegation_id=?"+lock,VIEW,id).stream().findFirst().orElseThrow(Failure::missing);
    }
    private Delegation byKey(String workspace,String key){
        return db.query(SELECT+" WHERE d.workspace_id=? AND d.grant_key=?",VIEW,workspace,key).stream().findFirst().orElse(null);
    }
    private static Delegation active(Delegation d){
        if(!"ACTIVE".equals(d.state()))throw Failure.forbidden();
        return d;
    }
    private static void owner(Principal caller,String workspace,Delegation d){
        if(!d.workspaceId().equals(workspace)||!d.tenantId().equals(caller.tenantId())||!d.ownerPrincipalId().equals(caller.principalId()))
            throw Failure.missing();
    }
    Delegation issue(Principal caller,String workspace,Issue request,WorkspaceStore files){
        // Serialize issuing the same client grant key on Workspace (never lock an existing delegation after taking the Workspace lock).
        long head=db.query("""
            SELECT revision FROM cp_workspace WHERE workspace_id=? AND tenant_id=? AND owner_principal_id=? FOR UPDATE
            """,(r,n)->r.getLong(1),workspace,caller.tenantId(),caller.principalId()).stream().findFirst().orElseThrow(Failure::missing);
        Delegation prior=byKey(workspace,request.grantKey());
        if(prior!=null){
            if(!prior.delegatePrincipalId().equals(request.delegatePrincipalId())||prior.snapshotRevision()!=request.snapshotRevision()||
                !prior.readPath().equals(request.readPath())||!Objects.equals(prior.writePath(),request.writePath())||prior.ttlSeconds()!=request.ttlSeconds())
                throw Failure.conflict("Grant key already used for another scope");
            return prior; // even revoked/expired: exact retry never creates or renews authority
        }
        if(request.snapshotRevision()>head||request.writePath()!=null&&request.snapshotRevision()!=head)
            throw Failure.conflict("Delegation revision not eligible");
        files.snapshot(workspace,request.snapshotRevision(),request.readPath()); // must exist
        String id=UUID.randomUUID().toString();
        db.update("""
            INSERT INTO cp_workspace_delegation(delegation_id,workspace_id,tenant_id,owner_principal_id,delegate_principal_id,
                grant_key,snapshot_revision,read_path,write_path,ttl_seconds,expires_at)
            VALUES (?,?,?,?,?,?,?,?,?,?,clock_timestamp()+make_interval(secs=>?))
            """,id,workspace,caller.tenantId(),caller.principalId(),request.delegatePrincipalId(),request.grantKey(),
            request.snapshotRevision(),request.readPath(),request.writePath(),request.ttlSeconds(),request.ttlSeconds());
        return get(id,"");
    }
    Delegation revoke(Principal caller,String workspace,String id){
        Delegation d=get(id," FOR UPDATE OF d");owner(caller,workspace,d);
        db.update("UPDATE cp_workspace_delegation SET revoked_at=COALESCE(revoked_at,clock_timestamp()) WHERE delegation_id=?",id);
        return get(id,"");
    }
    Delegation delegate(Principal caller,String workspace,String id){
        Delegation d=get(id," FOR SHARE OF d");
        if(!d.workspaceId().equals(workspace)||!d.tenantId().equals(caller.tenantId())||!d.delegatePrincipalId().equals(caller.principalId()))
            throw Failure.missing();
        return active(get(d.delegationId(),"")); // re-read database clock after acquiring the row lock
    }
    String seed(Delegation grant){
        return db.queryForObject("SELECT seed_artifact_ref FROM cp_workspace WHERE workspace_id=?",String.class,grant.workspaceId());
    }
    void bindTask(String task,String delegation){
        db.update("INSERT INTO cp_workspace_task_delegation(control_task_id,delegation_id) VALUES (?,?)",task,delegation);
    }
    public Delegation forTask(String task){
        return db.query(SELECT+" JOIN cp_workspace_task_delegation b USING(delegation_id) JOIN cp_task t USING(control_task_id)"+
            " WHERE b.control_task_id=? AND t.tenant_id=d.tenant_id AND t.caller_principal_id=d.delegate_principal_id FOR SHARE OF d",
            VIEW,task).stream().findFirst().orElse(null);
    }
    public Delegation requireForTask(String task){
        Delegation d=forTask(task);
        if(d==null){
            // A malformed or mismatched linkage must never turn into an ordinary owner binding.
            if(Boolean.TRUE.equals(db.queryForObject("SELECT EXISTS(SELECT 1 FROM cp_workspace_task_delegation WHERE control_task_id=?)",Boolean.class,task)))
                throw Failure.forbidden();
            return null;
        }
        return active(get(d.delegationId(),""));
    }
    public static void read(Delegation d,String path){
        if(d!=null&&!d.readPath().equals(path))throw Failure.forbidden();
    }
    public static void write(Delegation d,String path){
        if(d!=null&&!Objects.equals(d.writePath(),path))throw Failure.forbidden();
    }
}
