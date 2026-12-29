package io.agentpoc.worker;

import io.agentpoc.worker.WorkerGateway.ManagedLease;
import io.agentpoc.worker.WorkspaceContract.*;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;

/** Worker-side private scratch directories for the bounded fixture file contract.
 * Not a security sandbox; OS isolation is a separate deployment responsibility. */
public final class WorkspaceFileLayer implements AutoCloseable {
    private final ManagedLease binding;
    private final Path root,snapshotDir,stageDir;
    public WorkspaceFileLayer(ManagedLease binding)throws IOException{
        this.binding=Objects.requireNonNull(binding);
        root=Files.createTempDirectory("agent-poc-workspace-layer-");
        snapshotDir=Files.createDirectory(root.resolve("snapshot"));
        stageDir=Files.createDirectory(root.resolve("stage"));
    }
    public Path materialize(Snapshot snapshot)throws IOException{
        Artifact a=snapshot.artifact();var b=binding.binding();
        if(!b.workspaceId().equals(a.workspaceId())||b.workspaceRevision()!=snapshot.snapshotRevision()||
            a.revision()<1||a.revision()>snapshot.snapshotRevision()||!WorkspaceContract.readPath(a.path()))
            throw new IOException("Snapshot is not bound to this execution");
        byte[] content=decode(snapshot.contentBase64(),a.contentDigest());
        Path file=snapshotDir.resolve(a.path());
        Files.createDirectories(file.getParent());Files.write(file,content,StandardOpenOption.CREATE_NEW);
        return file;
    }
    public StageRequest stage(Grant grant,byte[] content)throws IOException{
        var b=binding.binding();var l=binding.lease();
        if(!l.attemptId().equals(grant.attemptId())||l.leaseEpoch()!=grant.leaseEpoch()||
            !l.controlTaskId().equals(grant.controlTaskId())||!b.sessionId().equals(grant.sessionId())||
            !b.workspaceId().equals(grant.workspaceId())||b.workspaceRevision()!=grant.baseRevision()||
            !WorkspaceContract.outputPath(grant.path())||content==null||content.length<1||content.length>WorkspaceContract.MAX_BYTES)
            throw new IOException("Stage is not authorized by the bound grant");
        Path path=stageDir.resolve(grant.path());Files.createDirectories(path.getParent());
        Files.write(path,content,StandardOpenOption.CREATE_NEW);
        byte[] actual=Files.readAllBytes(path);
        return new StageRequest(l.leaseEpoch(),grant.grantId(),CheckpointContract.digest(actual),WorkspaceContract.encode(actual));
    }
    public byte[] stagedFile(Grant grant)throws IOException{
        if(!binding.lease().attemptId().equals(grant.attemptId())||!WorkspaceContract.outputPath(grant.path()))
            throw new IOException("Not this attempt's stage");
        return Files.readAllBytes(stageDir.resolve(grant.path()));
    }
    private static byte[] decode(String data,String digest)throws IOException{
        try{return WorkspaceContract.decode(data,digest);}catch(IllegalArgumentException e){throw new IOException("Workspace integrity failed",e);}
    }
    @Override public void close()throws IOException{
        try(var paths=Files.walk(root)){for(var p:paths.sorted(Comparator.reverseOrder()).toList())Files.deleteIfExists(p);}
    }
}
