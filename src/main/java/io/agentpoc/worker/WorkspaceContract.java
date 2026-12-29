package io.agentpoc.worker;

import java.util.Base64;

/** Fixture-only internal workspace file versions; not Task completion artifacts or external business writes. */
public final class WorkspaceContract {
    private WorkspaceContract(){}
    public static final String SEED="inputs/seed.txt";
    public static final int MAX_BYTES=16_384;
    public record GrantRequest(String attemptId,long leaseEpoch,long baseRevision,String path) {}
    public record Grant(String grantId,String workspaceId,String sessionId,String controlTaskId,String attemptId,long leaseEpoch,
                        long baseRevision,String path) {}
    public record StageRequest(long leaseEpoch,String grantId,String contentDigest,String contentBase64) {}
    public record Stage(Grant grant,String contentDigest,int byteLength) {}
    public record Promote(long leaseEpoch,String grantId,long expectedRevision,String contentDigest) {}
    public record Artifact(String artifactId,String workspaceId,String path,long revision,String contentDigest,
                           String sourceAttemptId,String grantId) {}
    public record Snapshot(long snapshotRevision,Artifact artifact,String contentBase64) {}
    public record Promotion(long baseRevision,Artifact artifact,boolean replayed) {}
    public static boolean outputPath(String path){return path!=null&&path.matches("outputs/[A-Za-z0-9_-]{1,64}[.]txt");}
    public static boolean readPath(String path){return SEED.equals(path)||outputPath(path);}
    public static byte[] decode(String encoded,String digest){
        if(encoded==null||encoded.length()>((MAX_BYTES+2)/3)*4)throw new IllegalArgumentException("Workspace content too large");
        byte[] bytes=CheckpointContract.decode(encoded,digest);
        if(bytes.length>MAX_BYTES)throw new IllegalArgumentException("Workspace content too large");
        return bytes;
    }
    public static String encode(byte[] bytes){return Base64.getEncoder().encodeToString(bytes);}
}
