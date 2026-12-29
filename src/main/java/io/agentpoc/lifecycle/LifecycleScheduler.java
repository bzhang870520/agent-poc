package io.agentpoc.lifecycle;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

/** Opt-in only; default fixture application does not run a background collector. */
@Configuration
@EnableScheduling
@ConditionalOnProperty(name="poc.lifecycle.sweep.enabled",havingValue="true")
public class LifecycleScheduler {
    private final LifecycleSweepService sweeps;
    public LifecycleScheduler(LifecycleSweepService sweeps){this.sweeps=sweeps;}
    @Scheduled(fixedDelayString="${poc.lifecycle.sweep.interval-ms:5000}",initialDelayString="${poc.lifecycle.sweep.interval-ms:5000}")
    public void sweep(){sweeps.sweepOnce();}
}
