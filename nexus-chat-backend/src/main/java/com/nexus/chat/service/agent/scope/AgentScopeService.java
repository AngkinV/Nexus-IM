package com.nexus.chat.service.agent.scope;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.nexus.chat.model.agent.*;
import com.nexus.chat.repository.*;
import com.nexus.chat.repository.agent.*;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import java.util.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import static com.nexus.chat.service.agent.scope.ScopeDtos.*;

@Service
@RequiredArgsConstructor
public class AgentScopeService {
    private final AgentScopeBindingRepository bindings;
    private final AgentScopeGrantRepository grants;
    private final ChatMemberRepository members;
    private final ChatRepository chats;
    private final ContactRepository contacts;
    private final ObjectMapper json;
    // Non-final: retain the existing six-argument constructor; missing authority fails closed.
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private AgentSessionRepository sessions;
    @jakarta.persistence.PersistenceContext
    private jakarta.persistence.EntityManager hierarchyEntityManager;
    @org.springframework.beans.factory.annotation.Autowired
    private AgentSessionRepository scopeSessions;
    @jakarta.persistence.PersistenceContext
    private jakarta.persistence.EntityManager scopeEntityManager;
    private static final ThreadLocal<AuthorizedScope> RUNTIME = new ThreadLocal<>();
    public static AutoCloseable runtime(String header) {
        if (RUNTIME.get() != null) throw denied();
        try {
            if (header == null || !header.matches("[A-Za-z0-9_-]+") || header.length()>32768) throw denied();
            RUNTIME.set(new ObjectMapper().findAndRegisterModules().readValue(Base64.getUrlDecoder().decode(header),AuthorizedScope.class));
            return RUNTIME::remove;
        } catch(Exception e) { RUNTIME.remove(); throw denied(); }
    }
    private static ResponseStatusException denied() { return new ResponseStatusException(HttpStatus.FORBIDDEN,"Scope denied"); }
    private <T> T decode(String s,Class<T> t) { try { T value=json.readValue(s,t); if(value==null) throw denied(); return value; } catch(Exception e) { throw denied(); } }
    private String encode(Object v) { try { return json.writeValueAsString(v); } catch(Exception e) { throw new IllegalStateException(e); } }
    private record Effective(Selection selection, List<Long> chats, List<Long> users) {}
    private record ScopeState(AgentScopeBinding binding, Selection explicit, Effective effective, Effective parent) {}

