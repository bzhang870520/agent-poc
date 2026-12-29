package io.agentpoc.worker;

import io.agentpoc.domain.Contracts.Lease;
import io.agentpoc.graph.GraphService;
import io.agentpoc.registry.FixtureRegistry;
import io.agentpoc.worker.WorkerGateway.ManagedLease;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.*;
import io.agentscope.core.model.*;
import io.agentscope.core.state.InMemoryAgentStateStore;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.Toolkit;
import io.agentscope.harness.agent.HarnessAgent;
import reactor.core.publisher.Flux;
import java.io.IOException;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;

/** Actual AgentScope Java HarnessAgent + tool loop. Scripted offline Model, not a paid provider. */
public final class AgentScopeHarnessRuntime implements RuntimeAdapter {
    @Override public String kind(){return WorkerGateway.HARNESS;}
    @Override public String run(String seed)throws IOException{throw new IOException("Harness supports local graph profile only");}
    public record Evidence(String result,int modelCalls,int toolCalls,String sessionId) {}
    @Override public String runGraph(ManagedLease managed)throws IOException{return runWithEvidence(managed).result();}
    public Evidence runWithEvidence(ManagedLease managed)throws IOException{
        var lease=managed.lease();var binding=managed.binding();
        if(CheckpointContract.RESUME.equals(binding.recoveryMode()))throw new IOException("Selected native checkpoint requires the checkpoint-aware runtime");
        if(!WorkerGateway.HARNESS.equals(binding.runtimeKind())||!WorkerGateway.HARNESS_VERSION.equals(binding.runtimeVersion())||
            !WorkerGateway.LOCAL_GRAPH.equals(binding.runtimeProfile())||!"GENERAL_AGENT".equals(binding.workerType())||
            !FixtureRegistry.VERSION.equals(lease.capabilityVersion())||!"READ_ONLY".equals(binding.workspaceAccess())||
            !RuntimeAdapter.validSeed(lease.inputArtifactRef())||lease.graphWork()==null||
            !Set.of(GraphService.PREPARE,GraphService.ANALYZE_LOCAL,GraphService.COMBINE).contains(lease.capabilityId()))
            throw new IOException("Unsupported Harness fixture binding");
        Path temp=Files.createTempDirectory("agent-poc-agentscope-");
        var model=new ScriptedModel();var tool=new GraphTool(lease);
        var toolkit=new Toolkit();toolkit.registerTool(tool);
        try(var agent=HarnessAgent.builder().name("fixture-graph").sysPrompt("Invoke fixture_graph once; return only its result.")
            .model(model).toolkit(toolkit).workspace(temp).stateStore(new InMemoryAgentStateStore())
            .disableFilesystemTools().disableShellTool().disableWebTools().disableSubagents().disableDynamicSubagents()
            .skillsEnabled(false).disableDynamicSkills().disableDefaultWorkspaceSkills().disableMemoryTools().disableMemoryHooks()
            .disableTranscript().disableSessionPersistence().disableWorkspaceContext().disableAtPathExpansion().disableToolsConfig()
            .disableCompaction().disableToolResultEviction().enableMetaTool(false).enableTaskList(false).enableAgentTracingLog(false)
            .maxIters(3).build()){
            var ctx=RuntimeContext.builder().userId("fixture-worker").sessionId(binding.sessionId()).build();
            Msg result=agent.call("Execute the authorized local graph node.",ctx).block(Duration.ofSeconds(10));
            if(result==null||model.calls.get()!=2||tool.calls.get()!=1||!Objects.equals(model.toolOutput,result.getTextContent()))
                throw new IOException("Harness did not produce exactly one tool observation and final answer");
            return new Evidence(result.getTextContent(),model.calls.get(),tool.calls.get(),binding.sessionId());
        }catch(RuntimeException e){throw new IOException("AgentScope Harness fixture execution failed",e);}
        finally{try(var paths=Files.walk(temp)){for(Path p:paths.sorted(Comparator.reverseOrder()).toList())Files.deleteIfExists(p);}}
    }
    public static final class GraphTool {
        private final Lease lease;final AtomicInteger calls=new AtomicInteger();
        GraphTool(Lease lease){this.lease=lease;}
        @Tool(name="fixture_graph",description="Compute the fixed synthetic read-only graph node from the bound immutable inputs.")
        public ToolResultBlock execute(){
            if(calls.incrementAndGet()!=1)throw new IllegalStateException("Tool repeated");
            return ToolResultBlock.of(List.of(TextBlock.builder().text(GraphService.expected(lease.capabilityId(),lease.inputArtifactRef(),lease.graphWork())).build()));
        }
    }
    private static final class ScriptedModel implements Model {
        final AtomicInteger calls=new AtomicInteger();String toolOutput;
        @Override public String getModelName(){return "fixture-scripted-no-network";}
        @Override public Flux<ChatResponse> stream(List<Msg> messages,List<ToolSchema> tools,GenerateOptions options){
            return Flux.defer(()->{
                int round=calls.incrementAndGet();
                if(round==1){
                    if(tools==null||tools.stream().noneMatch(t->"fixture_graph".equals(t.getName())))return Flux.error(new IllegalStateException("Fixture tool missing"));
                    return Flux.just(ChatResponse.builder().content(List.of(ToolUseBlock.builder().id("fixture-call-1").name("fixture_graph")
                        .input(Map.of()).build())).finishReason("tool_calls").usage(new ChatUsage(0,0,0)).build());
                }
                if(round!=2)return Flux.error(new IllegalStateException("Unexpected model round"));
                var results=messages.stream().flatMap(m->m.getContentBlocks(ToolResultBlock.class).stream())
                    .filter(b->"fixture-call-1".equals(b.getId())&&"fixture_graph".equals(b.getName())).toList();
                if(results.size()!=1||results.getFirst().getOutput().size()!=1||!(results.getFirst().getOutput().getFirst() instanceof TextBlock text))
                    return Flux.error(new IllegalStateException("Expected actual tool result"));
                toolOutput=text.getText();
                return Flux.just(ChatResponse.builder().content(List.of(TextBlock.builder().text(toolOutput).build()))
                    .finishReason("stop").usage(new ChatUsage(0,0,0)).build());
            });
        }
    }
}
