package com.nexus.chat.service.agent.workbench;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.nexus.chat.exception.agent.AgentErrorCode;
import com.nexus.chat.repository.agent.WorkbenchCandidateRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/** Full actor metadata is fetched once in two projections; paging never creates a session. */
@Service
public class WorkbenchCandidateService {
    private record Key(int typeRank,int emptyRank,String nameKey,long id) {}
    private record Row(WorkbenchCandidateRepository.Candidate candidate,Long chatId,Key key) {}
    private static final Comparator<Key> ORDER=Comparator.comparingInt(Key::typeRank)
            .thenComparingInt(Key::emptyRank).thenComparing(Key::nameKey).thenComparingLong(Key::id);
    private final WorkbenchCandidateRepository repository;
    private final ObjectMapper mapper;
    public WorkbenchCandidateService(WorkbenchCandidateRepository repository,ObjectMapper mapper) {
        this.repository=repository;this.mapper=mapper;
    }
    @Transactional(isolation=Isolation.REPEATABLE_READ)
    public Map<String,Object> page(long actor,String query,String type,int limit,String cursor) {
        if(actor<1||limit<1||limit>50||!Set.of("all","contact","group").contains(type)||query!=null&&query.length()>128)
            throw new WorkbenchException(AgentErrorCode.AGENT_PARAM_40001,"bad_targets",false);
        String normalized=WorkbenchNames.normalize(query),queryHash=CanonicalJsonV3.sha256(normalized.getBytes(StandardCharsets.UTF_8));
        Map<String,Object> old=cursor==null?null:repository.cursor(decode(cursor)); // 1 data statement when present.
        if(cursor!=null&&old==null)throw cursorError("cursor_unknown");
        if(old!=null) {
            if(number(old.get("actor_user_id"))!=actor)throw cursorError("cursor_foreign");
            if(!Objects.equals(old.get("query_hash"),queryHash)||!Objects.equals(old.get("type"),type)
                    ||number(old.get("page_limit"))!=limit||!Objects.equals(old.get("sort_version"),"cand-2"))throw cursorError("cursor_mismatch");
            if(Boolean.TRUE.equals(old.get("expired"))||old.get("expired") instanceof Number n&&n.intValue()!=0)throw cursorError("cursor_expired");
        }
        List<Row> all=rows(actor); // Exactly directory + direct-chat batch; includes ownership, no extra lookups.
        String directory=directoryHash(all);
        if(old!=null&&!directory.equals(old.get("directory_version")))throw cursorError("cursor_stale");
        Key after=old==null?null:new Key("contact".equals(old.get("last_type"))?0:1,(int)number(old.get("last_empty_rank")),
                (String)old.get("last_name_key"),number(old.get("last_id")));
        List<Row> eligible=all.stream().filter(r->("all".equals(type)||type.equals(r.candidate.type()))
                &&(normalized.isEmpty()||r.key.nameKey.contains(normalized)||WorkbenchNames.normalize(r.candidate.username()).contains(normalized))
                &&(after==null||ORDER.compare(r.key,after)>0)).limit(limit+1L).toList();
        boolean more=eligible.size()>limit;
        List<Row> selected=eligible.subList(0,Math.min(limit,eligible.size()));
        String next=null;
        if(more) {
            Row last=selected.get(selected.size()-1);String id=UUID.randomUUID().toString().replace("-","");
            long now=System.currentTimeMillis();
            repository.saveCursor(id,actor,queryHash,type,limit,directory,last.candidate.type(),last.key.emptyRank,last.key.nameKey,last.key.id,now,now+300000);
            next=Base64.getUrlEncoder().withoutPadding().encodeToString(id.getBytes(StandardCharsets.US_ASCII)); // At most fourth data statement.
        }
        Map<String,Object> result=new LinkedHashMap<>();result.put("items",selected.stream().map(this::item).toList());
        result.put("nextCursor",next);result.put("hasMore",more);result.put("limit",limit);result.put("type",type);result.put("directoryVersion",directory);return result;
    }
    @Transactional(readOnly=true,isolation=Isolation.REPEATABLE_READ)
    public Map<String,Object> resources(long actor) {
        List<Row> all=rows(actor);List<Map<String,Object>> contacts=new ArrayList<>(),groups=new ArrayList<>();
        for(Row row:all){Map<String,Object> r=new LinkedHashMap<>();r.put("type",row.candidate.type());r.put("id",row.candidate.id());r.put("chatId",row.chatId);
            r.put("label","contact".equals(row.candidate.type())?row.candidate.username():row.candidate.legacyLabel()==null?"":row.candidate.legacyLabel());
            ("contact".equals(row.candidate.type())?contacts:groups).add(r);}
        return Map.of("contacts",contacts,"groups",groups); // Complete old collection, not two truncated 50-row pages.
    }
    private List<Row> rows(long actor) {
        var directory=repository.directory(actor);var chats=repository.directChats(actor);
        return directory.stream().map(this::canonicalDisplay).map(c->{String folded=WorkbenchNames.normalize(c.displayName());
            return new Row(c,"group".equals(c.type())?c.id():chats.get(c.id()),new Key("contact".equals(c.type())?0:1,folded.isEmpty()?1:0,folded,c.id()));})
            .sorted(Comparator.comparing(Row::key,ORDER)).toList();
    }
    private WorkbenchCandidateRepository.Candidate canonicalDisplay(WorkbenchCandidateRepository.Candidate c){String name=c.displayName();if(WorkbenchNames.normalize(name).isEmpty())name="contact".equals(c.type())?c.username():null;return new WorkbenchCandidateRepository.Candidate(c.type(),c.id(),name,c.username(),c.avatarUrl(),c.legacyLabel());}
    private String directoryHash(List<Row> rows) {
        List<Map<String,Object>> ids=new ArrayList<>();
        for(Row row:rows){Map<String,Object> d=new LinkedHashMap<>();d.put("type",row.candidate.type());d.put("id",row.candidate.id());
            d.put("displayNameFolded",row.key.nameKey);d.put("username",row.candidate.username());d.put("avatar",row.candidate.avatarUrl());d.put("chatId",row.chatId);ids.add(d);}
        return CanonicalJsonV3.hash(mapper.valueToTree(ids));
    }
    private Map<String,Object> item(Row row) {
        Map<String,Object> r=new LinkedHashMap<>();r.put("type",row.candidate.type());r.put("id",row.candidate.id());r.put("chatId",row.chatId);
        r.put("displayName",row.candidate.displayName());r.put("username",row.candidate.username());r.put("avatarUrl",row.candidate.avatarUrl());r.put("hasChat",row.chatId!=null);return r;
    }
    private static String decode(String cursor) {
        if(cursor.length()>2048||!cursor.matches("[A-Za-z0-9_-]+"))throw cursorError("cursor_unknown");
        try {String s=new String(Base64.getUrlDecoder().decode(cursor),StandardCharsets.US_ASCII);if(!s.matches("[a-f0-9]{32}"))throw cursorError("cursor_unknown");return s;}
        catch(IllegalArgumentException e){throw cursorError("cursor_unknown");}
    }
    private static long number(Object n){if(!(n instanceof Number value))throw cursorError("cursor_unknown");return value.longValue();}
    private static WorkbenchException cursorError(String reason){return new WorkbenchException(AgentErrorCode.AGENT_SCOPE_40902,reason,true);}
}
