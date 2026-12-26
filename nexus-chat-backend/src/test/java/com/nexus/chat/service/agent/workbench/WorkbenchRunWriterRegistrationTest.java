package com.nexus.chat.service.agent.workbench;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.nexus.chat.dto.agent.AgentSessionAndChatDtos;
import com.nexus.chat.dto.agent.WorkbenchDtos;
import com.nexus.chat.exception.agent.AgentErrorCode;
import com.nexus.chat.exception.agent.AgentException;
import com.nexus.chat.model.agent.AgentRunRecord;
import com.nexus.chat.model.agent.AgentSession;
import com.nexus.chat.repository.agent.AgentRunRecordRepository;
import com.nexus.chat.repository.agent.AgentSessionRepository;
import com.nexus.chat.service.agent.AgentRunService;
import com.nexus.chat.service.agent.scope.AgentScopeService;
import com.nexus.chat.service.agent.scope.ScopeDtos;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class WorkbenchRunWriterRegistrationTest {
    private static final Long ACTOR=7L;
    private static final String SESSION="fake_session",RUN="fake_run",TRACE="fake_trace",OTHER_RUN="other_run",OLD_GENERATION="fake_existing_generation";
    private final ObjectMapper json=new ObjectMapper().findAndRegisterModules();
    private final AgentRunRecordRepository fakeRuns=mock(AgentRunRecordRepository.class);
    private final AgentSessionRepository fakeSessions=mock(AgentSessionRepository.class);
    private final AgentScopeService fakeScopes=mock(AgentScopeService.class);
    private final WorkbenchBootstrapService fakeBootstrap=mock(WorkbenchBootstrapService.class);
    private final WorkbenchRegisteredRunStoreRouteResolver fakeRegistry=mock(WorkbenchRegisteredRunStoreRouteResolver.class);
    private final WorkbenchRegisteredRunStoreRouteResolver.Registration fakeReceipt=mock(WorkbenchRegisteredRunStoreRouteResolver.Registration.class);
    private final Map<String,String> fakeWriters=new ConcurrentHashMap<>();
    private final Map<String,Map<String,Object>> fakePending=new ConcurrentHashMap<>();
    private final Map<String,Object> oldBuffer=new LinkedHashMap<>(Map.of("answer","fake retained buffer"));
    private final AtomicReference<AgentRunRecord> saved=new AtomicReference<>();
    private AgentRunService service;
    private AgentSessionAndChatDtos.SessionChatRequest request;

    @BeforeEach void setup(){
        service=new AgentRunService(json,fakeRuns,fakeSessions);
        ReflectionTestUtils.setField(service,"scopes",fakeScopes);
        ReflectionTestUtils.setField(service,"workbenchBootstrap",fakeBootstrap);
        ReflectionTestUtils.setField(service,"workbenchRegisteredRoutes",fakeRegistry);
        ReflectionTestUtils.setField(service,"writers",fakeWriters);ReflectionTestUtils.setField(service,"pending",fakePending);
        when(fakeSessions.findBySessionIdAndUserId(SESSION,ACTOR)).thenReturn(Optional.of(mock(AgentSession.class)));
        when(fakeRuns.saveAndFlush(any(AgentRunRecord.class))).thenAnswer(invocation->{
            AgentRunRecord record=invocation.getArgument(0);saved.set(record);return record;
        });
        when(fakeRuns.findByUserIdAndSessionIdAndRunId(ACTOR,SESSION,RUN)).thenAnswer(invocation->Optional.ofNullable(saved.get()));
        when(fakeScopes.validate(anyLong(),anyString(),anyString(),any(ScopeDtos.AuthorizedScope.class)))
                .thenAnswer(invocation->invocation.getArgument(3));
        var range=new ScopeDtos.TimeRange(null,null,"UTC");
        var scope=new ScopeDtos.AuthorizedScope(1,"fake_grant",ACTOR,SESSION,RUN,1,1,1,List.of(101L),List.of(),range,
                AgentScopeService.key(ACTOR,SESSION,1,List.of(101L),List.of(),range));
        request=new AgentSessionAndChatDtos.SessionChatRequest();request.setInput("fake test input");request.setAuthorizedScope(scope);
        when(fakeRegistry.register(ACTOR,SESSION,RUN,TRACE,scope)).thenReturn(fakeReceipt);
        when(fakeBootstrap.atomic(any())).thenAnswer(invocation->{Supplier<?> action=invocation.getArgument(0);return action.get();});
        var parsed=mock(WorkbenchDtos.ParsedChatRequest.class);when(parsed.request()).thenReturn(request);when(parsed.workbench()).thenReturn(request.getWorkbench());
        var context=mock(WorkbenchDtos.AcceptedContext.class);when(context.actorUserId()).thenReturn(ACTOR.longValue());
        when(context.sessionId()).thenReturn(SESSION);when(context.runId()).thenReturn(RUN);when(context.invokeTraceId()).thenReturn(TRACE);
        when(context.validatedRequest()).thenReturn(parsed);
        var accepted=new WorkbenchBootstrapService.Accepted(json.createObjectNode(),json.createObjectNode(),json.createObjectNode(),context);
        when(fakeBootstrap.captureAcceptedRun(ACTOR,SESSION,RUN,TRACE,request)).thenReturn(accepted);
    }

    private String invoke(){return service.beginWorkbenchWriter(ACTOR,SESSION,RUN,request,TRACE);}

    private void keepOtherOwner(){fakeWriters.put(OTHER_RUN,OLD_GENERATION);fakePending.put(OTHER_RUN,oldBuffer);}

    private void assertOnlyNewOwnerCleared(){
        assertFalse(fakeWriters.containsKey(RUN));assertFalse(fakePending.containsKey(RUN));
        assertEquals(OLD_GENERATION,fakeWriters.get(OTHER_RUN));assertSame(oldBuffer,fakePending.get(OTHER_RUN));
        verify(fakeRegistry).discard(fakeReceipt);verify(fakeRegistry,never()).complete(any());
    }

    @Test void existing_run_rejection_keeps_existing_generation_and_buffer(){
        fakeWriters.put(RUN,OLD_GENERATION);fakePending.put(RUN,oldBuffer);when(fakeRuns.existsByRunId(RUN)).thenReturn(true);
        var failure=assertThrows(AgentException.class,this::invoke);assertEquals(AgentErrorCode.AGENT_PARAM_40001,failure.getCode());
        assertEquals(OLD_GENERATION,fakeWriters.get(RUN));assertSame(oldBuffer,fakePending.get(RUN));
        verify(fakeRegistry).discard(fakeReceipt);verify(fakeRegistry,never()).complete(any());
        verify(fakeRuns,never()).saveAndFlush(any(AgentRunRecord.class));
    }

    @Test void registration_failure_never_touches_existing_owner_or_starts_transaction(){
        fakeWriters.put(RUN,OLD_GENERATION);fakePending.put(RUN,oldBuffer);var failure=new IllegalStateException("fake registration rejection");
        when(fakeRegistry.register(ACTOR,SESSION,RUN,TRACE,request.getAuthorizedScope())).thenThrow(failure);
        assertSame(failure,assertThrows(IllegalStateException.class,this::invoke));
        assertEquals(OLD_GENERATION,fakeWriters.get(RUN));assertSame(oldBuffer,fakePending.get(RUN));
        verifyNoInteractions(fakeBootstrap);verify(fakeRegistry,never()).discard(any());
        verify(fakeRuns,never()).saveAndFlush(any(AgentRunRecord.class));
    }

    @Test void capture_failure_clears_only_the_generation_actually_created_by_begin(){
        keepOtherOwner();var failure=new IllegalStateException("fake capture rejection");
        when(fakeBootstrap.captureAcceptedRun(ACTOR,SESSION,RUN,TRACE,request)).thenAnswer(invocation->{
            assertNotNull(fakeWriters.get(RUN));assertNotEquals(OLD_GENERATION,fakeWriters.get(RUN));assertNotNull(fakePending.get(RUN));throw failure;
        });
        assertSame(failure,assertThrows(IllegalStateException.class,this::invoke));assertOnlyNewOwnerCleared();
        verify(fakeRuns,times(1)).saveAndFlush(any(AgentRunRecord.class));
    }

    @Test void accepted_payload_flush_failure_clears_only_this_batch(){
        keepOtherOwner();var failure=new IllegalStateException("fake accepted flush failure");var saves=new AtomicInteger();
        when(fakeRuns.saveAndFlush(any(AgentRunRecord.class))).thenAnswer(invocation->{
            if(saves.incrementAndGet()==2){assertNotNull(fakeWriters.get(RUN));assertNotNull(fakePending.get(RUN));throw failure;}
            AgentRunRecord record=invocation.getArgument(0);saved.set(record);return record;
        });
        assertSame(failure,assertThrows(IllegalStateException.class,this::invoke));assertOnlyNewOwnerCleared();assertEquals(2,saves.get());
    }

    @Test void begin_view_failure_after_generation_installation_clears_only_this_batch(){
        keepOtherOwner();var failure=new IllegalStateException("fake view store failure");
        when(fakeRuns.findByUserIdAndSessionIdAndRunId(ACTOR,SESSION,RUN)).thenAnswer(invocation->{
            assertNotNull(fakeWriters.get(RUN));assertNotNull(fakePending.get(RUN));throw failure;
        });
        assertSame(failure,assertThrows(IllegalStateException.class,this::invoke));assertOnlyNewOwnerCleared();
        verify(fakeBootstrap,never()).captureAcceptedRun(anyLong(),anyString(),anyString(),anyString(),any());
    }

    @Test void transaction_failure_after_action_clears_only_this_batch(){
        keepOtherOwner();var failure=new IllegalStateException("fake transaction completion failure");
        when(fakeBootstrap.atomic(any())).thenAnswer(invocation->{Supplier<?> action=invocation.getArgument(0);action.get();throw failure;});
        assertSame(failure,assertThrows(IllegalStateException.class,this::invoke));assertOnlyNewOwnerCleared();
    }

    @Test void a_replacement_generation_and_buffer_are_not_deleted(){
        var replacement=new LinkedHashMap<String,Object>(Map.of("answer","fake replacement owner"));
        var failure=new IllegalStateException("fake capture failure after replacement");
        when(fakeBootstrap.captureAcceptedRun(ACTOR,SESSION,RUN,TRACE,request)).thenAnswer(invocation->{
            assertNotNull(fakeWriters.get(RUN));fakeWriters.put(RUN,OLD_GENERATION);fakePending.put(RUN,replacement);throw failure;
        });
        assertSame(failure,assertThrows(IllegalStateException.class,this::invoke));
        assertEquals(OLD_GENERATION,fakeWriters.get(RUN));assertSame(replacement,fakePending.get(RUN));verify(fakeRegistry).discard(fakeReceipt);
    }

    @Test void equal_contents_do_not_make_a_different_buffer_owned(){
        var replacement=new AtomicReference<Map<String,Object>>();var failure=new IllegalStateException("fake failure with replaced buffer");
        when(fakeBootstrap.captureAcceptedRun(ACTOR,SESSION,RUN,TRACE,request)).thenAnswer(invocation->{
            replacement.set(new LinkedHashMap<>(fakePending.get(RUN)));fakePending.put(RUN,replacement.get());throw failure;
        });
        assertSame(failure,assertThrows(IllegalStateException.class,this::invoke));
        assertFalse(fakeWriters.containsKey(RUN));assertSame(replacement.get(),fakePending.get(RUN));verify(fakeRegistry).discard(fakeReceipt);
    }
}
