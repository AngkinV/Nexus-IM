package com.nexus.chat.service.agent.workbench;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.nexus.chat.repository.agent.WorkbenchMessageQueryRepository;
import com.nexus.chat.repository.agent.WorkbenchStateRepository;
import com.nexus.chat.service.agent.facts.AgentMessageReader;
import com.nexus.chat.service.agent.scope.ScopeDtos;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/** P-only source plane inside P's existing transaction. Never manufactures a data caller.
 * The caller already holds M; acquire sorted chat-version/catalog gates before view/projection.
 * Version writers must use their existing atomic FactVersionService row update. No body/cache/RPC.
 */
final class WorkbenchProjectionSourceGate {
    private static final int SOURCE_LIMIT=32768; // Original C source-ref capacity, not a new budget.
    private record Snapshot(String id,long chat,long sequence,long watermark,long mutation,long expires,
                            Long from,Long to,ZoneId zone) {}
    private record Catalog(String id,Snapshot snapshot) {}
    private record Source(Snapshot snapshot,long message,long revision,String hash,long start,long end,long total) {}
    private record Key(long chat,long message) {}
    private record Fingerprint(long revision,long messageRevision,String hash,long bytes,String type,
                               java.time.LocalDateTime createdAt,boolean recalled,boolean hasBody) {}
    static final class Locked {
        private final String manifest,view;
        private final long actor;
        private final List<Snapshot> snapshots;
        private final List<Source> sources;
        private Map<Key,Fingerprint> observed=Map.of();
        private Locked(String manifest,String view,long actor,List<Snapshot> snapshots,List<Source> sources){
            this.manifest=manifest;this.view=view;this.actor=actor;
            this.snapshots=List.copyOf(snapshots);this.sources=List.copyOf(sources);
        }
    }
    private final WorkbenchStateRepository db;
    private final WorkbenchMessageQueryRepository facts;
    private final AgentMessageReader reader;
    WorkbenchProjectionSourceGate(WorkbenchStateRepository db,WorkbenchMessageQueryRepository facts,AgentMessageReader reader){
        this.db=db;this.facts=facts;this.reader=reader;
    }

