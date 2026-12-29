package io.agentpoc.worker;

import io.agentpoc.domain.Contracts.Lease;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;
import java.util.HexFormat;

/** Opaque native completed-turn state; not a portable transcript or a business-effect receipt. */
public final class CheckpointContract {
    private CheckpointContract(){}
    public static final String FORMAT="agentscope-json-file-state@2.0.5-v1";
    public static final String RESUME="RESUME_COMPATIBLE_CHECKPOINT";
    public static final int MAX_BYTES=65_536;
    public record Publish(long leaseEpoch,long workspaceRevision,String format,String contentDigest,String contentBase64) {}
    public record Descriptor(String checkpointId,String sourceAttemptId,long leaseEpoch,String sessionId,String controlTaskId,
        String workspaceId,long workspaceRevision,String runtimeKind,String runtimeVersion,String format,String inputDigest,String contentDigest) {}
    public record Payload(Descriptor descriptor,String contentBase64) {}
    public static String digest(byte[] bytes){
        try{return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));}
        catch(NoSuchAlgorithmException e){throw new IllegalStateException(e);}
    }
    // Length-prefixed canonical ordered fields, not delimiter-based concatenation.
    public static String inputDigest(Lease l){
        var b=new StringBuilder();
        add(b,l.controlTaskId());add(b,l.capabilityId());add(b,l.capabilityVersion());add(b,l.inputArtifactRef());
        if(l.graphWork()!=null){
            var g=l.graphWork();add(b,g.graphId());add(b,g.nodeId());add(b,Integer.toString(g.inputs().size()));
            for(var i:g.inputs()){add(b,i.name());add(b,i.artifactId());add(b,Integer.toString(i.version()));add(b,i.contents());}
        }
        return digest(b.toString().getBytes(StandardCharsets.UTF_8));
    }
    private static void add(StringBuilder b,String s){b.append(s.length()).append(':').append(s);}
    public static byte[] decode(String encoded,String expected){
        if(encoded==null||encoded.length()>((MAX_BYTES+2)/3)*4||expected==null||!expected.matches("[0-9a-f]{64}"))
            throw new IllegalArgumentException("Invalid bounded checkpoint");
        byte[] bytes=Base64.getDecoder().decode(encoded);
        if(bytes.length==0||bytes.length>MAX_BYTES||!digest(bytes).equals(expected))
            throw new IllegalArgumentException("Checkpoint digest or size mismatch");
        return bytes;
    }
    public static boolean supports(String kind,String version,String format){
        return WorkerGateway.HARNESS.equals(kind)&&WorkerGateway.HARNESS_VERSION.equals(version)&&FORMAT.equals(format);
    }
}
