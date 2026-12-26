package com.nexus.chat.service.agent.workbench;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.nexus.chat.repository.agent.WorkbenchMessageQueryRepository;
import com.nexus.chat.repository.agent.WorkbenchStateRepository;
import org.springframework.stereotype.Service;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/** Complete closure metadata is current-authorized independently of raw read
 * permission. A result-only node may verify parent sources, never fetch bodies. */
@Service
public final class WorkbenchSourceRefs {
    private final WorkbenchStateRepository db;
    private final WorkbenchResourceGuard guard;
    private final WorkbenchMessageQueryRepository facts;
    public WorkbenchSourceRefs(WorkbenchStateRepository db,WorkbenchResourceGuard guard,WorkbenchMessageQueryRepository facts){this.db=db;this.guard=guard;this.facts=facts;}
    public void requireCurrent(WorkbenchResourceGuard.Context c,JsonNode ref){
        strict(ref);long chat=ref.path("chatId").asLong(),message=ref.path("messageId").asLong();var s=db.row("SELECT s.snapshot_id FROM agent_workbench_snapshot s JOIN agent_workbench_manifest_chat mc ON mc.manifest_id=s.manifest_id AND mc.chat_id=s.chat_id AND mc.latest_snapshot_seq=s.snapshot_seq WHERE s.manifest_id=? AND s.chat_id=? AND s.state='valid'",c.authority().path("manifestId").asText(),chat);if(s==null)throw WorkbenchException.fail("snapshot_not_usable");var b=guard.boundary(c,(String)s.get("snapshot_id"),chat,false);LocalDateTime from=b.fromInclusiveMs()==null?null:LocalDateTime.ofInstant(Instant.ofEpochMilli(b.fromInclusiveMs()),ZoneId.of(b.storageZone())),to=b.toExclusiveMs()==null?null:LocalDateTime.ofInstant(Instant.ofEpochMilli(b.toExclusiveMs()),ZoneId.of(b.storageZone()));var f=facts.message(chat,message,b.watermark(),from,to,false);if(f==null||f.recalled()||!f.hasBody()||!java.util.Set.of("text","emoji").contains(f.type())||f.contentRevision()!=ref.path("contentRevision").asLong()||!ref.path("bodySha256").asText().equals(f.bodySha256())||ref.path("endByte").asLong()>f.totalBytes())throw WorkbenchException.fail("source_changed");guard.requireSource(c,b,false);
    }
    public static void strict(JsonNode ref){WorkbenchJson.exact(ref,"chatId","messageId","contentRevision","bodySha256","startByte","endByte");for(String f:new String[]{"chatId","messageId","contentRevision"})WorkbenchJson.integer(ref.get(f),1,Long.MAX_VALUE,"input_proof_mismatch");WorkbenchJson.hash(ref.get("bodySha256"));long start=WorkbenchJson.integer(ref.get("startByte"),0,Long.MAX_VALUE,"input_proof_mismatch");WorkbenchJson.integer(ref.get("endByte"),start,Long.MAX_VALUE,"input_proof_mismatch");}
    private static final Comparator<JsonNode> ORDER=Comparator.comparingLong((JsonNode r)->r.path("chatId").asLong()).thenComparingLong(r->r.path("messageId").asLong()).thenComparingLong(r->r.path("contentRevision").asLong()).thenComparing(r->r.path("bodySha256").asText()).thenComparingLong(r->r.path("startByte").asLong()).thenComparingLong(r->r.path("endByte").asLong());
    public ArrayNode union(Iterable<? extends JsonNode> refs){List<ObjectNode> all=new ArrayList<>();for(JsonNode ref:refs){strict(ref);all.add((ObjectNode)ref.deepCopy());if(all.size()>32768)throw WorkbenchException.fail("summary_result_capacity");}all.sort(ORDER);ArrayNode out=db.mapper().createArrayNode();ObjectNode prior=null;for(ObjectNode r:all){boolean same=prior!=null&&prior.path("chatId").asLong()==r.path("chatId").asLong()&&prior.path("messageId").asLong()==r.path("messageId").asLong()&&prior.path("contentRevision").asLong()==r.path("contentRevision").asLong()&&prior.path("bodySha256").asText().equals(r.path("bodySha256").asText());if(same&&r.path("startByte").asLong()<=prior.path("endByte").asLong()){prior.put("endByte",Math.max(prior.path("endByte").asLong(),r.path("endByte").asLong()));}else{prior=r;out.add(r);}}return out;}
    public ArrayNode saved(String manifest,String result){ArrayNode refs=db.mapper().createArrayNode();int index=0;for(var row:db.rows("SELECT source_index,source_ref_json FROM agent_workbench_summary_source_ref WHERE manifest_id=? AND result_id=? ORDER BY source_index",manifest,result)){if(WorkbenchResourceGuard.number(row.get("source_index"))!=index++)throw WorkbenchException.fail("summary_result_invalid");refs.add(db.tree(row.get("source_ref_json")));}return refs;}
    public void save(String manifest,String result,ArrayNode refs){if(db.number("SELECT COUNT(*) FROM agent_workbench_summary_source_ref WHERE manifest_id=?",manifest)+refs.size()>32768)throw WorkbenchException.fail("summary_result_capacity");int index=0;for(var ref:refs){db.update("INSERT INTO agent_workbench_summary_source_ref(manifest_id,result_id,source_index,source_ref_json,source_ref_sha256) VALUES(?,?,?,?,?)",manifest,result,index++,db.encode(ref),CanonicalJsonV3.hash(ref));}}
}
