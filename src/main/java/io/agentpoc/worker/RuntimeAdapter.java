package io.agentpoc.worker;

import io.agentpoc.domain.Contracts.Completion;
import io.agentpoc.registry.FixtureRegistry;
import io.agentpoc.worker.WorkerGateway.ManagedLease;
import java.io.IOException;

/** Worker-side port. The Control Plane has no dependency on any implementation. */
public interface RuntimeAdapter {
    String kind();
    String run(String immutableInputRef) throws IOException,InterruptedException;
    default Completion execute(ManagedLease managed)throws IOException,InterruptedException{
        if(managed==null||managed.lease()==null||managed.binding()==null)throw new IOException("Missing managed binding");
        var lease=managed.lease();var binding=managed.binding();
        if(!kind().equals(binding.runtimeKind())||!WorkerGateway.VERSION.equals(binding.runtimeVersion())||
                !WorkerGateway.PROFILE.equals(binding.runtimeProfile())||!WorkerGateway.WORKER_TYPE.equals(binding.workerType())||!"READ_ONLY".equals(binding.workspaceAccess())||
                !FixtureRegistry.CAPABILITY.equals(lease.capabilityId())||!FixtureRegistry.VERSION.equals(lease.capabilityVersion())||
                lease.graphWork()!=null||!validSeed(lease.inputArtifactRef()))
            throw new IOException("Runtime binding or immutable input incompatible");
        return new Completion("runtime-"+lease.attemptId(),lease.leaseEpoch(),1,run(lease.inputArtifactRef()),null);
    }
    static boolean validSeed(String ref){return ref!=null&&ref.matches("artifact://[A-Za-z0-9_-]{1,80}@v[1-9][0-9]{0,8}");}
}
