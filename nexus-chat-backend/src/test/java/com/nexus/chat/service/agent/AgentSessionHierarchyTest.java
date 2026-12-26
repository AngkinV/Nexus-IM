package com.nexus.chat.service.agent;

import com.nexus.chat.model.agent.AgentSession;
import com.nexus.chat.repository.agent.AgentSessionRepository;
import com.nexus.chat.repository.agent.AgentRunRecordRepository;
import com.nexus.chat.service.agent.memory.AgentMemoryService;
import com.nexus.chat.service.agent.scope.AgentScopeService;
import com.nexus.chat.service.agent.scope.ScopeDtos;
import com.nexus.chat.exception.agent.AgentException;
import org.springframework.test.util.ReflectionTestUtils;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.springframework.web.server.ResponseStatusException;
import java.util.List;
import java.util.Optional;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Isolated source regressions: mock lock ordering is NOT a JPA/database concurrency receipt. */
class AgentSessionHierarchyTest {
    @Test void legacyTwoArgumentConstructorCreatesNullMetadataRoot() {
        var repo=mock(AgentSessionRepository.class);
        when(repo.save(any(AgentSession.class))).thenAnswer(i->i.getArgument(0));
        var service=new AgentSessionService(repo,mock(AgentMemoryService.class));
        var result=service.create(1L," root ");
        assertNull(result.getParentSessionId()); assertNull(result.getOriginRunId());
        assertEquals("root",result.getTitle());
        verify(repo,never()).lockOwnedHierarchy(anyLong(),anyString());
    }
    @Test void listProjectsOwnedChildMetadata() {
        var repo=mock(AgentSessionRepository.class);
        var child=session("as_child01",1L,"as_root001"); child.setOriginRunId("run_origin01");
        when(repo.findByUserIdOrderByUpdatedAtDesc(1L)).thenReturn(List.of(child));
        var result=new AgentSessionService(repo,mock(AgentMemoryService.class)).listForUser(1L).get(0);
        assertEquals("as_root001",result.getParentSessionId()); assertEquals("run_origin01",result.getOriginRunId());
    }
    @Test void hierarchyLocksRootThenLeaf() {
        var repo=mock(AgentSessionRepository.class,CALLS_REAL_METHODS);
        link(repo,"as_root001",1L,null); link(repo,"as_child01",1L,"as_root001");
        assertEquals(2,repo.lockOwnedHierarchy(1L,"as_child01").size());
        InOrder order=inOrder(repo); order.verify(repo).lockBySessionId("as_root001"); order.verify(repo).lockBySessionId("as_child01");
    }
    @Test void missingParentIsRejectedNotPromotedToRoot() {
        var repo=mock(AgentSessionRepository.class,CALLS_REAL_METHODS);
        link(repo,"as_child01",1L,"as_missing1");
        assertThrows(ResponseStatusException.class,()->repo.lockOwnedHierarchy(1L,"as_child01"));
        verify(repo,never()).lockBySessionId(anyString());
    }
    @Test void cycleIsRejectedBeforeTakingLocks() {
        var repo=mock(AgentSessionRepository.class,CALLS_REAL_METHODS);
        link(repo,"as_root001",1L,"as_child01"); link(repo,"as_child01",1L,"as_root001");
        assertThrows(ResponseStatusException.class,()->repo.lockOwnedHierarchy(1L,"as_child01"));
        verify(repo,never()).lockBySessionId(anyString());
    }
    @Test void excessiveDepthIsRejectedWithoutTruncation() {
        var repo=mock(AgentSessionRepository.class,CALLS_REAL_METHODS);
        for(int i=0;i<=9;i++) link(repo,"as_depth"+i,1L,i==0?null:"as_depth"+(i-1));
        assertThrows(ResponseStatusException.class,()->repo.lockOwnedHierarchy(1L,"as_depth9"));
        verify(repo,never()).lockBySessionId(anyString());
    }
    @Test void crossAccountAncestorIsRejected() {
        var repo=mock(AgentSessionRepository.class,CALLS_REAL_METHODS);
        link(repo,"as_root001",2L,null); link(repo,"as_child01",1L,"as_root001");
        var failure=assertThrows(ResponseStatusException.class,()->repo.lockOwnedHierarchy(1L,"as_child01"));
        assertEquals(403,failure.getStatusCode().value());
    }
    @Test void changedRelationshipAfterLockIsRejected() {
        var repo=mock(AgentSessionRepository.class,CALLS_REAL_METHODS);
        link(repo,"as_root001",1L,null); link(repo,"as_child01",1L,"as_root001");
        when(repo.findHierarchyBySessionId("as_child01")).thenReturn(Optional.of(view("as_child01",1L,"as_root001")),Optional.of(view("as_child01",1L,null)));
        assertThrows(ResponseStatusException.class,()->repo.lockOwnedHierarchy(1L,"as_child01"));
    }
    @Test void ownedChildUsesPublicOriginRunAndReturnsMetadata() {
        var f=new Fixture();
        when(f.runs.findByUserIdAndSessionIdAndRunId(1L,"as_root001","run_origin01")).thenReturn(Optional.of(mock(com.nexus.chat.model.agent.AgentRunRecord.class)));
        var child=f.service.create(1L,"child","as_root001","run_origin01");
        assertEquals("as_root001",child.getParentSessionId()); assertEquals("run_origin01",child.getOriginRunId()); assertNotNull(child.getScope());
        verify(f.runs).findByUserIdAndSessionIdAndRunId(1L,"as_root001","run_origin01");
        verify(f.scopes).create(eq(1L),eq(child.getSessionId()),isNull());
    }
    @Test void childrenUseOwnedRepositoryQueryAndProjectMetadata() {
        var f=new Fixture(); var child=session("as_child01",1L,"as_root001"); child.setOriginRunId("run_origin01");
        when(f.repo.findByUserIdAndParentSessionIdOrderByUpdatedAtDesc(1L,"as_root001")).thenReturn(List.of(child));
        var result=f.service.childrenForUser(1L,"as_root001");
        assertEquals("as_child01",result.get(0).getSessionId()); assertEquals("run_origin01",result.get(0).getOriginRunId());
        verify(f.repo).findByUserIdAndParentSessionIdOrderByUpdatedAtDesc(1L,"as_root001");
    }
    @Test void originWithoutParentIsRejectedBeforeRootSave() {
        var f=new Fixture(); assertThrows(AgentException.class,()->f.service.create(1L,"root",null,"run_origin01"));
        verify(f.repo,never()).save(any(AgentSession.class)); verify(f.repo,never()).saveAndFlush(any(AgentSession.class));
    }
    @Test void invalidHierarchyIdsAreRejectedAtTheServiceBoundary() {
        var f=new Fixture();
        for(String id:List.of(""," ","bad@parent","a".repeat(65))) assertThrows(AgentException.class,()->f.service.create(1L,"child",id,null));
        for(String id:List.of(""," ","short","bad@run_id","a".repeat(65))) assertThrows(AgentException.class,()->f.service.create(1L,"child","as_root001",id));
        verify(f.repo,never()).saveAndFlush(any(AgentSession.class));
    }
    @Test void originFromAnotherAccountIsRejected() {
        var f=new Fixture(); when(f.runs.findByUserIdAndSessionIdAndRunId(2L,"as_root001","run_origin01")).thenReturn(Optional.of(mock(com.nexus.chat.model.agent.AgentRunRecord.class)));
        assertThrows(AgentException.class,()->f.service.create(1L,"child","as_root001","run_origin01"));
        verify(f.runs).findByUserIdAndSessionIdAndRunId(1L,"as_root001","run_origin01"); verify(f.repo,never()).saveAndFlush(any(AgentSession.class));
    }
    @Test void originFromAnotherParentIsRejected() {
        var f=new Fixture(); when(f.runs.findByUserIdAndSessionIdAndRunId(1L,"as_other01","run_origin01")).thenReturn(Optional.of(mock(com.nexus.chat.model.agent.AgentRunRecord.class)));
        assertThrows(AgentException.class,()->f.service.create(1L,"child","as_root001","run_origin01"));
        verify(f.repo,never()).saveAndFlush(any(AgentSession.class));
    }
    @Test void childCreationRejectsCrossAccountParent() {
        var f=new Fixture(); assertThrows(ResponseStatusException.class,()->f.service.create(2L,"child","as_root001",null));
        verify(f.repo,never()).saveAndFlush(any(AgentSession.class));
    }
    @Test void missingParentCreationDoesNotPromoteRoot() {
        var f=new Fixture(); when(f.repo.findHierarchyBySessionId("as_root001")).thenReturn(Optional.empty());
        assertThrows(ResponseStatusException.class,()->f.service.create(1L,"child","as_root001",null)); verify(f.repo,never()).saveAndFlush(any(AgentSession.class));
    }
    @Test void closedParentRejectsChildBeforeSave() {
        var f=new Fixture(); when(f.scopes.get(1L,"as_root001")).thenThrow(new ResponseStatusException(org.springframework.http.HttpStatus.FORBIDDEN,"closed parent"));
        assertThrows(ResponseStatusException.class,()->f.service.create(1L,"child","as_root001",null)); verify(f.repo,never()).saveAndFlush(any(AgentSession.class));
    }
    @Test void childCreationRejectsAParentAtMaximumDepth() {
        var f=new Fixture(); for(int i=0;i<=8;i++) link(f.repo,"as_depth"+i,1L,i==0?null:"as_depth"+(i-1));
        assertThrows(ResponseStatusException.class,()->f.service.create(1L,"child","as_depth8",null)); verify(f.repo,never()).saveAndFlush(any(AgentSession.class));
    }
    @Test void nonLeafDeleteRefusesBeforeAnyCleanupOrCascade() {
        var f=new Fixture(); var cleanup=mock(Runnable.class);
        when(f.repo.lockChildrenByParentSessionId("as_root001")).thenReturn(List.of(session("as_child01",1L,"as_root001")));
        assertThrows(ResponseStatusException.class,()->f.service.delete(1L,"as_root001",cleanup));
        verifyNoInteractions(cleanup); verify(f.scopes,never()).invalidateForDelete(anyLong(),anyString()); verify(f.repo,never()).delete(any(AgentSession.class));
    }
    @Test void leafDeleteRevokesThenPerformsExistingCleanupAndDelete() {
        var f=new Fixture(); var cleanup=mock(Runnable.class); f.service.delete(1L,"as_root001",cleanup);
        InOrder order=inOrder(f.scopes,cleanup,f.repo); order.verify(f.scopes).invalidateForDelete(1L,"as_root001"); order.verify(cleanup).run(); order.verify(f.repo).delete(any(AgentSession.class));
    }
    @Test void missingLeafDeleteRetainsIdempotentServiceBehavior() {
        var f=new Fixture(); when(f.repo.findBySessionId("as_missing1")).thenReturn(Optional.empty());
        var cleanup=mock(Runnable.class); f.service.delete(1L,"as_missing1",cleanup); verifyNoInteractions(cleanup);
    }
    @Test void missingNewAuthorityFailsClosedButKeepsTheOldConstructor() {
        var repo=mock(AgentSessionRepository.class); var service=new AgentSessionService(repo,mock(AgentMemoryService.class));
        assertThrows(AgentException.class,()->service.create(1L,"child","as_root001",null)); verify(repo,never()).saveAndFlush(any(AgentSession.class));
    }
    @Test void renameCannotReparentAnOwnedChild() {
        var f=new Fixture(); var child=session("as_child01",1L,"as_root001"); child.setOriginRunId("run_origin01");
        when(f.repo.findBySessionId("as_child01")).thenReturn(Optional.of(child));
        var view=f.service.rename(1L,"as_child01","renamed");
        assertEquals("as_root001",view.getParentSessionId()); assertEquals("run_origin01",view.getOriginRunId());
    }
    @Test void rootHistoryKeepsTheLegacyOwnerOnlyProjection() {
        var repo=mock(AgentSessionRepository.class); var memory=mock(AgentMemoryService.class);
        when(repo.findBySessionId("as_root001")).thenReturn(Optional.of(session("as_root001",1L,null)));
        when(memory.getShortTermMessages(1L,"as_root001")).thenReturn(List.of());
        assertTrue(new AgentSessionService(repo,memory).messagesOf(1L,"as_root001").isEmpty());
    }
    @Test void childHistoryChecksCurrentParentAuthorityBeforeReadingMemory() {
        var f=new Fixture(); AgentSessionHierarchyTest.link(f.repo,"as_child01",1L,"as_root001");
        when(f.repo.findBySessionId("as_child01")).thenReturn(Optional.of(session("as_child01",1L,"as_root001")));
        when(f.scopes.get(1L,"as_child01")).thenThrow(new ResponseStatusException(org.springframework.http.HttpStatus.FORBIDDEN,"closed ancestor"));
        assertThrows(ResponseStatusException.class,()->f.service.messagesOf(1L,"as_child01"));
    }
    @Test void prepareDeleteRefusesNonLeafBeforeRevocation() {
        var f=new Fixture();
        when(f.repo.lockChildrenByParentSessionId("as_root001")).thenReturn(List.of(session("as_child01",1L,"as_root001")));
        var failure=assertThrows(ResponseStatusException.class,()->f.service.prepareDelete(1L,"as_root001"));
        assertEquals(409,failure.getStatusCode().value());
        verify(f.scopes,never()).invalidateForDelete(anyLong(),anyString());
        verify(f.repo,never()).delete(any(AgentSession.class));
    }
    @Test void prepareDeleteCommitsTheAuthorityGateBeforeCallerCleanup() {
        var f=new Fixture();
        f.service.prepareDelete(1L,"as_root001");
        f.service.prepareDelete(1L,"as_root001"); // Cleanup retries repeat the committed tombstone gate idempotently.
        verify(f.scopes,times(2)).invalidateForDelete(1L,"as_root001");
        verify(f.repo,never()).delete(any(AgentSession.class));
        // Production Controller invokes cleanup only after this proxied transaction returns.
        when(f.scopes.get(1L,"as_root001")).thenThrow(new ResponseStatusException(org.springframework.http.HttpStatus.FORBIDDEN,"tombstone"));
        assertThrows(ResponseStatusException.class,()->f.service.create(1L,"late child","as_root001",null));
        verify(f.repo,never()).saveAndFlush(any(AgentSession.class));
    }
    static class Fixture {
        final AgentSessionRepository repo=mock(AgentSessionRepository.class,CALLS_REAL_METHODS);
        final AgentScopeService scopes=mock(AgentScopeService.class);
        final AgentRunRecordRepository runs=mock(AgentRunRecordRepository.class);
        final AgentSessionService service=new AgentSessionService(repo,mock(AgentMemoryService.class));
        Fixture() {
            link(repo,"as_root001",1L,null); when(repo.findBySessionId("as_root001")).thenReturn(Optional.of(session("as_root001",1L,null)));
            when(repo.lockChildrenByParentSessionId(anyString())).thenReturn(List.of());
            when(repo.save(any(AgentSession.class))).thenAnswer(i->i.getArgument(0)); when(repo.saveAndFlush(any(AgentSession.class))).thenAnswer(i->i.getArgument(0));
            var binding=new ScopeDtos.Binding(1,1,new ScopeDtos.Selection(List.of(),ScopeDtos.TimeRange.unbounded()));
            when(scopes.get(1L,"as_root001")).thenReturn(binding);
            when(scopes.create(eq(1L),anyString(),nullable(ScopeDtos.Selection.class))).thenReturn(binding);
            ReflectionTestUtils.setField(service,"hierarchyScopes",scopes); ReflectionTestUtils.setField(service,"hierarchyRuns",runs);
        }
    }
    static AgentSession session(String id,Long owner,String parent) {
        var s=new AgentSession(); s.setSessionId(id); s.setUserId(owner); s.setParentSessionId(parent); return s;
    }
    static AgentSessionRepository.HierarchyView view(String id,Long owner,String parent) {
        var v=mock(AgentSessionRepository.HierarchyView.class);
        when(v.getSessionId()).thenReturn(id); when(v.getUserId()).thenReturn(owner); when(v.getParentSessionId()).thenReturn(parent); return v;
    }
    static void link(AgentSessionRepository repo,String id,Long owner,String parent) {
        when(repo.findHierarchyBySessionId(id)).thenReturn(Optional.of(view(id,owner,parent)));
        when(repo.lockBySessionId(id)).thenReturn(Optional.of(session(id,owner,parent)));
    }
}
