package io.agentpoc.worker;

import io.agentpoc.domain.Contracts.Principal;
import io.agentpoc.domain.Failure;
import io.agentpoc.worker.WorkspaceContract.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Component;
import java.util.*;

/** Storage operations under WorkerGateway's transaction and lease/ownership checks.
 * Workspace row is the serialization point for revision promotion; no shared mutable file path. */
@Component
public class WorkspaceStore {
    private final JdbcTemplate db;
    public WorkspaceStore(JdbcTemplate db){this.db=db;}
    void initialize(String workspace){
        db.update("""
            INSERT INTO cp_workspace_artifact(artifact_id,workspace_id,path,revision,content_digest,content)
            SELECT workspace_id||':seed',workspace_id,'inputs/seed.txt',1,
                encode(sha256(convert_to(seed_artifact_ref,'UTF8')),'hex'),convert_to(seed_artifact_ref,'UTF8')
            FROM cp_workspace WHERE workspace_id=? ON CONFLICT(workspace_id,path,revision) DO NOTHING
            """,workspace);
    }
    long ownerHead(Principal caller,String workspace){
        return db.query("""
            SELECT revision FROM cp_workspace WHERE workspace_id=? AND tenant_id=? AND owner_principal_id=? FOR SHARE
            """,(r,n)->r.getLong(1),workspace,caller.tenantId(),caller.principalId()).stream().findFirst().orElseThrow(Failure::missing);
    }
    private static final RowMapper<Grant> GRANT=(r,n)->new Grant(r.getString("grant_id"),r.getString("workspace_id"),
        r.getString("session_id"),r.getString("control_task_id"),r.getString("attempt_id"),r.getLong("lease_epoch"),
        r.getLong("base_revision"),r.getString("path"));
    Grant grantForAttempt(String attempt){
        return db.query("SELECT * FROM cp_workspace_write_grant WHERE attempt_id=?",GRANT,attempt).stream().findFirst().orElse(null);
    }
    Grant grant(String grant){
        return db.query("SELECT * FROM cp_workspace_write_grant WHERE grant_id=?",GRANT,grant).stream().findFirst().orElseThrow(Failure::missing);
    }
    Grant issue(String workspace,String session,String task,String attempt,long epoch,long revision,String path){
        var prior=grantForAttempt(attempt);
        if(prior!=null){
            if(prior.baseRevision()!=revision||!prior.path().equals(path))throw Failure.conflict("Attempt already has another workspace grant");
            return prior;
        }
        var g=new Grant(UUID.randomUUID().toString(),workspace,session,task,attempt,epoch,revision,path);
        db.update("""
            INSERT INTO cp_workspace_write_grant(grant_id,workspace_id,session_id,control_task_id,attempt_id,lease_epoch,base_revision,path)
            VALUES (?,?,?,?,?,?,?,?)
            """,g.grantId(),workspace,session,task,attempt,epoch,revision,path);
        return g;
    }
    private record Bytes(String digest,byte[] value){}
    Stage stage(Grant grant,byte[] content,String digest){
        rejectCollected(grant);
        var prior=db.query("SELECT content_digest,content FROM cp_workspace_stage WHERE grant_id=?",
            (r,n)->new Bytes(r.getString(1),r.getBytes(2)),grant.grantId()).stream().findFirst().orElse(null);
        if(prior!=null){
            if(!prior.digest().equals(digest)||!Arrays.equals(prior.value(),content))throw Failure.conflict("Stage already committed with different bytes");
        }else db.update("INSERT INTO cp_workspace_stage(grant_id,content_digest,content) VALUES (?,?,?)",grant.grantId(),digest,content);
        return new Stage(grant,digest,content.length);
    }
    private static Artifact artifact(java.sql.ResultSet r)throws java.sql.SQLException{
        return new Artifact(r.getString("artifact_id"),r.getString("workspace_id"),r.getString("path"),r.getLong("revision"),
            r.getString("content_digest"),r.getString("source_attempt_id"),r.getString("grant_id"));
    }
    Snapshot snapshot(String workspace,long revision,String path){
        return db.query("""
            SELECT * FROM cp_workspace_artifact WHERE workspace_id=? AND path=? AND revision<=?
            ORDER BY revision DESC LIMIT 1
            """,(r,n)->{
            byte[] bytes=r.getBytes("content");Artifact a=artifact(r);
            if(!CheckpointContract.digest(bytes).equals(a.contentDigest()))throw Failure.conflict("Workspace artifact integrity failed");
            return new Snapshot(revision,a,WorkspaceContract.encode(bytes));
        },workspace,path,revision).stream().findFirst().orElseThrow(Failure::missing);
    }
    private void rejectCollected(Grant grant){
        if(Boolean.TRUE.equals(db.queryForObject("SELECT EXISTS(SELECT 1 FROM cp_workspace_stage_gc WHERE grant_id=?)",Boolean.class,grant.grantId())))
            throw Failure.conflict("Stage payload was collected and cannot be recreated");
    }
    Promotion promote(Grant grant,long expected,String digest,Runnable requireLive){
        // Always lock the head after attempt/task. This makes CAS and immutable artifact insertion atomic.
        long head=db.queryForObject("SELECT revision FROM cp_workspace WHERE workspace_id=? FOR UPDATE",Long.class,grant.workspaceId());
        var previous=db.query("SELECT * FROM cp_workspace_artifact WHERE grant_id=?",(r,n)->artifact(r),grant.grantId());
        if(expected!=grant.baseRevision())throw Failure.conflict("Promotion revision is not the permitted base");
        if(!previous.isEmpty()){
            var a=previous.getFirst();
            if(!a.contentDigest().equals(digest))throw Failure.conflict("Promotion replay digest differs");
            requireLive.run();
            return new Promotion(expected,a,true); // exact replay never advances head
        }
        if(head!=expected||head==Long.MAX_VALUE)throw Failure.conflict("Workspace head changed; obtain a new binding/grant");
        rejectCollected(grant);
        var bytes=db.query("SELECT content_digest,content FROM cp_workspace_stage WHERE grant_id=?",
            (r,n)->new Bytes(r.getString(1),r.getBytes(2)),grant.grantId()).stream().findFirst().orElseThrow(Failure::missing);
        if(!bytes.digest().equals(digest)||!CheckpointContract.digest(bytes.value()).equals(digest))
            throw Failure.conflict("Staged content digest mismatch");
        requireLive.run();
        int updated=db.update("UPDATE cp_workspace SET revision=? WHERE workspace_id=? AND revision=?",head+1,grant.workspaceId(),head);
        if(updated!=1)throw Failure.conflict("Workspace head changed");
        var a=new Artifact(UUID.randomUUID().toString(),grant.workspaceId(),grant.path(),head+1,digest,grant.attemptId(),grant.grantId());
        db.update("""
            INSERT INTO cp_workspace_artifact(artifact_id,workspace_id,path,revision,content_digest,content,source_attempt_id,grant_id)
            VALUES (?,?,?,?,?,?,?,?)
            """,a.artifactId(),a.workspaceId(),a.path(),a.revision(),a.contentDigest(),bytes.value(),a.sourceAttemptId(),a.grantId());
        return new Promotion(expected,a,false);
    }
}