    Locked lock(WorkbenchResourceGuard.Context c,String view,Map<String,ScopeDtos.AuthorizedScope> children,ArrayNode nodes){
        String manifest=c.authority().path("manifestId").asText();
        List<Long> chats=c.parent().chatIds().stream().sorted().toList();
        if(chats.size()>200||new HashSet<>(chats).size()!=chats.size())fail("input_scope_denied"); // Scope v1's existing parent-id bound, not logical-node 8.
        ZoneId zone=null;
        if(!chats.isEmpty()){if(!reader.availability().ready())throw WorkbenchException.unavailable("reader_config_invalid");zone=reader.availability().storageZone();if(zone==null)fail("reader_config_invalid");}
        Map<Long,Map<String,Object>> versions=new LinkedHashMap<>();
        for(long chat:chats){
            var row=one(db.rows("SELECT chat_id,append_version,mutation_version,deleted FROM agent_fact_chat_versions WHERE chat_id=? FOR UPDATE",chat),"reader_config_invalid");
            if(flag(row.get("deleted")))fail("snapshot_not_usable");
            if(number(row,"chat_id")!=chat||number(row,"append_version")<0||number(row,"mutation_version")<0)fail("reader_config_invalid");
            versions.put(chat,row);
        }
        var master=db.rows("SELECT * FROM agent_workbench_manifest_chat WHERE manifest_id=? ORDER BY chat_id LIMIT "+(chats.size()+1)+" FOR UPDATE",manifest);
        if(master.size()!=chats.size())fail("snapshot_not_usable");
        List<Snapshot> snapshots=new ArrayList<>();Map<String,Snapshot> byId=new HashMap<>();
        for(int i=0;i<master.size();i++){
            var mc=master.get(i);long chat=number(mc,"chat_id"),sequence=number(mc,"latest_snapshot_seq");
            if(chat!=chats.get(i)||sequence<1||!c.caller().runId().equals(mc.get("source_run_id")))fail("snapshot_foreign");
            var row=one(db.rows("SELECT s.*,CAST(UNIX_TIMESTAMP(s.expires_at)*1000 AS UNSIGNED) AS expires_ms FROM agent_workbench_snapshot s WHERE s.manifest_id=? AND s.chat_id=? AND s.snapshot_seq=? FOR UPDATE",manifest,chat,sequence),"snapshot_not_usable");
            if(!manifest.equals(row.get("manifest_id"))||c.caller().actorUserId()!=number(row,"actor_user_id")
                    ||!c.caller().sessionId().equals(row.get("session_id"))||!c.caller().runId().equals(row.get("run_id"))
                    ||chat!=number(row,"chat_id")||sequence!=number(row,"snapshot_seq")||!c.parent().scopeKey().equals(row.get("scope_key")))fail("snapshot_foreign");
            if(!"valid".equals(row.get("state")))fail("snapshot_not_usable");
            if(!zone.getId().equals(row.get("storage_zone")))fail("reader_config_invalid");
            if(number(row,"mutation_version")!=number(versions.get(chat),"mutation_version")
                    ||number(row,"append_version")>number(versions.get(chat),"append_version"))fail("source_changed");
            long watermark=number(row,"boundary_watermark");
            Long from=WorkbenchResourceGuard.epoch(row.get("boundary_from"),zone),to=WorkbenchResourceGuard.epoch(row.get("boundary_to"),zone);
            if(watermark<0||watermark!=number(mc,"boundary_watermark")
                    ||!Objects.equals(from,WorkbenchResourceGuard.epoch(mc.get("boundary_from"),zone))
                    ||!Objects.equals(to,WorkbenchResourceGuard.epoch(mc.get("boundary_to"),zone)))fail("boundary_mismatch");
            if(from!=null&&to!=null&&from>=to)fail("boundary_mismatch");
            var meta=db.tree(row.get("metadata_json"));
            for(String[] key:new String[][]{{"snapshotId","snapshot_id"},{"manifestId","manifest_id"},{"sessionId","session_id"},{"runId","run_id"},{"scopeKey","scope_key"},{"storageTimeZone","storage_zone"}})
                if(!string(row,key[1]).equals(meta.path(key[0]).asText()))fail("snapshot_foreign");
            for(String[] key:new String[][]{{"snapshotSeq","snapshot_seq"},{"actorId","actor_user_id"},{"chatId","chat_id"},{"watermark","boundary_watermark"},{"boundaryWatermark","boundary_watermark"},{"sessionGeneration","session_generation"},{"bindingVersion","binding_version"},{"authorizationVersion","authorization_version"},{"appendVersion","append_version"},{"mutationVersion","mutation_version"}})
                if(WorkbenchJson.integer(meta.get(key[0]),0,Long.MAX_VALUE,"snapshot_foreign")!=number(row,key[1]))fail("snapshot_foreign");
            Long parentFrom=ms(c.parent().timeRange().fromInclusive()),parentTo=ms(c.parent().timeRange().toExclusive());
            Long allowedFrom=max(from,parentFrom),allowedTo=min(to,parentTo);checkIntersection(allowedFrom,allowedTo);
            for(var child:children.values())if(child.chatIds().contains(chat))
                checkIntersection(max(allowedFrom,ms(child.timeRange().fromInclusive())),min(allowedTo,ms(child.timeRange().toExclusive())));
            Snapshot s=new Snapshot(string(row,"snapshot_id"),chat,sequence,watermark,number(row,"mutation_version"),number(row,"expires_ms"),allowedFrom,allowedTo,zone);
            if(byId.putIfAbsent(s.id(),s)!=null)fail("snapshot_not_usable");snapshots.add(s);
        }
        Map<Long,Snapshot> byChat=new HashMap<>();snapshots.forEach(s->byChat.put(s.chat(),s));
        for(var node:nodes){var child=children.get(node.path("nodeId").asText());if(child==null)fail("input_scope_denied");
            for(var ref:node.path("inputRefs"))if("corpus".equals(ref.path("kind").asText())){var scope=ref.path("readScope");
                Long from=scope.hasNonNull("fromInclusiveMs")?WorkbenchJson.integer(scope.get("fromInclusiveMs"),Long.MIN_VALUE,Long.MAX_VALUE,"bad_time_range"):null;
                Long to=scope.hasNonNull("toExclusiveMs")?WorkbenchJson.integer(scope.get("toExclusiveMs"),Long.MIN_VALUE,Long.MAX_VALUE,"bad_time_range"):null;
                for(var id:scope.path("chatIds")){long chat=id.asLong();Snapshot s=byChat.get(chat);if(s==null||!child.chatIds().contains(chat))fail("input_scope_denied");
                    checkIntersection(max(max(s.from(),ms(child.timeRange().fromInclusive())),from),min(min(s.to(),ms(child.timeRange().toExclusive())),to));
                }
            }
        }
        long sourceNow=db.now();for(var s:snapshots)if(s.expires()<=sourceNow)fail("snapshot_expired");
        List<Catalog> catalogs=new ArrayList<>();
        if(!snapshots.isEmpty()){
            long afterChat=0;String afterCatalog="";Set<String> seen=new HashSet<>();
            while(true){
                List<Object> args=new ArrayList<>();args.add(manifest);args.add(view);snapshots.forEach(s->args.add(s.id()));args.add(afterChat);args.add(afterChat);args.add(afterCatalog);
                var refs=db.rows("SELECT r.snapshot_id,r.catalog_id,c.catalog_id AS actual_catalog_id,r.catalog_version AS bound_version,c.chat_id,c.catalog_version,c.source_state FROM agent_manifest_chunk_ref r JOIN agent_workbench_snapshot s ON s.snapshot_id=r.snapshot_id LEFT JOIN agent_fact_chunk_catalog c ON c.catalog_id=r.catalog_id WHERE r.manifest_id=? AND r.corpus_view_id=? AND r.snapshot_id IN ("+marks(snapshots.size())+") AND (s.chat_id>? OR (s.chat_id=? AND r.catalog_id>?)) ORDER BY s.chat_id,r.catalog_id LIMIT 64 FOR UPDATE",args.toArray());
                for(var r:refs){Snapshot s=byId.get(string(r,"snapshot_id"));String id=string(r,"catalog_id");
                    if(r.get("actual_catalog_id")==null||!id.equals(r.get("actual_catalog_id")))fail("snapshot_not_usable");
                    if(s==null||s.chat()!=number(r,"chat_id")||!seen.add(id))fail("snapshot_foreign");
                    if(!"clean".equals(r.get("source_state"))||number(r,"catalog_version")!=number(r,"bound_version"))fail("source_changed");
                    catalogs.add(new Catalog(id,s));afterChat=s.chat();afterCatalog=id;
                }
                if(refs.size()<64)break;
            }
        }
        // Only existing owned, current-snapshot, planned-node piece sources supply expected hashes.
        // A snapshot has no per-message original hash column. Do not fabricate one for a first plan.
        List<Source> sources=new ArrayList<>();Map<String,Catalog> byCatalog=new HashMap<>();catalogs.forEach(k->byCatalog.put(k.id(),k));
        List<String> nodeIds=children.keySet().stream().sorted().toList();
        if(!nodeIds.isEmpty())for(int at=0;at<catalogs.size();at+=64){
            var batch=catalogs.subList(at,Math.min(at+64,catalogs.size()));List<Object> args=new ArrayList<>();args.add(view);batch.forEach(k->args.add(k.id()));args.addAll(nodeIds);
            int remaining=SOURCE_LIMIT-sources.size();
            var rows=db.rows("SELECT ps.*,p.catalog_id,p.runtime_node_id FROM agent_fact_chunk_piece_source ps JOIN agent_fact_chunk_piece p ON p.piece_id=ps.piece_id WHERE p.corpus_view_id=? AND p.catalog_id IN ("+marks(batch.size())+") AND p.runtime_node_id IN ("+marks(nodeIds.size())+") ORDER BY p.catalog_id,p.piece_id,ps.source_ordinal LIMIT "+(remaining+1),args.toArray());
            if(rows.size()>remaining)fail("summary_result_capacity");
            for(var r:rows){Catalog k=byCatalog.get(string(r,"catalog_id"));if(k==null||number(r,"chat_id")!=k.snapshot().chat())fail("snapshot_foreign");
                long message=number(r,"message_id"),revision=number(r,"content_revision"),start=number(r,"start_byte"),end=number(r,"end_byte"),total=number(r,"total_bytes");String hash=string(r,"body_sha256");
                if(message<1||message>k.snapshot().watermark()||revision<1||start<0||end<start||total<end||!hash.matches("[a-f0-9]{64}"))fail("source_changed");
                var child=children.get(string(r,"runtime_node_id"));if(child==null||!child.chatIds().contains(k.snapshot().chat()))fail("input_scope_denied");
                Snapshot original=k.snapshot();Long from=max(original.from(),ms(child.timeRange().fromInclusive())),to=min(original.to(),ms(child.timeRange().toExclusive()));checkIntersection(from,to);
                Snapshot scoped=new Snapshot(original.id(),original.chat(),original.sequence(),original.watermark(),original.mutation(),original.expires(),from,to,original.zone());
                sources.add(new Source(scoped,message,revision,hash,start,end,total));
            }
        }
        Locked locked=new Locked(manifest,view,c.caller().actorUserId(),snapshots,sources);locked.observed=verifyBodies(locked);return locked;
    }

