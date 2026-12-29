package io.agentpoc.worker;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

/** Launches a fixed Java child process with a bounded input and output; not a production sandbox. */
public final class JavaSubprocessRuntime implements RuntimeAdapter {
    @Override public String kind(){return WorkerGateway.PROCESS;}
    @Override public String run(String input)throws IOException,InterruptedException{
        if(!RuntimeAdapter.validSeed(input))throw new IOException("Invalid immutable input");
        String java=Path.of(System.getProperty("java.home"),"bin","java").toString();
        String classes;
        try{classes=Path.of(FixtureProcessWorker.class.getProtectionDomain().getCodeSource().getLocation().toURI()).toString();}
        catch(Exception e){throw new IOException("Fixture classpath unavailable",e);}
        ProcessBuilder builder=new ProcessBuilder(java,"-cp",classes,FixtureProcessWorker.class.getName(),input).redirectErrorStream(true);
        builder.environment().clear(); // Never pass parent credentials to the fixture subprocess.
        Process process=builder.start();
        try{
            if(!process.waitFor(5,TimeUnit.SECONDS))throw new IOException("Fixture subprocess timed out");
            byte[] data=process.getInputStream().readNBytes(1024);
            if(process.exitValue()!=0||data.length>=1024)throw new IOException("Fixture subprocess failed or exceeded output limit");
            return new String(data,StandardCharsets.UTF_8);
        }finally{if(process.isAlive())process.destroyForcibly();}
    }
}
