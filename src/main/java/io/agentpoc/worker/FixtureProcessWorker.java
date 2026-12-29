package io.agentpoc.worker;

/** Separate fixed executable; no shell, tools, model, network, or user-selected command. */
public final class FixtureProcessWorker {
    private FixtureProcessWorker(){}
    public static void main(String[] args)throws InterruptedException{
        if((args.length!=1&&(args.length!=2||!"--slow-fixture".equals(args[1])))||!RuntimeAdapter.validSeed(args[0]))throw new IllegalArgumentException("Invalid fixture input");
        if(args.length==2)Thread.sleep(8_000); // fixed local synthetic workload, no user-controlled command or duration
        System.out.print("validated:"+args[0]);
    }
}
