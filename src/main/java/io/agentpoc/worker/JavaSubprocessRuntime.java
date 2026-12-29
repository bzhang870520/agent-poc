package io.agentpoc.worker;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/** Launches a fixed Java child process with a bounded input and output; not a production sandbox. */
public final class JavaSubprocessRuntime implements RuntimeAdapter {
    @Override public String kind(){return WorkerGateway.PROCESS;}
    @Override public String run(String input)throws IOException,InterruptedException{
        return runInternal(input,()->true,h->{},false);
    }
    /** Fixed slow synthetic workload lets the worker demonstrate polling and actual child-process termination.
     * A production adapter needs a bounded authenticated status client and a reliable process/container supervisor. */
    public String runMonitoredFixture(String input,BooleanSupplier executionAllowed,Consumer<ProcessHandle> onStart)throws IOException,InterruptedException{
        return runInternal(input,executionAllowed,onStart,true);
    }
    private String runInternal(String input,BooleanSupplier executionAllowed,Consumer<ProcessHandle> onStart,boolean slow)throws IOException,InterruptedException{
        if(!RuntimeAdapter.validSeed(input))throw new IOException("Invalid immutable input");
        if(!executionAllowed.getAsBoolean())throw new IOException("Execution not authorized");
        String java=Path.of(System.getProperty("java.home"),"bin","java").toString();
        String classes;
        try{classes=Path.of(FixtureProcessWorker.class.getProtectionDomain().getCodeSource().getLocation().toURI()).toString();}
        catch(Exception e){throw new IOException("Fixture classpath unavailable",e);}
        var command=new ArrayList<>(List.of(java,"-cp",classes,FixtureProcessWorker.class.getName(),input));
        if(slow)command.add("--slow-fixture");
        ProcessBuilder builder=new ProcessBuilder(command).redirectErrorStream(true);
        builder.environment().clear();
        Process process=builder.start();
        try{
            onStart.accept(process.toHandle());
            long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(slow?15:5);
            while(true){
                if(!executionAllowed.getAsBoolean())throw new IOException("Execution lease fenced: stopping fixture child");
                if(process.waitFor(50,TimeUnit.MILLISECONDS))break;
                if(System.nanoTime()>=deadline)throw new IOException("Fixture subprocess timed out");
            }
            if(!executionAllowed.getAsBoolean())throw new IOException("Execution lease fenced: discarding fixture result");
            byte[] data=process.getInputStream().readNBytes(1024);
            if(process.exitValue()!=0||data.length>=1024)throw new IOException("Fixture subprocess failed or exceeded output limit");
            return new String(data,StandardCharsets.UTF_8);
        }finally{
            if(process.isAlive()){
                process.destroyForcibly();
                if(!process.waitFor(2,TimeUnit.SECONDS))throw new IOException("Fixture child termination not confirmed");
            }
        }
    }
}