    private List<AgentSession> lockHierarchy(Long actor, String session) {
        // One-shot sessions are a separate server-generated, non-persistent protocol, never a parent.
        if (session != null && session.matches("as_oneshot_[A-Za-z0-9_-]+")) return List.of();
        if (sessions == null) throw denied();
        var chain = sessions.lockOwnedHierarchy(actor, session);
        if (chain == null || chain.isEmpty()) throw denied();
        return chain;
    }
    /** Only literal binding absence is distinguishable from ownership/storage failure. */
    public static final class MissingScopeBindingException extends ResponseStatusException {
        public MissingScopeBindingException() { super(HttpStatus.FORBIDDEN, "Scope binding is missing"); }
    }
    private AgentScopeBinding binding(Long actor, String session, boolean allowTombstone) {
        var b = bindings.lockBySessionId(session).orElseThrow(MissingScopeBindingException::new);
        refreshBinding(b);
        if (!Objects.equals(actor, b.actorUserId) || (!allowTombstone && b.tombstone)) throw denied();
        return b;
    }
    private void refreshBinding(AgentScopeBinding b) {
        if (hierarchyEntityManager == null) {
            if (b.sessionId != null && b.sessionId.matches("as_oneshot_[A-Za-z0-9_-]+")) return;
            throw denied();
        }
        // A lock query alone does not refresh an entity already held by OpenEntityManagerInView.
        hierarchyEntityManager.refresh(b, jakarta.persistence.LockModeType.PESSIMISTIC_WRITE);
    }
    private Selection selection(AgentScopeBinding b) {
        try {
            var tree = json.readTree(b.selectionJson);
            return tree.has("hierarchySelection") ? json.treeToValue(tree.get("hierarchySelection"), Selection.class)
                    : decode(b.selectionJson, Selection.class);
        } catch (Exception e) { throw denied(); }
    }
    private String effectiveFingerprint(AgentScopeBinding b) {
        try { var node = json.readTree(b.selectionJson).get("hierarchyEffectiveKey"); return node == null ? null : node.textValue(); }
        catch (Exception e) { throw denied(); }
    }
    private boolean currentChat(Long id, boolean group) {
        if(hierarchyEntityManager==null) throw denied();
        var found=chats.findById(id); if(found.isEmpty()) return false;
        try { hierarchyEntityManager.refresh(found.get(),jakarta.persistence.LockModeType.PESSIMISTIC_READ); }
        catch(jakarta.persistence.EntityNotFoundException deleted) { return false; }
        return Objects.equals(id,found.get().getId()) && (!group || found.get().getType()==com.nexus.chat.model.Chat.ChatType.group);
    }
    private boolean currentMember(Long actor,Long chat) {
        if(hierarchyEntityManager==null) throw denied();
        var found=members.findByChatIdAndUserId(chat,actor); if(found.isEmpty()) return false;
        try { hierarchyEntityManager.refresh(found.get(),jakarta.persistence.LockModeType.PESSIMISTIC_READ); }
        catch(jakarta.persistence.EntityNotFoundException revoked) { return false; }
        return Objects.equals(actor,found.get().getUserId()) && Objects.equals(chat,found.get().getChatId());
    }
    private boolean currentContact(Long actor,Long user) {
        if(hierarchyEntityManager==null) throw denied();
        var found=contacts.findByUserIdAndContactUserId(actor,user); if(found.isEmpty()) return false;
        try { hierarchyEntityManager.refresh(found.get(),jakarta.persistence.LockModeType.PESSIMISTIC_READ); }
        catch(jakarta.persistence.EntityNotFoundException revoked) { return false; }
        return Objects.equals(actor,found.get().getUserId()) && Objects.equals(user,found.get().getContactUserId());
    }
    private List<Long> ceilingIds(com.fasterxml.jackson.databind.JsonNode node) {
        if(node==null||!node.isArray()||node.size()>200) throw denied(); var ids=new TreeSet<Long>();
        for(var id:node) if(!id.isIntegralNumber()||!id.canConvertToLong()||id.longValue()<1||!ids.add(id.longValue())) throw denied();
        return List.copyOf(ids);
    }
    private Effective ceiling(AgentScopeBinding b,Selection selected,Effective resolved,Effective parent) {
        try {
            var node=json.readTree(b.selectionJson);
            if(!node.has("hierarchyChatIds")&&!node.has("hierarchyContactUserIds")) return intersect(resolved,parent);
            return new Effective(selected,ceilingIds(node.get("hierarchyChatIds")),ceilingIds(node.get("hierarchyContactUserIds")));
        } catch(ResponseStatusException e) { throw e; } catch(Exception e) { throw denied(); }
    }
    private String hierarchyJson(Selection selected,Effective ceiling,String fingerprint) {
        var stored=new LinkedHashMap<String,Object>(); stored.put("hierarchySelection",selected);
        stored.put("hierarchyChatIds",ceiling.chats()); stored.put("hierarchyContactUserIds",ceiling.users());
        if(fingerprint!=null) stored.put("hierarchyEffectiveKey",fingerprint);
        return encode(stored); // Internal binding metadata only: never added to the closed run snapshot.
    }
    private void requireCurrentSelection(Selection selected,Effective current) {
        if(!new HashSet<>(selected.targets()).equals(new HashSet<>(current.selection().targets()))) throw denied();
    }
    private Effective available(Long actor, Selection explicit) {
        var targets = new ArrayList<Target>(); var ids = new TreeSet<Long>(); var users = new TreeSet<Long>();
        for (var target : explicit.targets().stream().distinct().sorted(Comparator.comparing(Target::type).thenComparing(Target::id)).toList()) {
            try {
                var resolved = resolve(actor, new Selection(List.of(target), explicit.timeRange()));
                if("group".equals(target.type())) {
                    if(!currentChat(target.id(),true)||!currentMember(actor,target.id())) continue;
                    targets.add(target); ids.add(target.id());
                } else {
                    if(!currentContact(actor,target.id())) continue;
                    targets.add(target); users.add(target.id());
                    for(Long id:resolved) if(currentChat(id,false)&&currentMember(actor,id)) ids.add(id);
                }
            } catch (ResponseStatusException revoked) { /* No longer owned resources are not effective authority. */ }
        }
        var selected = new Selection(targets.stream().distinct().sorted(Comparator.comparing(Target::type).thenComparing(Target::id)).toList(), explicit.timeRange());
        return new Effective(selected, List.copyOf(ids), List.copyOf(users));
    }
    private TimeRange intersection(TimeRange child, TimeRange parent) {
        var from = child.fromInclusive(); var to = child.toExclusive();
        if (parent.fromInclusive() != null && (from == null || from.isBefore(parent.fromInclusive()))) from = parent.fromInclusive();
        if (parent.toExclusive() != null && (to == null || to.isAfter(parent.toExclusive()))) to = parent.toExclusive();
        if (from != null && to != null && !from.isBefore(to)) throw denied();
        return new TimeRange(from, to, child.timeZone());
    }
    private Effective intersect(Effective child, Effective parent) {
        var ids = child.chats().stream().filter(parent.chats()::contains).toList();
        var users = child.users().stream().filter(parent.users()::contains).toList();
        var targets = child.selection().targets().stream().filter(t -> "group".equals(t.type()) ? ids.contains(t.id()) : users.contains(t.id())).toList();
        return new Effective(new Selection(targets, intersection(child.selection().timeRange(), parent.selection().timeRange())), ids, users);
    }
    private void requireWithin(List<Long> ids, List<Long> users, TimeRange range, Effective cap) {
        if (!cap.chats().containsAll(ids) || !cap.users().containsAll(users) || !within(range, cap.selection().timeRange())) throw denied();
    }
    private ScopeState state(Long actor, String session) {
        var chain = lockHierarchy(actor, session);
        if (chain.isEmpty()) {
            var b = binding(actor, session, false); var explicit = selection(b);
            return new ScopeState(b, explicit, available(actor, explicit), null);
        }
        Effective parent = null; ScopeState result = null; String lineage = "";
        for (var node : chain) {
            var b = binding(actor, node.getSessionId(), false); var explicit = selection(b);
            var effective = available(actor, explicit);
            if (parent != null) {
                var explicitCeiling = ceiling(b,explicit,effective,parent);
                effective = intersect(intersect(effective,explicitCeiling),parent);
                String fingerprint = key(actor, b.sessionId, b.sessionGeneration, effective.chats(), effective.users(), effective.selection().timeRange()) + "|" + lineage;
                String previous = effectiveFingerprint(b);
                if (previous != null && !previous.equals(fingerprint)) { b.bindingVersion++; revoke(b.sessionId); }
                if (!fingerprint.equals(previous)) {
                    b.selectionJson = hierarchyJson(explicit,explicitCeiling,fingerprint); bindings.saveAndFlush(b);
                }
            }
            result = new ScopeState(b, explicit, effective, parent);
            lineage += b.sessionId + ":" + b.sessionGeneration + ":" + b.bindingVersion + ";";
            parent = effective;
        }
        return result;
    }
    @Transactional(noRollbackFor = ResponseStatusException.class) public Binding get(Long actor,String session) {
        var s = state(actor, session); var b = s.binding();
        return new Binding(b.bindingVersion, b.sessionGeneration, s.parent() == null ? s.explicit() : s.effective().selection());
    }
    /** Exposes no scope data; only tells an already-owned list row whether delete cleanup may be retried. */
    @Transactional(readOnly = true) public boolean isDeletePending(Long actor, String session) {
        if (actor == null || actor < 1 || session == null || !session.matches("[A-Za-z0-9_-]{1,64}")) return false;
        return bindings.findById(session)
                .filter(binding -> Objects.equals(actor, binding.actorUserId))
                .map(binding -> binding.tombstone)
                .orElse(false);
    }
    @Transactional public Binding create(Long actor,String session,Selection requested) {
        if(actor==null||actor<1||session==null||!session.matches("[A-Za-z0-9_-]{1,64}")||bindings.existsById(session)||sessions==null) throw denied();
        var chain = lockHierarchy(actor, session);
        if (chain.isEmpty()) throw denied();
        ScopeState parent = chain.size() > 1 ? state(actor, chain.get(chain.size()-2).getSessionId()) : null;
        Selection initial = requested == null && parent != null ? parent.effective().selection() : requested;
        resolve(actor, initial); var effective = requested==null&&parent!=null ? parent.effective() : available(actor, initial);
        if (parent != null) { requireCurrentSelection(initial,effective); requireWithin(effective.chats(),effective.users(),initial.timeRange(),parent.effective()); }
        var b = new AgentScopeBinding(); b.sessionId=session; b.actorUserId=actor; b.bindingVersion=1;
        b.selectionJson = parent == null ? encode(initial) : hierarchyJson(initial,effective,null); bindings.saveAndFlush(b);
        return get(actor, session); // Child inheritance is a resource cap, not a grant or MCP/egress consent.
    }
    /**
     * Persistent-session entry point: the lifecycle marker and the actual binding commit
     * together. The marker only records protocol entry; Binding remains the sole scope
     * authority. A marked session cannot silently recreate a lost binding as new/legacy.
     * The lower-level create primitive also serves synthetic scope-only callers.
     */
    @Transactional public Binding initializeSessionBinding(Long actor,String session,Selection selection) {
        if(actor==null||actor<1||session==null||!session.matches("[A-Za-z0-9_-]{1,64}")
                ||scopeSessions==null||scopeEntityManager==null) throw denied();
        var entity=scopeSessions.findBySessionIdAndUserId(session,actor).orElseThrow(AgentScopeService::denied);
        scopeEntityManager.refresh(entity,jakarta.persistence.LockModeType.PESSIMISTIC_WRITE);
        if(!Objects.equals(actor,entity.getUserId())||!Objects.equals(session,entity.getSessionId())
                ||entity.getScopeContractVersion()!=null) throw denied();
        var binding=create(actor,session,selection);
        entity.initializeScopeContractV1();
        // Server-only compare-and-set; updatable=false also prevents stale JPA saves/renames
        // from clearing or downgrading this fact. This is DML in the binding transaction, never DDL.
        int written=scopeEntityManager.createNativeQuery("UPDATE agent_session SET scope_contract_version=:version"
                + " WHERE id=:id AND user_id=:actor AND scope_contract_version IS NULL")
                .setParameter("version",entity.getScopeContractVersion()).setParameter("id",entity.getId())
                .setParameter("actor",actor).executeUpdate();
        if(written!=1) throw new IllegalStateException("Session scope contract could not be initialized atomically");
        scopeSessions.saveAndFlush(entity);
        return binding;
    }
    /** Server-only compatibility authority: no client target type, exactly one real member chat. */
    @Transactional public AuthorizedScope authorizeOneShotChat(Long actor,String session,String run,Long chatId) {
        if(actor==null||actor<1||chatId==null||!members.existsByChatIdAndUserId(chatId,actor)||chats.findById(chatId).isEmpty()) throw denied();
        if(session==null||!session.matches("as_oneshot_[A-Za-z0-9_-]+")||bindings.existsById(session)) throw denied();
        var b=new AgentScopeBinding(); b.sessionId=session; b.actorUserId=actor; b.bindingVersion=1;
        b.selectionJson=encode(new Selection(List.of(),TimeRange.unbounded())); bindings.saveAndFlush(b);
        var ids=List.of(chatId); var users=List.<Long>of(); var range=TimeRange.unbounded();
        var s=new AuthorizedScope(1,UUID.randomUUID().toString(),actor,session,run,1,1,b.sessionGeneration,ids,users,range,key(actor,session,b.sessionGeneration,ids,users,range));
        var g=new AgentScopeGrant(); g.grantId=s.grantId(); g.sessionId=session; g.runId=run; g.actorUserId=actor; g.active=true; g.scopeJson=encode(s); grants.saveAndFlush(g); return s;
    }
    @Transactional(noRollbackFor = ResponseStatusException.class) public Binding update(Long actor,String session,Update update) {
        if(update==null||update.selection()==null) throw denied();
        var s=state(actor,session); var b=s.binding(); checkVersion(b,update.expectedBindingVersion()); var selected=checkedSelection(actor,update.selection());
        var effective=available(actor,selected);
        if (s.parent()!=null) { requireCurrentSelection(selected,effective); requireWithin(effective.chats(),effective.users(),selected.timeRange(),s.parent()); }
        b.bindingVersion++; b.selectionJson=s.parent()==null?encode(selected):hierarchyJson(selected,effective,null); bindings.saveAndFlush(b); revoke(session);
        return s.parent()==null ? new Binding(b.bindingVersion,b.sessionGeneration,selected) : get(actor,session);
    }
    private void checkVersion(AgentScopeBinding b,Long expected) { if(expected==null||expected!=b.bindingVersion) throw new ResponseStatusException(HttpStatus.CONFLICT,"Binding version conflict"); }
    public Selection checkedSelection(Long actor, Selection selection) {
        resolve(actor,selection);
        return new Selection(selection.targets().stream().distinct()
                .sorted(Comparator.comparing(Target::type).thenComparing(Target::id)).toList(),selection.timeRange());
    }
    private List<Long> resolve(Long actor,Selection s) {
        if(s==null||s.targets()==null||s.timeRange()==null) throw denied(); var ids=new TreeSet<Long>();
        for(var t:s.targets()) {
            if(t.id()==null||t.id()<1) throw denied();
            if("group".equals(t.type())) {
                if(!members.existsByChatIdAndUserId(t.id(),actor)||chats.findById(t.id()).filter(c->c.getType()==com.nexus.chat.model.Chat.ChatType.group).isEmpty()) throw denied(); ids.add(t.id());
            } else if("contact".equals(t.type())) {
                if(!contacts.existsByUserIdAndContactUserId(actor,t.id())) throw denied();
                chats.findDirectChatBetweenUsers(actor,t.id()).ifPresent(c->ids.add(c.getId()));
            } else throw denied();
        } return List.copyOf(ids);
    }
    @Transactional(noRollbackFor = ResponseStatusException.class) public AuthorizedScope authorize(Long actor,String session,String run,Selection override,boolean confirmed,Long expected,String retryOf,boolean resume) {
        if(actor==null||actor<1||session==null||!session.matches("[A-Za-z0-9_-]{1,64}")||run==null||!run.matches("[A-Za-z0-9_-]{1,64}")) throw denied();
        var current=state(actor,session); var b=current.binding(); checkVersion(b,expected); if(!confirmed) throw denied();
        var selection=resume && override==null ? new Selection(List.of(),TimeRange.unbounded()) : override==null ? (current.parent()==null?current.explicit():current.effective().selection()) : override;
        boolean effectiveSelection=current.parent()!=null&&selection.equals(current.effective().selection());
        var ids=effectiveSelection?current.effective().chats():resolve(actor,selection);
        var users=effectiveSelection?current.effective().users():selection.targets().stream().filter(t->"contact".equals(t.type())).map(Target::id).distinct().sorted().toList();
        var key=key(actor,session,b.sessionGeneration,ids,users,selection.timeRange());
        var previous=grants.findBySessionIdAndRunId(session,resume?run:retryOf==null?run:retryOf);
        long version=1;
        if(resume||retryOf!=null) {
            var old=previous.stream().map(g->decode(g.scopeJson,AuthorizedScope.class)).max(Comparator.comparingLong(AuthorizedScope::authorizationVersion)).orElseThrow(AgentScopeService::denied);
            String sourceRun=resume?run:retryOf;
            if(!Objects.equals(old.actorUserId(),actor)||!Objects.equals(old.sessionId(),session)
                    ||!Objects.equals(old.runId(),sourceRun)||old.schemaVersion()!=1
                    ||old.sessionGeneration()!=b.sessionGeneration
                    ||!key(actor,session,old.sessionGeneration(),old.chatIds(),old.contactUserIds(),old.timeRange()).equals(old.scopeKey())) throw denied();
            for(var persisted:previous) {
                if(!Objects.equals(persisted.actorUserId,actor)||!Objects.equals(persisted.sessionId,session)||!Objects.equals(persisted.runId,sourceRun)) throw denied();
            }
            if (resume && current.parent()!=null && old.bindingVersion()!=b.bindingVersion) throw denied();
            if (resume && override == null) {
                ids=old.chatIds(); users=old.contactUserIds(); selection=new Selection(List.of(),old.timeRange());
                key=key(actor,session,b.sessionGeneration,ids,users,selection.timeRange());
            }
            if(resume&&!key.equals(old.scopeKey())) throw denied();
            if(!old.chatIds().containsAll(ids)||!old.contactUserIds().containsAll(users)||!within(selection.timeRange(),old.timeRange())) throw denied();
            if(resume) version=old.authorizationVersion()+1;
            if(!resume&&(run.equals(retryOf)||!grants.findBySessionIdAndRunId(session,run).isEmpty())) throw denied();
        } else if(!previous.isEmpty()) throw denied();
        if (current.parent()!=null) requireWithin(ids,users,selection.timeRange(),current.effective());
        for(Long id:ids) if(!currentChat(id,false)||!currentMember(actor,id)) throw denied();
        for(Long id:users) if(!currentContact(actor,id)) throw denied();
        for(var g:grants.findBySessionIdAndRunId(session,run)) {g.active=false; grants.save(g);}
        var scope=new AuthorizedScope(1,UUID.randomUUID().toString(),actor,session,run,b.bindingVersion,version,b.sessionGeneration,ids,users,selection.timeRange(),key);
        var g=new AgentScopeGrant(); g.grantId=scope.grantId(); g.sessionId=session; g.runId=run; g.actorUserId=actor; g.active=true; g.scopeJson=encode(scope); grants.saveAndFlush(g); return scope;
    }
    /** A binding GET/summary type is not consent. Only this separate explicit command creates the first read grant. */
    @Transactional public SummaryScopeAuthorization confirmSummaryScope(Long actor, String session, SummaryScopeRequest request) {
        com.nexus.chat.security.CurrentUser.require(actor);
        if (request == null || request.consent() != SummaryScopeConsent.CONFIRM_CURRENT_READ_SCOPE)
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "SUMMARY_SCOPE_CONSENT_REQUIRED");
        String run = request.runId() == null ? "run_" + UUID.randomUUID().toString().replace("-", "") : request.runId();
        requireSummaryRun(run);
        var binding = currentSummaryBinding(actor, session, request.chatId(), request.expectedBindingVersion());
        var history = grants.findBySessionIdAndRunId(session, run);
        // Original authorize owns the single grant table/UUID/versioning. Never revive an inactive/stale row.
        var scope = history.isEmpty()
                ? authorize(actor, session, run, null, request.consent() == SummaryScopeConsent.CONFIRM_CURRENT_READ_SCOPE,
                        binding.bindingVersion(), null, false)
                : currentSummaryGrant(actor, session, run, request.chatId(), binding);
        checkSummaryBinding(actor, session, binding);
        scope = validate(actor, session, run, scope);
        checkSummaryBinding(actor, session, binding);
        return new SummaryScopeAuthorization(run, scope, binding);
    }

    /** READ stream inherits the SAME confirmed run UUID, without authorizing from its summary type or another run. */
    @Transactional public AuthorizedScope authorizeCurrentSummary(Long actor, String session, String run, Long chat, Long expected) {
        com.nexus.chat.security.CurrentUser.require(actor);
        requireSummaryRun(run);
        var binding = currentSummaryBinding(actor, session, chat, expected);
        return currentSummaryGrant(actor, session, run, chat, binding);
    }

    private static void requireSummaryRun(String run) {
        if (run == null || !run.matches("[A-Za-z0-9_-]{8,64}"))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "SUMMARY_SCOPE_INVALID_RUN");
    }
    private Binding currentSummaryBinding(Long actor, String session, Long chat, Long expected) {
        if (chat == null || chat < 1) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "SUMMARY_SCOPE_INVALID_CHAT");
        var b = get(actor, session);
        if (!Objects.equals(expected, b.bindingVersion())) throw new ResponseStatusException(HttpStatus.CONFLICT, "UNREAD_SUMMARY_SCOPE_CONTEXT_CHANGED");
        var selection = checkedSelection(actor, b.selection());
        if (!resolve(actor, selection).equals(List.of(chat)) || !members.existsByChatIdAndUserId(chat, actor) || chats.findById(chat).isEmpty())
            throw denied();
        return b;
    }
    private void checkSummaryBinding(Long actor, String session, Binding binding) {
        com.nexus.chat.security.CurrentUser.require(actor);
        if (!get(actor, session).equals(binding))
            throw new ResponseStatusException(HttpStatus.CONFLICT, "UNREAD_SUMMARY_SCOPE_CONTEXT_CHANGED");
    }
    private AuthorizedScope currentSummaryGrant(Long actor, String session, String run, Long chat, Binding binding) {
        var history = grants.findBySessionIdAndRunId(session, run);
        if (history.isEmpty()) throw new ResponseStatusException(HttpStatus.CONFLICT, "UNREAD_SUMMARY_LIVE_SCOPE_UNAVAILABLE");
        if (history.size() != 1) throw new ResponseStatusException(HttpStatus.CONFLICT, "UNREAD_SUMMARY_SCOPE_GRANT_AMBIGUOUS");
        var grant = history.get(0); var scope = decode(grant.scopeJson, AuthorizedScope.class);
        if (!grant.active || !Objects.equals(grant.actorUserId, actor) || !session.equals(grant.sessionId) || !run.equals(grant.runId)
                || !grant.grantId.equals(scope.grantId()) || !Objects.equals(scope.actorUserId(), actor)
                || !session.equals(scope.sessionId()) || !run.equals(scope.runId())) throw denied();
        try { if (!UUID.fromString(scope.grantId()).toString().equals(scope.grantId())) throw denied(); }
        catch (IllegalArgumentException malformedUuid) { throw denied(); }
        if (scope.bindingVersion() != binding.bindingVersion() || scope.sessionGeneration() != binding.sessionGeneration())
            throw new ResponseStatusException(HttpStatus.CONFLICT, "UNREAD_SUMMARY_SCOPE_CONTEXT_CHANGED");
        var selection = binding.selection();
        var users = selection.targets().stream().filter(t -> "contact".equals(t.type())).map(Target::id).distinct().sorted().toList();
        if (!scope.chatIds().equals(List.of(chat)) || !scope.contactUserIds().equals(users) || !scope.timeRange().equals(selection.timeRange())
                || !scope.scopeKey().equals(key(actor, session, binding.sessionGeneration(), List.of(chat), users, selection.timeRange()))) throw denied();
        checkSummaryBinding(actor, session, binding);
        scope = validate(actor, session, run, scope); // Current active UUID, member/contact and original read authority.
        checkSummaryBinding(actor, session, binding);
        return scope;
    }
    private static boolean within(TimeRange child,TimeRange parent) {
        return (parent.fromInclusive()==null||(child.fromInclusive()!=null&&!child.fromInclusive().isBefore(parent.fromInclusive()))) && (parent.toExclusive()==null||(child.toExclusive()!=null&&!child.toExclusive().isAfter(parent.toExclusive())));
    }
    @Transactional(noRollbackFor = ResponseStatusException.class) public AuthorizedScope validate(Long actor,String session,String run,AuthorizedScope s) {
        if(s==null||s.schemaVersion()!=1||!Objects.equals(actor,s.actorUserId())||!Objects.equals(session,s.sessionId())||!Objects.equals(run,s.runId())) throw denied();
        var current=state(actor,session); var b=current.binding(); var g=grants.findById(s.grantId()).orElseThrow(AgentScopeService::denied);
        if (hierarchyEntityManager != null) hierarchyEntityManager.refresh(g, jakarta.persistence.LockModeType.PESSIMISTIC_WRITE);
        var p=decode(g.scopeJson,AuthorizedScope.class);
        if(!g.active||!Objects.equals(g.actorUserId,actor)||!Objects.equals(g.sessionId,session)||!Objects.equals(g.runId,run)||s.sessionGeneration()!=b.sessionGeneration||s.bindingVersion()!=b.bindingVersion||s.authorizationVersion()!=p.authorizationVersion()||s.sessionGeneration()!=p.sessionGeneration()||!p.chatIds().containsAll(s.chatIds())||!p.contactUserIds().containsAll(s.contactUserIds())||!within(s.timeRange(),p.timeRange())||!key(actor,session,b.sessionGeneration,s.chatIds(),s.contactUserIds(),s.timeRange()).equals(s.scopeKey())) throw denied();
        if (current.parent()!=null) requireWithin(s.chatIds(),s.contactUserIds(),s.timeRange(),current.effective());
        for(Long id:s.chatIds()) if(!currentChat(id,false)||!currentMember(actor,id)) throw denied();
        for(Long id:s.contactUserIds()) if(!currentContact(actor,id)) throw denied();
        return s;
    }
    @Transactional public AuthorizedScope requireChat(Long actor,Long chat) { var s=RUNTIME.get(); if(s==null) throw denied(); validate(actor,s.sessionId(),s.runId(),s); if(!s.chatIds().contains(chat)) throw denied(); return s; }
    @Transactional public void requireUser(Long actor,Long user) {var s=RUNTIME.get(); if(s==null) throw denied(); validate(actor,s.sessionId(),s.runId(),s); if(!Objects.equals(actor,user)&&!s.contactUserIds().contains(user)) throw denied();}
    private AgentScopeBinding lifecycleBinding(Long actor,String session,List<AgentSession> chain,boolean allowTombstone,boolean allowMissingRoot) {
        if(chain.isEmpty()) return binding(actor,session,allowTombstone);
        AgentScopeBinding result=null;
        for(var node:chain) {
            var found=bindings.lockBySessionId(node.getSessionId());
            if(found.isEmpty()) { if(allowMissingRoot&&chain.size()==1) return null; throw denied(); }
            result=found.get(); refreshBinding(result); if(!Objects.equals(actor,result.actorUserId)||(!allowTombstone&&result.tombstone)) throw denied();
        }
        return result;
    }
    @Transactional public void invalidate(Long actor,String session,boolean deleted) {
        var chain=lockHierarchy(actor,session);
        if(deleted&&!chain.isEmpty()&&!sessions.lockChildrenByParentSessionId(session).isEmpty()) throw new ResponseStatusException(HttpStatus.CONFLICT,"Cannot close a non-leaf agent session");
        var b=lifecycleBinding(actor,session,chain,deleted,false);
        if(!b.tombstone) { b.sessionGeneration++; b.tombstone=deleted; bindings.saveAndFlush(b); }
    }
    /** Called inside the session delete transaction before any physical leaf cleanup. */
    @Transactional public void invalidateForDelete(Long actor,String session) {
        var chain=lockHierarchy(actor,session);
        if(!chain.isEmpty()&&!sessions.lockChildrenByParentSessionId(session).isEmpty()) throw new ResponseStatusException(HttpStatus.CONFLICT,"Cannot delete a non-leaf agent session");
        var b=lifecycleBinding(actor,session,chain,true,true);
        if(b!=null&&!b.tombstone) { b.sessionGeneration++; b.tombstone=true; bindings.saveAndFlush(b); }
    }
    @Transactional public void revokeSession(Long actor,String session) {
        var chain=lockHierarchy(actor,session); lifecycleBinding(actor,session,chain,true,true); revoke(session);
    }
    private void revoke(String session) {for(var g:grants.findBySessionId(session)) {g.active=false; grants.save(g);} grants.flush();}
    public static String key(Long actor,String session,long generation,List<Long> chats,List<Long> users,TimeRange range) {
        if(session.contains("|")) throw denied();
        String raw="v1|"+actor+"|"+session+"|"+generation+"|"+csv(chats)+"|"+csv(users)+"|"+(range.fromInclusive()==null?"*":range.fromInclusive().toEpochMilli())+"|"+(range.toExclusive()==null?"*":range.toExclusive().toEpochMilli());
        try {return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(raw.getBytes(StandardCharsets.UTF_8)));}catch(Exception e){throw new IllegalStateException(e);}
    }
    private static String csv(List<Long> ids) {return ids.stream().distinct().sorted().map(String::valueOf).collect(java.util.stream.Collectors.joining(","));}
}