    ArrayNode snapshotIds(Locked locked){
        ArrayNode ids=db.mapper().createArrayNode();for(var s:locked.snapshots){var n=db.mapper().createObjectNode();n.put("snapshot_id",s.id());n.put("mutation_version",s.mutation());ids.add(n);}return ids;
    }
    void fresh(WorkbenchResourceGuard.Context c,Locked locked,Map<String,Object> view){
        // All source rows and their writer version gates are already locked, including after view waits.
        long now=db.now();
        if(!locked.manifest.equals(c.authority().path("manifestId").asText())||locked.actor!=c.caller().actorUserId()
                ||!locked.view.equals(view.get("view_id"))||!locked.manifest.equals(view.get("manifest_id"))||locked.actor!=number(view,"actor_user_id"))fail("snapshot_foreign");
        if(!Set.of("valid","recheck").contains(view.get("state")))fail("snapshot_not_usable");
        if(number(view,"expires_ms")<=now)fail("snapshot_expired");
        for(var s:locked.snapshots)if(s.expires()<=now)fail("snapshot_expired");
    }
    void finish(WorkbenchResourceGuard.Context c,Locked locked,Map<String,Object> view){
        fresh(c,locked,view);if(!locked.observed.equals(verifyBodies(locked)))fail("source_changed");fresh(c,locked,view);
    }
    private Map<Key,Fingerprint> verifyBodies(Locked locked){
        Map<Long,Set<Long>> ids=new LinkedHashMap<>();for(var s:locked.sources)ids.computeIfAbsent(s.snapshot().chat(),ignored->new java.util.TreeSet<>()).add(s.message());
        Map<Key,WorkbenchMessageQueryRepository.Fact> current=new HashMap<>();
        for(var chat:ids.entrySet()){List<Long> all=new ArrayList<>(chat.getValue());for(int at=0;at<all.size();at+=64){
            var batch=all.subList(at,Math.min(at+64,all.size()));for(var f:facts.projectionSourceMetadata(chat.getKey(),batch))
                if(f.chatId()!=chat.getKey()||!batch.contains(f.id())||current.putIfAbsent(new Key(f.chatId(),f.id()),f)!=null)fail("source_changed");
        }}
        Map<Key,Fingerprint> answer=new HashMap<>();
        for(var s:locked.sources){Key key=new Key(s.snapshot().chat(),s.message());var f=current.get(key);
            if(f==null||f.recalled()||!f.hasBody()||!Set.of("text","emoji").contains(f.type())||f.createdAt()==null
                    ||f.contentRevision()!=s.revision()||!s.hash().equals(f.bodySha256())||f.totalBytes()!=s.total()||s.end()>f.totalBytes())fail("source_changed");
            long created=WorkbenchResourceGuard.epoch(f.createdAt(),s.snapshot().zone());
            if(s.snapshot().from()!=null&&created<s.snapshot().from()||s.snapshot().to()!=null&&created>=s.snapshot().to())fail("source_changed");
            answer.put(key,new Fingerprint(f.contentRevision(),f.messageRevision(),f.bodySha256(),f.totalBytes(),f.type(),f.createdAt(),f.recalled(),f.hasBody()));
        }
        return Collections.unmodifiableMap(answer);
    }
    private static String marks(int size){if(size<1)throw WorkbenchException.fail("source_changed");return String.join(",",Collections.nCopies(size,"?"));}
    private static Map<String,Object> one(List<Map<String,Object>> rows,String reason){if(rows.size()!=1)fail(reason);return rows.get(0);}
    private static long number(Map<String,Object> row,String key){return WorkbenchResourceGuard.number(row.get(key));}
    private static String string(Map<String,Object> row,String key){Object v=row.get(key);if(!(v instanceof String)||((String)v).isBlank())fail("snapshot_foreign");return (String)v;}
    private static boolean flag(Object value){return WorkbenchResourceGuard.expired(value);}
    private static Long ms(java.time.Instant i){return i==null?null:i.toEpochMilli();}
    private static Long max(Long a,Long b){return a==null?b:b==null?a:Math.max(a,b);}
    private static Long min(Long a,Long b){return a==null?b:b==null?a:Math.min(a,b);}
    private static void checkIntersection(Long from,Long to){if(from!=null&&to!=null&&from>=to)fail("input_scope_denied");}
    private static void fail(String reason){throw WorkbenchException.fail(reason);}
}
