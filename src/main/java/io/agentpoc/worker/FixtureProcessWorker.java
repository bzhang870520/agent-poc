package io.agentpoc.worker;

/** Separate fixed executable; no shell, tools, model, network, or user-selected command. */
public final class FixtureProcessWorker {
    private FixtureProcessWorker(){}
    public static void main(String[] args){
        if(args.length!=1||!RuntimeAdapter.validSeed(args[0]))throw new IllegalArgumentException("Invalid fixture input");
        System.out.print("validated:"+args[0]);
    }
}
