package io.agentpoc.worker;

import io.agentpoc.domain.Contracts.Completion;
import io.agentpoc.registry.FixtureRegistry;
import io.agentpoc.domain.Contracts.Lease;
import io.agentpoc.graph.GraphService;
import java.util.Set;
import io.agentpoc.worker.WorkerGateway.ManagedLease;
import java.io.IOException;

/** Worker-side port. The Control Plane has no dependency on any implementation. */
public interface RuntimeAdapter {
    String kind();
    String run(String immutableInputRef) throws IOException,InterruptedException;
    default String runGraph(ManagedLease managed)throws IOException,InterruptedException{throw new IOException("Graph unsupported");}
    default Completion execute(ManagedLease managed)throws IOException,InterruptedException{
        if(managed==null||managed.lease()==null||managed.binding()==null)throw new IOException("Missing managed binding");
        var lease=managed.lease();var binding=managed.binding();
        String version=WorkerGateway.HARNESS.equals(kind())?WorkerGateway.HARNESS_VERSION:WorkerGateway.VERSION;
        if(!kind().equals(binding.runtimeKind())||!version.equals(binding.runtimeVersion())||
                !"READ_ONLY".equals(binding.workspaceAccess())||!FixtureRegistry.VERSION.equals(lease.capabilityVersion())||
                !validSeed(lease.inputArtifactRef()))throw new IOException("Runtime binding or immutable input incompatible");
        String result;
        if(WorkerGateway.PROFILE.equals(binding.runtimeProfile())&&FixtureRegistry.CAPABILITY.equals(lease.capabilityId())&&lease.graphWork()==null){
            if(!WorkerGateway.WORKER_TYPE.equals(binding.workerType()))throw new IOException("Wrong worker type");
            result=run(lease.inputArtifactRef());
        }else if(WorkerGateway.LOCAL_GRAPH.equals(binding.runtimeProfile())&&lease.graphWork()!=null&&
                Set.of(GraphService.PREPARE,GraphService.ANALYZE_LOCAL,GraphService.COMBINE).contains(lease.capabilityId())){
            result=runGraph(managed);
        }else throw new IOException("Unsupported runtime profile or capability");
        return new Completion("runtime-"+lease.attemptId(),lease.leaseEpoch(),1,result,null);
    }
    static boolean validSeed(String ref){return ref!=null&&ref.matches("artifact://[A-Za-z0-9_-]{1,80}@v[1-9][0-9]{0,8}");}
}
