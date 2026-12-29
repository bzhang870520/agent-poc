package io.agentpoc.worker;

import io.agentpoc.registry.FixtureRegistry;
import java.io.IOException;

/** Actual in-JVM fixture tool implementation. */
public final class InProcessToolRuntime implements RuntimeAdapter {
    @Override public String kind(){return WorkerGateway.DIRECT;}
    @Override public String run(String input)throws IOException{
        if(!RuntimeAdapter.validSeed(input))throw new IOException("Invalid immutable input");
        return FixtureRegistry.expectedResult(input);
    }
}
