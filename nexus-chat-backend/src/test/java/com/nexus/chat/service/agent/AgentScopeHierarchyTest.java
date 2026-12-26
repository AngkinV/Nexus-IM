package com.nexus.chat.service.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.nexus.chat.model.Chat;
import com.nexus.chat.model.ChatMember;
import com.nexus.chat.model.Contact;
import com.nexus.chat.model.agent.AgentScopeBinding;
import com.nexus.chat.model.agent.AgentScopeGrant;
import com.nexus.chat.repository.ChatMemberRepository;
import com.nexus.chat.repository.ChatRepository;
import com.nexus.chat.repository.ContactRepository;
import com.nexus.chat.repository.MessageRepository;
import com.nexus.chat.repository.agent.*;
import com.nexus.chat.service.agent.scope.AgentScopeService;
import com.nexus.chat.service.agent.scope.AgentScopeToolGuard;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.server.ResponseStatusException;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import java.util.*;
import static com.nexus.chat.service.agent.scope.ScopeDtos.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Real service logic with isolated repositories; NOT a JPA/transaction/DB or deployed run receipt. */
class AgentScopeHierarchyTest {
    @Test void rootEmptySelectionRemainsEmptyNotAll() throws Exception {
        var f=new Fixture(); assertTrue(f.service.get(1L,"as_root001").selection().targets().isEmpty());
        var scope=f.service.authorize(1L,"as_root001","run_root001",null,true,1L,null,false);
        assertTrue(scope.chatIds().isEmpty()); assertTrue(scope.contactUserIds().isEmpty());
    }
    @Test void rootCanStillExplicitlySelectAnOwnedChatOutsideItsStoredSelection() throws Exception {
        var f=new Fixture(); f.allowGroup(10L); f.allowGroup(20L); f.rootSelection(groups(10L));
        var scope=f.service.authorize(1L,"as_root001","run_root001",groups(20L),true,1L,null,false);
        assertEquals(List.of(20L),scope.chatIds()); assertEquals(groups(10L),f.service.get(1L,"as_root001").selection());
    }
    @Test void childCannotSelectOutsideEmptyParent() throws Exception {
        var f=new Fixture(); f.allowGroup(10L);
        assertThrows(ResponseStatusException.class,()->f.service.update(1L,"as_child01",new Update(1L,groups(10L))));
    }
    @Test void tombstonedParentRejectsChildGet() throws Exception {
        var f=new Fixture(); f.root.tombstone=true;
        assertThrows(ResponseStatusException.class,()->f.service.get(1L,"as_child01"));
    }
    @Test void failedLeafDeleteCanRetryWithoutRestoringOldChildAuthority() throws Exception {
        var f=new Fixture();
        var old=f.service.authorize(1L,"as_child01","run_child01",null,true,1L,null,false);
        when(f.bindings.findById("as_child01")).thenReturn(Optional.of(f.child));

        f.service.invalidateForDelete(1L,"as_child01");
        long revokedGeneration=f.child.sessionGeneration;
        assertTrue(f.service.isDeletePending(1L,"as_child01"));
        assertFalse(f.service.isDeletePending(2L,"as_child01"),"pending state is owner-scoped and contains no scope data");

        // A failed external purge leaves the tombstone committed. DELETE may repeat this gate;
        // it must not bump again or reopen GET/authorize/resume/old-run validation.
        f.service.invalidateForDelete(1L,"as_child01");
        assertEquals(revokedGeneration,f.child.sessionGeneration);
        assertTrue(f.service.isDeletePending(1L,"as_child01"));
        assertThrows(ResponseStatusException.class,()->f.service.get(1L,"as_child01"));
        assertThrows(ResponseStatusException.class,()->f.service.authorize(1L,"as_child01","run_child02",null,true,1L,null,false));
        assertThrows(ResponseStatusException.class,()->f.service.authorize(1L,"as_child01",old.runId(),null,true,1L,null,true));
        assertThrows(ResponseStatusException.class,()->f.service.validate(1L,"as_child01",old.runId(),old));
    }
    @Test void missingParentIsNotPromotedToRoot() throws Exception {
        var f=new Fixture(); when(f.sessions.findHierarchyBySessionId("as_root001")).thenReturn(Optional.empty());
        assertThrows(ResponseStatusException.class,()->f.service.get(1L,"as_child01"));
    }
    @Test void childCreationInheritsOnlyTheCurrentCapWithoutCreatingAGrant() throws Exception {
        var f=new Fixture(); f.allowGroup(10L); f.rootSelection(groups(10L));
        AgentSessionHierarchyTest.link(f.sessions,"as_newchild1",1L,"as_root001");
        var result=f.service.create(1L,"as_newchild1",null); assertEquals(groups(10L),result.selection());
        verify(f.grants,never()).saveAndFlush(any(AgentScopeGrant.class));
    }
    @Test void childGrantCannotOverrideItsOwnExplicitSelection() throws Exception {
        var f=new Fixture(); f.allowGroup(10L); f.allowGroup(20L); f.rootSelection(groups(10L,20L)); f.childSelection(groups(10L));
        f.service.get(1L,"as_child01");
        assertThrows(ResponseStatusException.class,()->f.service.authorize(1L,"as_child01","run_child01",groups(20L),true,1L,null,false));
    }
    @Test void parentNarrowingRefreshesChildVersionAndRejectsOldRun() throws Exception {
        var f=new Fixture(); f.allowGroup(10L); f.rootSelection(groups(10L)); f.childSelection(groups(10L));
        var old=f.service.authorize(1L,"as_child01","run_child01",null,true,1L,null,false);
        f.service.update(1L,"as_root001",new Update(1L,groups()));
        var current=f.service.get(1L,"as_child01"); assertTrue(current.selection().targets().isEmpty()); assertTrue(current.bindingVersion()>old.bindingVersion());
        assertThrows(ResponseStatusException.class,()->f.service.validate(1L,"as_child01","run_child01",old));
        var newer=f.service.authorize(1L,"as_child01","run_child02",null,true,current.bindingVersion(),null,false);
        assertNotEquals(old.scopeKey(),newer.scopeKey());
    }
    @Test void parentNarrowingRejectsResumeEvenWithTheNewBindingVersion() throws Exception {
        var f=new Fixture(); f.allowGroup(10L); f.rootSelection(groups(10L)); f.childSelection(groups(10L));
        f.service.authorize(1L,"as_child01","run_child01",null,true,1L,null,false);
        f.service.update(1L,"as_root001",new Update(1L,groups())); var current=f.service.get(1L,"as_child01");
        assertThrows(ResponseStatusException.class,()->f.service.authorize(1L,"as_child01","run_child01",null,true,current.bindingVersion(),null,true));
    }
    @Test void parentGenerationRevocationInvalidatesAChildGrant() throws Exception {
        var f=new Fixture(); f.allowGroup(10L); f.rootSelection(groups(10L)); f.childSelection(groups(10L));
        var old=f.service.authorize(1L,"as_child01","run_child01",null,true,1L,null,false);
        f.service.invalidate(1L,"as_root001",false);
        assertThrows(ResponseStatusException.class,()->f.service.validate(1L,"as_child01","run_child01",old));
    }
    @Test void parentExpansionDoesNotImplicitlyAddChildResources() throws Exception {
        var f=new Fixture(); f.allowGroup(10L); f.allowGroup(20L); f.rootSelection(groups(10L)); f.childSelection(groups(10L)); f.service.get(1L,"as_child01");
        f.service.update(1L,"as_root001",new Update(1L,groups(10L,20L)));
        assertEquals(groups(10L),f.service.get(1L,"as_child01").selection());
    }
    @Test void aFutureDirectChatDoesNotGrowTheInitialChildCeiling() throws Exception {
        var f=new Fixture(); f.allowContact(2L,null); var selection=new Selection(List.of(new Target("contact",2L)),TimeRange.unbounded());
        f.rootSelection(selection); f.childSelection(selection); f.service.get(1L,"as_child01");
        f.allowContact(2L,20L);
        var scope=f.service.authorize(1L,"as_child01","run_child01",null,true,1L,null,false);
        assertTrue(scope.chatIds().isEmpty()); assertEquals(List.of(2L),scope.contactUserIds());
    }
    @Test void explicitChildUpdateCanAddANewChatOnlyWithinTheCurrentParentCap() throws Exception {
        var f=new Fixture(); f.allowContact(2L,null); var selection=new Selection(List.of(new Target("contact",2L)),TimeRange.unbounded());
        f.rootSelection(selection); f.childSelection(selection); f.service.get(1L,"as_child01"); f.allowContact(2L,20L);
        var current=f.service.update(1L,"as_child01",new Update(1L,selection));
        var scope=f.service.authorize(1L,"as_child01","run_child01",null,true,current.bindingVersion(),null,false);
        assertEquals(List.of(20L),scope.chatIds());
    }
    @Test void staleExistsResultCannotReplaceCurrentMembershipAuthority() throws Exception {
        var f=new Fixture(); f.allowGroup(10L); f.rootSelection(groups(10L)); f.childSelection(groups(10L)); f.service.get(1L,"as_child01");
        when(f.members.findByChatIdAndUserId(10L,1L)).thenReturn(Optional.empty()); // exists() deliberately remains true.
        assertTrue(f.service.get(1L,"as_child01").selection().targets().isEmpty());
    }
    @Test void staleManagedBindingIsRefreshedBeforeCheckingTombstone() throws Exception {
        var f=new Fixture(); doAnswer(i->{f.root.tombstone=true; return null;}).when(f.entityManager).refresh(same(f.root),eq(LockModeType.PESSIMISTIC_WRITE));
        assertThrows(ResponseStatusException.class,()->f.service.get(1L,"as_child01"));
    }
    @Test void crossAccountScopeCannotUseAnOwnedAncestor() throws Exception {
        var f=new Fixture(); assertThrows(ResponseStatusException.class,()->f.service.get(2L,"as_child01"));
    }
    @Test void roleKbAndChatArgumentsCannotImplicitlyAuthorizeMcpWithoutResources() throws Exception {
        var f=new Fixture(); var scope=f.service.authorize(1L,"as_child01","run_child01",null,true,1L,null,false);
        var guard=new AgentScopeToolGuard(f.service,mock(MessageRepository.class));
        assertThrows(ResponseStatusException.class,()->guard.authorize(1L,"as_child01","run_child01",scope,"mcp.invoke",Map.of("roleProfileId",3L,"kbId",4L,"chat_id",5L)));
    }
    @Test void hierarchyDoesNotAddParentOrOriginToTheRunScopeDto() throws Exception {
        var f=new Fixture(); var scope=f.service.authorize(1L,"as_child01","run_child01",null,true,1L,null,false); var json=f.json.valueToTree(scope);
        assertFalse(json.has("parentSessionId")); assertFalse(json.has("originRunId"));
    }
    @Test void oldSixArgumentConstructorIsRetainedAndMissingAuthorityFailsClosed() {
        var service=new AgentScopeService(mock(AgentScopeBindingRepository.class),mock(AgentScopeGrantRepository.class),mock(ChatMemberRepository.class),mock(ChatRepository.class),mock(ContactRepository.class),new ObjectMapper());
        assertThrows(ResponseStatusException.class,()->service.get(1L,"as_root001"));
    }
    static Selection groups(Long... ids) { return new Selection(Arrays.stream(ids).map(id->new Target("group",id)).toList(),TimeRange.unbounded()); }
    static class Fixture {
        final AgentSessionRepository sessions=mock(AgentSessionRepository.class,CALLS_REAL_METHODS);
        final AgentScopeBindingRepository bindings=mock(AgentScopeBindingRepository.class);
        final AgentScopeGrantRepository grants=mock(AgentScopeGrantRepository.class);
        final ChatMemberRepository members=mock(ChatMemberRepository.class);
        final ChatRepository chats=mock(ChatRepository.class);
        final ContactRepository contacts=mock(ContactRepository.class);
        final EntityManager entityManager=mock(EntityManager.class);
        final ObjectMapper json=new ObjectMapper().findAndRegisterModules();
        final AgentScopeService service=new AgentScopeService(bindings,grants,members,chats,contacts,json);
        final Map<String,AgentScopeBinding> bound=new HashMap<>();
        final Map<String,AgentScopeGrant> receipts=new HashMap<>();
        final AgentScopeBinding root;
        final AgentScopeBinding child;
        Fixture() throws Exception {
            ReflectionTestUtils.setField(service,"sessions",sessions); ReflectionTestUtils.setField(service,"hierarchyEntityManager",entityManager);
            AgentSessionHierarchyTest.link(sessions,"as_root001",1L,null); AgentSessionHierarchyTest.link(sessions,"as_child01",1L,"as_root001");
            when(sessions.lockChildrenByParentSessionId(anyString())).thenReturn(List.of());
            root=binding("as_root001"); child=binding("as_child01"); bound.put(root.sessionId,root); bound.put(child.sessionId,child);
            when(bindings.existsById(anyString())).thenAnswer(i->bound.containsKey(i.getArgument(0)));
            when(bindings.lockBySessionId(anyString())).thenAnswer(i->Optional.ofNullable(bound.get(i.getArgument(0))));
            when(bindings.saveAndFlush(any(AgentScopeBinding.class))).thenAnswer(i->{AgentScopeBinding b=i.getArgument(0); bound.put(b.sessionId,b); return b;});
            when(grants.findById(anyString())).thenAnswer(i->Optional.ofNullable(receipts.get(i.getArgument(0))));
            when(grants.findBySessionId(anyString())).thenAnswer(i->receipts.values().stream().filter(g->g.sessionId.equals(i.getArgument(0))).toList());
            when(grants.findBySessionIdAndRunId(anyString(),anyString())).thenAnswer(i->receipts.values().stream().filter(g->g.sessionId.equals(i.getArgument(0))&&g.runId.equals(i.getArgument(1))).toList());
            when(grants.saveAndFlush(any(AgentScopeGrant.class))).thenAnswer(i->{AgentScopeGrant g=i.getArgument(0); receipts.put(g.grantId,g); return g;});
        }
        AgentScopeBinding binding(String id) throws Exception {
            var b=new AgentScopeBinding(); b.sessionId=id; b.actorUserId=1L; b.bindingVersion=1; b.sessionGeneration=1;
            b.selectionJson=json.writeValueAsString(groups()); return b;
        }
        void rootSelection(Selection selected) throws Exception { root.selectionJson=json.writeValueAsString(selected); }
        void childSelection(Selection selected) throws Exception { child.selectionJson=json.writeValueAsString(selected); }
        void allowGroup(Long id) {
            var chat=mock(Chat.class); when(chat.getId()).thenReturn(id); when(chat.getType()).thenReturn(Chat.ChatType.group);
            var member=mock(ChatMember.class); when(member.getChatId()).thenReturn(id); when(member.getUserId()).thenReturn(1L);
            when(chats.findById(id)).thenReturn(Optional.of(chat)); when(members.existsByChatIdAndUserId(id,1L)).thenReturn(true);
            when(members.findByChatIdAndUserId(id,1L)).thenReturn(Optional.of(member));
        }
        void allowContact(Long user,Long directChat) {
            var contact=mock(Contact.class); when(contact.getUserId()).thenReturn(1L); when(contact.getContactUserId()).thenReturn(user);
            when(contacts.existsByUserIdAndContactUserId(1L,user)).thenReturn(true); when(contacts.findByUserIdAndContactUserId(1L,user)).thenReturn(Optional.of(contact));
            if(directChat==null) when(chats.findDirectChatBetweenUsers(1L,user)).thenReturn(Optional.empty());
            else { allowGroup(directChat); when(chats.findDirectChatBetweenUsers(1L,user)).thenReturn(chats.findById(directChat)); }
        }
    }
}
