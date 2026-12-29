package io.agentpoc.gateway;

import io.agentpoc.domain.Contracts.*;
import io.agentpoc.domain.Failure;
import io.agentpoc.graph.GraphService;
import io.agentpoc.policy.FixturePolicy;
import io.agentpoc.registry.FixtureRegistry;
import io.agentpoc.task.TaskService;
import io.agentpoc.task.TaskLifecycleService;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.OffsetDateTime;
import java.util.*;

/** Durable business message admission and result delivery. Does not execute or schedule Workers directly. */
@Service
public class AgentMessageGateway {
    public static final String VALIDATE="validate-artifact", GRAPH="analyze-and-validate";
    public record Snapshot(String taskId,String contextId,String controlTaskId,String messageId,String messageText,
                           String skill,long revision,String state,String timestamp,String artifactId,String artifactContents) {
        public boolean terminal(){return Set.of("TASK_STATE_COMPLETED","TASK_STATE_FAILED","TASK_STATE_CANCELED","TASK_STATE_REJECTED").contains(state);}
        public Map<String,Object> artifact(){
            if(artifactId==null||artifactContents==null)throw new IllegalStateException("Missing committed artifact");
            return Map.of("artifactId",artifactId,"parts",List.of(Map.of("text",artifactContents,"mediaType","text/plain")));
        }
        public Map<String,Object> status(){return Map.of("state",state,"timestamp",timestamp);}
        public Map<String,Object> task(int historyLength){
            return Map.of("id",taskId,"contextId",contextId,"status",status(),
                "artifacts",artifactId==null?List.of():List.of(artifact()),
                "history",historyLength==0?List.of():List.of(Map.of("messageId",messageId,"role","ROLE_USER",
                    "taskId",taskId,"contextId",contextId,"parts",List.of(Map.of("text",messageText,"mediaType","text/plain")))));
        }
        public List<Map<String,Object>> frames(){
            var status=Map.<String,Object>of("statusUpdate",Map.of("taskId",taskId,"contextId",contextId,"status",status()));
            if(!"TASK_STATE_COMPLETED".equals(state))return List.of(status);
            return List.of(Map.of("artifactUpdate",Map.of("taskId",taskId,"contextId",contextId,
                "artifact",artifact(),"append",false,"lastChunk",true)),status);
        }
    }
    public record Delivery(String deliveryId,String messageId,String a2aTaskId,String contextId,String artifactId,boolean acknowledged) {}
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final TaskService tasks;
    private final GraphService graphs;
    private final FixturePolicy policy;
    private final TaskLifecycleService lifecycle;
    public AgentMessageGateway(JdbcTemplate db,TransactionTemplate tx,TaskService tasks,GraphService graphs,FixturePolicy policy,TaskLifecycleService lifecycle){
        this.db=db;this.tx=tx;this.tasks=tasks;this.graphs=graphs;this.policy=policy;this.lifecycle=lifecycle;
    }
    private static String uuid(){return UUID.randomUUID().toString();}
    private static String wireState(String state){
        return switch(state){
            case "ACCEPTED" -> "TASK_STATE_SUBMITTED";
            case "RUNNING" -> "TASK_STATE_WORKING";
            case "COMPLETED" -> "TASK_STATE_COMPLETED";
            case "FAILED" -> "TASK_STATE_FAILED";
            case "CANCELED" -> "TASK_STATE_CANCELED";
            default -> throw new IllegalStateException("Unexpected state for inbound fixture");
        };
    }
    private static String eventState(String type){
        return switch(type){
            case "TaskAccepted" -> "ACCEPTED";
            case "AttemptStarted","GraphStarted","WorkerRebound" -> "RUNNING";
            case "TaskCompleted" -> "COMPLETED";
            case "TaskCanceled" -> "CANCELED";
            case "TaskFailed" -> "FAILED";
            default -> throw new IllegalStateException("Unsupported event in inbound fixture: "+type);
        };
    }
    private static final String SCOPE="""
        FROM cp_agent_message m JOIN cp_task t USING(control_task_id)
        JOIN cp_task_event e USING(control_task_id)
        LEFT JOIN cp_artifact a ON a.artifact_id=t.artifact_id
        WHERE m.tenant_id=? AND m.caller_id=? AND t.tenant_id=m.tenant_id AND t.caller_principal_id=m.caller_id
        AND m.a2a_task_id=?
        """;
    private static final String SELECT="""
        SELECT m.a2a_task_id,m.a2a_context_id,m.control_task_id,m.message_id,m.message_text,m.skill_id,
            e.task_revision,e.event_type,e.accepted_at,t.status,a.artifact_id,a.contents
        """;
    private static Snapshot snapshot(java.sql.ResultSet r,boolean historical)throws java.sql.SQLException{
        String state=historical?eventState(r.getString("event_type")):r.getString("status");
        return new Snapshot(r.getString("a2a_task_id"),r.getString("a2a_context_id"),r.getString("control_task_id"),
            r.getString("message_id"),r.getString("message_text"),r.getString("skill_id"),r.getLong("task_revision"),
            wireState(state),r.getObject("accepted_at",OffsetDateTime.class).toInstant().toString(),
            state.equals("COMPLETED")?r.getString("artifact_id"):null,state.equals("COMPLETED")?r.getString("contents"):null);
    }
    public Snapshot admit(Principal caller,String messageId,String text){
        policy.checkAdmission(caller);
        if(messageId==null||!messageId.matches("[A-Za-z0-9._:-]{1,128}")||text==null)throw Failure.bad("A valid messageId and text are required");
        String skill=text.startsWith("graph ")?GRAPH:VALIDATE;
        String seed=skill.equals(GRAPH)?text.substring(6):text;
        if(!seed.matches("artifact://[A-Za-z0-9_-]{1,80}@v[1-9][0-9]{0,8}"))
            throw Failure.bad("Expected a synthetic artifact reference, optionally prefixed by graph ");
        String digest=GraphService.hash(skill+"\n"+seed);
        String key="internal:a2a:"+GraphService.hash(messageId);
        return tx.execute(s->{
            // Native admission uses reserved key namespace. Nested REQUIRED joins this transaction;
            // concurrent same-message admissions serialize at the control Task unique key.
            String task;
            if(skill.equals(GRAPH)){
                task=graphs.admitFromGateway(caller,new GraphService.CreateGraph(key,seed)).graph().rootTaskId();
            }else{
                task=tasks.admitFromGateway(caller,new CreateTask(FixtureRegistry.CAPABILITY,FixtureRegistry.VERSION,seed,key)).task().controlTaskId();
            }
            db.update("""
                INSERT INTO cp_agent_message(tenant_id,caller_id,message_id,intent_digest,message_text,skill_id,a2a_task_id,a2a_context_id,control_task_id)
                VALUES (?,?,?,?,?,?,?,?,?) ON CONFLICT(tenant_id,caller_id,message_id) DO NOTHING
                """,caller.tenantId(),caller.principalId(),messageId,digest,text,skill,uuid(),uuid(),task);
            var row=db.queryForMap("""
                SELECT intent_digest,a2a_task_id,control_task_id FROM cp_agent_message WHERE tenant_id=? AND caller_id=? AND message_id=?
                """,caller.tenantId(),caller.principalId(),messageId);
            if(!digest.equals(row.get("intent_digest"))||!task.equals(row.get("control_task_id")))
                throw Failure.conflict("messageId already bound to another intent");
            return get(caller,(String)row.get("a2a_task_id"));
        });
    }
    /** One statement gives a consistent committed snapshot and revision; no separate cursor race. */
    public Snapshot get(Principal caller,String id){
        policy.checkAdmission(caller);
        return db.query(SELECT+SCOPE+" AND e.task_revision=t.revision",(r,n)->snapshot(r,false),
            caller.tenantId(),caller.principalId(),id).stream().findFirst().orElseThrow(Failure::missing);
    }
    public Snapshot cancel(Principal caller,String id){
        Snapshot current=get(caller,id);
        if(current.terminal())throw new Failure(400,"TASK_NOT_CANCELABLE","Task is terminal; use GetTask");
        try{lifecycle.cancel(caller,current.controlTaskId(),new TaskLifecycleService.Cancel("a2a-cancel",current.revision()));}
        catch(Failure f){if(f.status()==409)throw new Failure(400,"TASK_NOT_CANCELABLE",f.getMessage());throw f;}
        return get(caller,id);
    }
    /** Immutable event rows are written with the same task transaction. Replay strictly after snapshot revision.
        Only the supported M1 and fixed M2 root Task lifecycles are projected. */
    public List<Snapshot> after(Principal caller,String id,long revision){
        policy.checkAdmission(caller);
        return db.query(SELECT+SCOPE+" AND e.task_revision>? ORDER BY e.task_revision LIMIT 32",(r,n)->snapshot(r,true),
            caller.tenantId(),caller.principalId(),id,revision);
    }
    private static final RowMapper<Delivery> DELIVERY=(r,n)->new Delivery(r.getString("delivery_id"),r.getString("message_id"),
        r.getString("a2a_task_id"),r.getString("a2a_context_id"),r.getString("artifact_id"),r.getBoolean("acknowledged"));
    private static final String INBOX="""
        SELECT i.delivery_id,m.message_id,m.a2a_task_id,m.a2a_context_id,i.artifact_id,i.acknowledged
        FROM cp_inbox i JOIN cp_agent_message m USING(control_task_id) JOIN cp_task t USING(control_task_id)
        WHERE m.tenant_id=? AND m.caller_id=? AND t.tenant_id=m.tenant_id AND t.caller_principal_id=m.caller_id
        """;
    public List<Delivery> inbox(Principal caller,boolean unacknowledgedOnly){
        policy.checkAdmission(caller);
        return db.query(INBOX+(unacknowledgedOnly?" AND NOT i.acknowledged":"")+" ORDER BY i.delivery_id",DELIVERY,caller.tenantId(),caller.principalId());
    }
    public Delivery acknowledge(Principal caller,String delivery){
        policy.checkAdmission(caller);
        return tx.execute(s->{
            var visible=db.query(INBOX+" AND i.delivery_id=?",DELIVERY,caller.tenantId(),caller.principalId(),delivery);
            if(visible.isEmpty())throw Failure.missing();
            tasks.acknowledge(caller,delivery);
            return db.query(INBOX+" AND i.delivery_id=?",DELIVERY,caller.tenantId(),caller.principalId(),delivery).getFirst();
        });
    }
}
