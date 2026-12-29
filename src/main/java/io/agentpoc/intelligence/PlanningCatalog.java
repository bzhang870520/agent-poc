package io.agentpoc.intelligence;

import io.agentpoc.graph.GraphService;
import io.agentpoc.domain.Failure;
import io.agentpoc.intelligence.PlannerPort.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import java.util.*;

/** Fixture registry projection: known capability contracts, current enablement and evidence version.
 * Not an ontology or external dynamic registry implementation. */
@Component
public class PlanningCatalog {
    public static final String VERSION="1.0.0";
    public static final String INPUT="input",PREPARED="prepared",ANALYZED="analysis",VALIDATED="validation",COMBINED="combined";
    private static final List<ActionSpec> SPECS=List.of(
        spec("prepare",GraphService.PREPARE,List.of(INPUT),PREPARED,1),
        spec("analyze",GraphService.ANALYZE,List.of(PREPARED),ANALYZED,2),
        spec("analyze-local",GraphService.ANALYZE_LOCAL,List.of(PREPARED),ANALYZED,8),
        spec("validate",GraphService.VALIDATE,List.of(PREPARED),VALIDATED,2),
        spec("combine",GraphService.COMBINE,List.of(ANALYZED,VALIDATED),COMBINED,1)
    );
    public static final Set<String> PREDICATES=Set.of(INPUT,PREPARED,ANALYZED,VALIDATED,COMBINED);
    private final JdbcTemplate db;
    public PlanningCatalog(JdbcTemplate db){this.db=db;}
    private static ActionSpec spec(String id,String cap,List<String> pre,String effect,int cost){
        return new ActionSpec(id,VERSION,cap,VERSION,pre,List.of(effect),cost);
    }
    public record Enabled(List<ActionSpec> actions,String revisionDigest){}
    public GoalSpec goal(String id){
        String fact=switch(Objects.toString(id,"")){
            case "goal.combined"->COMBINED;case "goal.analysis"->ANALYZED;case "goal.validation"->VALIDATED;case "goal.prepared"->PREPARED;
            default->throw new Failure(422,"UNKNOWN_GOAL","No registered fixture goal");
        };
        return new GoalSpec(id,VERSION,List.of(fact));
    }
    public Enabled enabled(){
        var rows=db.query("SELECT action_id,enabled,revision FROM cp_planning_catalog ORDER BY action_id FOR SHARE",
            (r,n)->Map.entry(r.getString(1),r.getBoolean(2)+":"+r.getLong(3)));
        var current=new TreeMap<String,String>();rows.forEach(x->current.put(x.getKey(),x.getValue()));
        List<ActionSpec> eligible=SPECS.stream().filter(a->Objects.toString(current.get(a.actionId()),"").startsWith("true:")).toList();
        return new Enabled(eligible,GraphService.hash(current.toString()));
    }
    public static String predicateForCapability(String cap){
        return SPECS.stream().filter(a->a.capabilityId().equals(cap)).map(a->a.expectedEffects().getFirst()).findFirst().orElse(null);
    }
}
