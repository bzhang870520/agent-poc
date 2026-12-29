package io.agentpoc.intelligence;

import io.agentpoc.domain.Contracts.Principal;
import io.agentpoc.domain.Failure;
import io.agentpoc.graph.GraphService;
import io.agentpoc.intelligence.PlannerPort.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import java.util.*;

/** Exact, subject-visible immutable artifacts are evidence; absence is UNKNOWN, not a fabricated fact. */
@Component
public class ConditionProvider {
    private final JdbcTemplate db;
    public ConditionProvider(JdbcTemplate db){this.db=db;}
    public record EvidenceRef(String artifactId,int version){}
    public record Evidence(String predicate,String artifactId,int version,String taskId,String contentHash){}
    public record EvidenceSet(List<Evidence> evidence){}
    public record Snapshot(ContextSnapshot context,EvidenceSet evidence){}
    public Snapshot snapshot(Principal actor,String input,String snapshotId,List<EvidenceRef> refs){
        if(refs==null)refs=List.of();
        if(refs.size()>4)throw Failure.bad("At most four fixture evidence references");
        var facts=new TreeMap<String,Truth>();
        PlanningCatalog.PREDICATES.forEach(x->facts.put(x,Truth.UNKNOWN));
        facts.put(PlanningCatalog.INPUT,Truth.TRUE); // Original fixture seed reference, not a real file read.
        var evidence=new TreeMap<String,Evidence>();
        for(var ref:refs){
            if(ref==null||ref.artifactId()==null||ref.version()<1)throw Failure.bad("Invalid evidence ref");
            var rows=db.query("""
                SELECT a.artifact_id,a.version,a.contents,t.control_task_id,t.capability_id,t.capability_version
                FROM cp_artifact a JOIN cp_task t USING(control_task_id) JOIN cp_graph_node n USING(control_task_id)
                WHERE a.artifact_id=? AND a.version=? AND t.tenant_id=? AND t.caller_principal_id=?
                  AND t.status='COMPLETED' AND t.input_artifact_ref=? AND t.artifact_id=a.artifact_id
                """,(r,n)->new String[]{r.getString(1),r.getString(2),r.getString(3),r.getString(4),r.getString(5),r.getString(6)},
                ref.artifactId(),ref.version(),actor.tenantId(),actor.principalId(),input);
            if(rows.isEmpty())throw Failure.missing();
            String[] row=rows.getFirst();String predicate=PlanningCatalog.predicateForCapability(row[4]);
            if(predicate==null||!PlanningCatalog.VERSION.equals(row[5])||!expected(predicate,input).equals(row[2]))
                throw Failure.conflict("Artifact does not establish requested fixture fact");
            if(evidence.containsKey(predicate))throw Failure.bad("Ambiguous duplicate predicate evidence");
            evidence.put(predicate,new Evidence(predicate,row[0],ref.version(),row[3],GraphService.hash(row[2])));
            facts.put(predicate,Truth.TRUE);
        }
        return new Snapshot(new ContextSnapshot(snapshotId,1,Map.copyOf(facts)),new EvidenceSet(List.copyOf(evidence.values())));
    }
    private String expected(String predicate,String input){
        String prepared="prepared:"+input,analysis="analyzed:"+prepared,validation="checked:"+prepared;
        return switch(predicate){
            case PlanningCatalog.PREPARED->prepared;case PlanningCatalog.ANALYZED->analysis;
            case PlanningCatalog.VALIDATED->validation;case PlanningCatalog.COMBINED->"combined:"+analysis+"|"+validation;
            default->throw Failure.bad("Unknown evidence predicate");
        };
    }
}
