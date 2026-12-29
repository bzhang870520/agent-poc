package io.agentpoc.worker;

import io.agentpoc.graph.GraphService;
import io.agentpoc.registry.FixtureRegistry;
import io.agentpoc.worker.WorkerGateway.ManagedLease;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.TimeUnit;

/** Worker-side fixed Node ESM bridge to the actual pinned DSH production AgentLoop fixture.
 * No shell, arbitrary command, credential inheritance or network/model-provider configuration.
 * The control-plane service never launches this process. */
public final class DshHarnessRuntime implements RuntimeAdapter {
    private final ObjectMapper json;
    private final Path node;
    private final Path script;
    public DshHarnessRuntime(ObjectMapper json,Path node,Path workerDir){
        this.json=Objects.requireNonNull(json);
        this.node=node.toAbsolutePath().normalize();
        this.script=workerDir.toAbsolutePath().normalize().resolve("run.mjs");
    }
    public record Evidence(int protocolVersion,String runtimeVersion,String controlTaskId,String attemptId,long leaseEpoch,
                           String sessionId,String workspaceId,String result,int modelCalls,int toolCalls,
                           int sessionToolCalls,int sessionToolResults,int sessionEventCount,String turnEndReason) {}
    @Override public String kind(){return WorkerGateway.DSH;}
    @Override public String run(String input)throws IOException{throw new IOException("DSH fixture supports local graph profile only");}
    @Override public String runGraph(ManagedLease managed)throws IOException,InterruptedException{return runWithEvidence(managed).result();}
    public Evidence runWithEvidence(ManagedLease managed)throws IOException,InterruptedException{
        if(managed==null||managed.lease()==null||managed.binding()==null)throw new IOException("Managed binding required");
        var l=managed.lease();var b=managed.binding();
        if(!WorkerGateway.DSH.equals(b.runtimeKind())||!WorkerGateway.DSH_VERSION.equals(b.runtimeVersion())||
            !WorkerGateway.LOCAL_GRAPH.equals(b.runtimeProfile())||!"GENERAL_AGENT".equals(b.workerType())||
            !"READ_ONLY".equals(b.workspaceAccess())||!FixtureRegistry.VERSION.equals(l.capabilityVersion())||
            !RuntimeAdapter.validSeed(l.inputArtifactRef())||l.graphWork()==null||
            !Set.of(GraphService.PREPARE,GraphService.ANALYZE_LOCAL,GraphService.COMBINE).contains(l.capabilityId()))
            throw new IOException("Unsupported DSH fixture binding");
        if(!Files.isRegularFile(node)||!Files.isExecutable(node)||!Files.isRegularFile(script))throw new IOException("Pinned DSH worker or Node unavailable");
        var envelope=Map.of("protocolVersion",1,"controlTaskId",l.controlTaskId(),"attemptId",l.attemptId(),
            "leaseEpoch",l.leaseEpoch(),"sessionId",b.sessionId(),"workspaceId",b.workspaceId(),
            "capabilityId",l.capabilityId(),"capabilityVersion",l.capabilityVersion(),
            "inputArtifactRef",l.inputArtifactRef(),"graphWork",l.graphWork());
        byte[] input=json.writeValueAsBytes(envelope);
        if(input.length>16_384)throw new IOException("Fixture input too large");
        Path temp=Files.createTempDirectory("agent-poc-dsh-");
        Process process=null;
        try{
            Path stdout=temp.resolve("stdout.json"),stderr=temp.resolve("stderr.log");
            var builder=new ProcessBuilder(node.toString(),script.toString()).directory(temp.toFile())
                .redirectOutput(stdout.toFile()).redirectError(stderr.toFile());
            builder.environment().clear();
            builder.environment().put("HOME",temp.toString());builder.environment().put("DSH_HOME",temp.toString());
            builder.environment().put("TMPDIR",temp.toString());
            process=builder.start();
            try(var stdin=process.getOutputStream()){stdin.write(input);}
            if(!process.waitFor(Duration.ofSeconds(15).toMillis(),TimeUnit.MILLISECONDS))
                throw new IOException("DSH fixture process timed out");
            if(process.exitValue()!=0)throw new IOException("DSH fixture process failed");
            if(Files.size(stdout)>4096||Files.size(stderr)>16384)throw new IOException("DSH fixture output too large");
            Evidence e;
            try{e=json.readValue(Files.readString(stdout,StandardCharsets.UTF_8),Evidence.class);}
            catch(RuntimeException ex){throw new IOException("Invalid DSH fixture response",ex);}
            if(e==null||e.protocolVersion()!=1||!WorkerGateway.DSH_VERSION.equals(e.runtimeVersion())||
                !l.controlTaskId().equals(e.controlTaskId())||!l.attemptId().equals(e.attemptId())||l.leaseEpoch()!=e.leaseEpoch()||
                !b.sessionId().equals(e.sessionId())||!b.workspaceId().equals(e.workspaceId())||e.result()==null||e.result().length()>512||
                e.modelCalls()!=2||e.toolCalls()!=1||e.sessionToolCalls()!=1||e.sessionToolResults()!=1||e.sessionEventCount()<1||
                !"completed".equals(e.turnEndReason()))throw new IOException("DSH response does not match immutable binding or loop evidence");
            return e;
        }finally{
            if(process!=null&&process.isAlive()){process.destroyForcibly();process.waitFor(2,TimeUnit.SECONDS);}
            try(var paths=Files.walk(temp)){for(Path p:paths.sorted(Comparator.reverseOrder()).toList())Files.deleteIfExists(p);}
        }
    }
}
