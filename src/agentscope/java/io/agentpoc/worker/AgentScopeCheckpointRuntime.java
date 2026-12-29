package io.agentpoc.worker;

import io.agentpoc.domain.Contracts.Lease;
import io.agentpoc.graph.GraphService;
import io.agentpoc.registry.FixtureRegistry;
import io.agentpoc.worker.CheckpointContract.*;
import io.agentpoc.worker.WorkerGateway.ManagedLease;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.*;
import io.agentscope.core.model.*;
import io.agentscope.core.state.JsonFileAgentStateStore;
import io.agentscope.core.tool.Toolkit;
import io.agentscope.harness.agent.HarnessAgent;
import reactor.core.publisher.Flux;
import tools.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.TimeUnit;

/** Worker-side, fixture-only completed-turn checkpoint bridge. Each turn gets a fresh JVM and private state directory. */
public final class AgentScopeCheckpointRuntime {
    public record Evidence(String result,String historicalMarker,int modelCalls,int toolCalls,long processId,String contentBase64,String contentDigest) {}
    public record Request(ManagedLease lease,Payload restore) {}
    private final ObjectMapper json;
    public AgentScopeCheckpointRuntime(ObjectMapper json){this.json=Objects.requireNonNull(json);}
    public Evidence checkpoint(ManagedLease lease)throws IOException,InterruptedException{return invoke(new Request(lease,null));}
    public Evidence resume(ManagedLease lease,Payload restore)throws IOException,InterruptedException{
        if(restore==null)throw new IOException("Selected native state required");
        return invoke(new Request(lease,restore));
    }
    private static void validate(Request request)throws IOException{
        var l=request.lease().lease();var b=request.lease().binding();
        if(!CheckpointContract.supports(b.runtimeKind(),b.runtimeVersion(),CheckpointContract.FORMAT)||
            !WorkerGateway.LOCAL_GRAPH.equals(b.runtimeProfile())||!"READ_ONLY".equals(b.workspaceAccess())||
            !"GENERAL_AGENT".equals(b.workerType())||!FixtureRegistry.VERSION.equals(l.capabilityVersion())||
            !RuntimeAdapter.validSeed(l.inputArtifactRef())||l.graphWork()==null||
            !Set.of(GraphService.PREPARE,GraphService.ANALYZE_LOCAL,GraphService.COMBINE).contains(l.capabilityId())||
            !b.sessionId().matches("[0-9a-f-]{36}"))throw new IOException("Unsupported checkpoint fixture binding");
        if(request.restore()==null){
            if(CheckpointContract.RESUME.equals(b.recoveryMode())||b.resumeCheckpoint()!=null)throw new IOException("Selected state cannot be silently discarded");
        }else{
            var c=request.restore().descriptor();
            if(!CheckpointContract.RESUME.equals(b.recoveryMode())||c==null||!c.equals(b.resumeCheckpoint())||
                !CheckpointContract.supports(c.runtimeKind(),c.runtimeVersion(),c.format())||
                !c.sessionId().equals(b.sessionId())||!c.controlTaskId().equals(l.controlTaskId())||
                !c.workspaceId().equals(b.workspaceId())||c.workspaceRevision()!=b.workspaceRevision()||
                !c.sourceAttemptId().equals(b.previousAttemptId())||c.leaseEpoch()+1!=l.leaseEpoch()||
                !c.inputDigest().equals(CheckpointContract.inputDigest(l)))throw new IOException("Checkpoint provenance mismatch");
            try{CheckpointContract.decode(request.restore().contentBase64(),c.contentDigest());}
            catch(IllegalArgumentException e){throw new IOException("Checkpoint integrity failed",e);}
        }
    }
    private Evidence invoke(Request request)throws IOException,InterruptedException{
        validate(request);
        Path dir=Files.createTempDirectory("agent-poc-native-checkpoint-");
        Process child=null;
        try{
            Path input=dir.resolve("request.json"),output=dir.resolve("response.json");
            byte[] in=json.writeValueAsBytes(request);
            if(in.length>100_000)throw new IOException("Checkpoint request too large");
            Files.write(input,in);
            String cp=System.getProperty("surefire.test.class.path",System.getProperty("java.class.path"));
            // Resolve any relative entries before setting private working directory.
            String classpath=Arrays.stream(cp.split(java.util.regex.Pattern.quote(java.io.File.pathSeparator)))
                .map(x->Path.of(x).toAbsolutePath().normalize().toString()).collect(java.util.stream.Collectors.joining(java.io.File.pathSeparator));
            var builder=new ProcessBuilder(Path.of(System.getProperty("java.home"),"bin","java").toString(),
                "-Duser.home="+dir,"-Djava.io.tmpdir="+dir,"-cp",classpath,AgentScopeCheckpointRuntime.class.getName(),
                input.toString(),output.toString()).directory(dir.toFile())
                .redirectOutput(dir.resolve("stdout.log").toFile()).redirectError(dir.resolve("stderr.log").toFile());
            builder.environment().clear();builder.environment().put("HOME",dir.toString());
            child=builder.start();
            if(!child.waitFor(30,TimeUnit.SECONDS))throw new IOException("Native checkpoint process timeout");
            if(child.exitValue()!=0||!Files.isRegularFile(output)||Files.size(output)>100_000)
                throw new IOException("Native checkpoint process failed (exit "+child.exitValue()+")");
            Evidence e=json.readValue(Files.readAllBytes(output),Evidence.class);
            boolean resumed=request.restore()!=null;
            var l=request.lease().lease();
            if(e.processId()!=child.pid()||e.modelCalls()!=(resumed?1:2)||e.toolCalls()!=(resumed?0:1)||
                !GraphService.expected(l.capabilityId(),l.inputArtifactRef(),l.graphWork()).equals(e.result())||
                e.historicalMarker()==null||!e.historicalMarker().matches("marker:[0-9a-f-]{36}"))throw new IOException("Native checkpoint evidence mismatch");
            if(resumed){
                if(e.contentBase64()!=null||e.contentDigest()!=null)throw new IOException("Unexpected checkpoint export");
            }else CheckpointContract.decode(e.contentBase64(),e.contentDigest());
            return e;
        }finally{
            if(child!=null&&child.isAlive()){child.destroyForcibly();child.waitFor(2,TimeUnit.SECONDS);}
            try(var paths=Files.walk(dir)){for(Path p:paths.sorted(Comparator.reverseOrder()).toList())Files.deleteIfExists(p);}
        }
    }
    public static void main(String[] args)throws Exception{
        if(args.length!=2)throw new IllegalArgumentException("Fixed fixture request and response paths required");
        var json=new ObjectMapper();
        Request request=json.readValue(Files.readAllBytes(Path.of(args[0])),Request.class);validate(request);
        Path root=Path.of(args[0]).toAbsolutePath().getParent();
        Files.write(Path.of(args[1]),json.writeValueAsBytes(nativeTurn(request,root)));
    }
    private static Evidence nativeTurn(Request request,Path root)throws Exception{
        var managed=request.lease();var l=managed.lease();var b=managed.binding();
        boolean resume=request.restore()!=null;
        Path state=root.resolve("state"),workspace=Files.createDirectory(root.resolve("workspace"));
        Path file=state.resolve("fixture-worker").resolve(b.sessionId()).resolve("agent_state.json");
        if(resume){
            Files.createDirectories(file.getParent());
            Files.write(file,CheckpointContract.decode(request.restore().contentBase64(),request.restore().descriptor().contentDigest()));
        }
        var toolkit=new Toolkit();var tool=new AgentScopeHarnessRuntime.GraphTool(l);toolkit.registerTool(tool);
        var model=new CheckpointModel(resume);
        try(var agent=HarnessAgent.builder().name("fixture-native-checkpoint")
            .sysPrompt("Use the authorized fixture tool once on a new turn; on recovery use only the previous completed observation.")
            .model(model).toolkit(toolkit).workspace(workspace).stateStore(new JsonFileAgentStateStore(state))
            .disableFilesystemTools().disableShellTool().disableWebTools().disableSubagents().disableDynamicSubagents()
            .skillsEnabled(false).disableDynamicSkills().disableDefaultWorkspaceSkills().disableMemoryTools().disableMemoryHooks()
            .disableTranscript().disableWorkspaceContext().disableAtPathExpansion().disableToolsConfig()
            .disableCompaction().disableToolResultEviction().enableMetaTool(false).enableTaskList(false).enableAgentTracingLog(false)
            .maxIters(3).build()){
            var ctx=RuntimeContext.builder().userId("fixture-worker").sessionId(b.sessionId()).build();
            Msg result=agent.call(resume?"Recover the previous completed observation.":"Execute the authorized local graph node.",ctx)
                .block(Duration.ofSeconds(10));
            if(result==null||!Objects.equals(result.getTextContent(),resume?model.observation:model.marker+"\n"+model.observation))
                throw new IOException("Unexpected native turn response");
        }
        if(model.calls!=(resume?1:2)||tool.calls.get()!=(resume?0:1))throw new IOException("Completed tool replay or missing model round");
        String content=null,digest=null;
        if(!resume){
            if(!Files.isRegularFile(file)||Files.size(file)>CheckpointContract.MAX_BYTES)throw new IOException("Missing bounded native agent_state.json");
            byte[] bytes=Files.readAllBytes(file);
            content=Base64.getEncoder().encodeToString(bytes);digest=CheckpointContract.digest(bytes);
        }
        return new Evidence(model.observation,model.marker,model.calls,tool.calls.get(),ProcessHandle.current().pid(),content,digest);
    }
    private static final class CheckpointModel implements Model{
        final boolean resume;int calls;String marker,observation;
        CheckpointModel(boolean resume){this.resume=resume;}
        @Override public String getModelName(){return "fixture-native-offline";}
        @Override public Flux<ChatResponse> stream(List<Msg> messages,List<ToolSchema> tools,GenerateOptions options){
            return Flux.defer(()->{
                calls++;
                if(!resume&&calls==1){
                    marker="marker:"+UUID.randomUUID(); // only inserted in the first completed assistant response
                    return Flux.just(ChatResponse.builder().content(List.of(ToolUseBlock.builder().id("fixture-native-call").name("fixture_graph")
                        .input(Map.of()).build())).finishReason("tool_calls").usage(new ChatUsage(0,0,0)).build());
                }
                if(calls!=(resume?1:2))return Flux.error(new IllegalStateException("Unexpected round"));
                var results=messages.stream().flatMap(m->m.getContentBlocks(ToolResultBlock.class).stream())
                    .filter(x->"fixture-native-call".equals(x.getId())&&"fixture_graph".equals(x.getName())).toList();
                if(results.size()!=1||results.getFirst().getOutput().size()!=1||!(results.getFirst().getOutput().getFirst() instanceof TextBlock text))
                    return Flux.error(new IllegalStateException("Historical tool observation missing"));
                observation=text.getText();
                if(resume){
                    var markers=messages.stream().filter(m->m.getRole()==MsgRole.ASSISTANT)
                        .map(Msg::getTextContent).filter(Objects::nonNull).filter(t->t.matches("marker:[0-9a-f-]{36}\\n[^\\n]+")).toList();
                    if(markers.size()!=1||!markers.getFirst().endsWith("\n"+observation))
                        return Flux.error(new IllegalStateException("Historical completed assistant marker missing"));
                    marker=markers.getFirst().substring(0,43);
                }
                return Flux.just(ChatResponse.builder().content(List.of(TextBlock.builder().text(resume?observation:marker+"\n"+observation).build()))
                    .finishReason("stop").usage(new ChatUsage(0,0,0)).build());
            });
        }
    }
}
