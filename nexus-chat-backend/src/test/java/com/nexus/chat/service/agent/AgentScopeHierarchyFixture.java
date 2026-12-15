package com.nexus.chat.service.agent;

import com.nexus.chat.model.ChatMember;
import com.nexus.chat.model.Contact;
import com.nexus.chat.model.agent.AgentSession;
import com.nexus.chat.repository.ChatMemberRepository;
import com.nexus.chat.repository.ContactRepository;
import com.nexus.chat.repository.agent.AgentSessionRepository;
import com.nexus.chat.service.agent.scope.AgentScopeService;
import jakarta.persistence.EntityManager;
import org.springframework.test.util.ReflectionTestUtils;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Explicit legacy-test data only: no request-derived owner/session authority.
 * Mockito runs the real repository hierarchy default methods, not Spring transactions or JPA locks.
 * Existing test Chat rows, binding/grant maps and permission predicates remain authoritative;
 * refresh is a test no-op over those same concrete rows, not a database freshness receipt.
 */
final class AgentScopeHierarchyFixture {
    private record Access(Long actor, Long resource) {}
    private final Map<String,AgentSession> roots=new HashMap<>();
    private final Map<Access,ChatMember> memberRows=new HashMap<>();
    private final Map<Access,Contact> contactRows=new HashMap<>();
    final AgentSessionRepository sessions=mock(AgentSessionRepository.class,CALLS_REAL_METHODS);
    final EntityManager entityManager=mock(EntityManager.class);

    AgentScopeHierarchyFixture(AgentScopeService scopes, ChatMemberRepository members, ContactRepository contacts) {
        ReflectionTestUtils.setField(scopes,"sessions",sessions);
        ReflectionTestUtils.setField(scopes,"hierarchyEntityManager",entityManager);
        when(sessions.findHierarchyBySessionId(anyString())).thenAnswer(i -> {
            AgentSession root=roots.get(i.getArgument(0));
            return root==null?Optional.empty():Optional.of(new RootView(root));
        });
        when(sessions.lockBySessionId(anyString())).thenAnswer(i -> Optional.ofNullable(roots.get(i.getArgument(0))));
        when(sessions.lockChildrenByParentSessionId(anyString())).thenAnswer(i -> {
            if(!roots.containsKey(i.getArgument(0))) throw new IllegalArgumentException("Unregistered fixture root");
            return List.of(); // Only explicitly registered, parent-null roots exist in this fixture.
        });
        when(members.findByChatIdAndUserId(anyLong(),anyLong())).thenAnswer(i -> {
            Long chat=i.getArgument(0); Long actor=i.getArgument(1);
            ChatMember row=memberRows.get(new Access(actor,chat));
            return row!=null&&members.existsByChatIdAndUserId(chat,actor)?Optional.of(row):Optional.empty();
        });
        when(contacts.findByUserIdAndContactUserId(anyLong(),anyLong())).thenAnswer(i -> {
            Long actor=i.getArgument(0); Long other=i.getArgument(1);
            Contact row=contactRows.get(new Access(actor,other));
            return row!=null&&contacts.existsByUserIdAndContactUserId(actor,other)?Optional.of(row):Optional.empty();
        });
    }

    AgentScopeHierarchyFixture root(long owner,String sessionId) {
        if(owner<1||sessionId==null||!sessionId.matches("[A-Za-z0-9_-]{1,64}")) throw new IllegalArgumentException("Invalid fixture root");
        var existing=roots.get(sessionId);
        if(existing!=null) {
            if(existing.getUserId()!=owner) throw new IllegalArgumentException("A fixture session ID has exactly one owner");
            return this;
        }
        var root=new AgentSession(); root.setId((long)roots.size()+1); root.setUserId(owner);
        root.setSessionId(sessionId); root.setParentSessionId(null); roots.put(sessionId,root);
        return this;
    }
    AgentScopeHierarchyFixture member(long owner,long chatId) {
        if(owner<1||chatId<1) throw new IllegalArgumentException("Invalid fixture member");
        var row=new ChatMember(); row.setId((long)memberRows.size()+1); row.setUserId(owner); row.setChatId(chatId);
        memberRows.put(new Access(owner,chatId),row); return this;
    }
    AgentScopeHierarchyFixture contact(long owner,long otherUserId) {
        if(owner<1||otherUserId<1) throw new IllegalArgumentException("Invalid fixture contact");
        var row=new Contact(); row.setId((long)contactRows.size()+1); row.setUserId(owner); row.setContactUserId(otherUserId);
        contactRows.put(new Access(owner,otherUserId),row); return this;
    }
    private record RootView(AgentSession root) implements AgentSessionRepository.HierarchyView {
        @Override public String getSessionId() { return root.getSessionId(); }
        @Override public Long getUserId() { return root.getUserId(); }
        @Override public String getParentSessionId() { return root.getParentSessionId(); }
    }
}
