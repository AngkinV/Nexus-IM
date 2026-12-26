package com.nexus.chat.service.agent.workbench;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.nexus.chat.exception.agent.AgentException;
import com.nexus.chat.repository.agent.WorkbenchStateRepository;
import com.nexus.chat.service.agent.scope.AgentScopeService;
import com.nexus.chat.service.agent.scope.ScopeDtos;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.mock.http.client.MockClientHttpRequest;
import org.springframework.mock.http.client.MockClientHttpResponse;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.client.ExpectedCount;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.client.RestClient;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.*;

class WorkbenchRegisteredRunStoreRouteResolverTest {
    private static final String FAKE_TOKEN="registry-test-only-token";
    private static final String FAKE_SECRET="registry-test-only-secret";
    private static final String FAKE_BASE="http://fake.invalid";
    private static final String PATH="/v1/agent/workbench/run-store/register";
    private enum Vector { NONE, RAW, AUDIENCE, STATUS, PATH, NONCE, TIME, ACCOUNT, TRACE, BODY_NONCE, ACTOR_BINDING, SCOPE, STORE, STRICT_INT, EXPIRY, EXTRA }
    private ObjectMapper json;
    private WorkbenchStateRepository fakeDb;
    private AgentScopeService fakeScopes;
    private WorkbenchCrypto crypto;
    private WorkbenchLedgerRpc rpc;
    private WorkbenchRegisteredRunStoreRouteResolver registry;
    private MockRestServiceServer fakeHttp;
    private RestClient fakeClient;
    private ScopeDtos.AuthorizedScope fakeScope;
    private AtomicLong clock;

    @BeforeEach void setup(){
        json=new ObjectMapper().findAndRegisterModules();clock=new AtomicLong(System.currentTimeMillis());
        fakeDb=mock(WorkbenchStateRepository.class);fakeScopes=mock(AgentScopeService.class);
        when(fakeDb.mapper()).thenReturn(json);when(fakeDb.now()).thenAnswer(invocation->clock.get());
        when(fakeDb.encode(any(ObjectNode.class))).thenAnswer(invocation->json.writeValueAsString(invocation.getArgument(0)));
        when(fakeScopes.validate(anyLong(),anyString(),anyString(),any(ScopeDtos.AuthorizedScope.class)))
                .thenAnswer(invocation->invocation.getArgument(3));
        crypto=new WorkbenchCrypto(FAKE_TOKEN,FAKE_SECRET,fakeDb,mock(PlatformTransactionManager.class));
        rpc=new WorkbenchLedgerRpc(fakeDb,crypto,FAKE_BASE,FAKE_TOKEN);
        var builder=RestClient.builder().baseUrl(FAKE_BASE);fakeHttp=MockRestServiceServer.bindTo(builder).build();
        fakeClient=builder.build();ReflectionTestUtils.setField(rpc,"http",fakeClient);
        registry=new WorkbenchRegisteredRunStoreRouteResolver(fakeDb,fakeScopes,rpc);
        var range=new ScopeDtos.TimeRange(null,null,"UTC");
        fakeScope=new ScopeDtos.AuthorizedScope(1,"fake_grant",7L,"fake_session","fake_run",1,1,1,
                List.of(101L),List.of(),range,AgentScopeService.key(7L,"fake_session",1,List.of(101L),List.of(),range));
    }

    private ObjectNode request(){
        ObjectNode body=json.createObjectNode();body.put("actorUserId",7);body.put("sessionId","fake_session");
        body.put("runId","fake_run");body.put("traceId","fake_trace");body.set("scope",json.valueToTree(fakeScope));return body;
    }

    private WorkbenchRegisteredRunStoreRouteResolver.Registration register(){
        return registry.register(7,"fake_session","fake_run","fake_trace",fakeScope);
    }

    private void expect(int count,Vector vector){
        fakeHttp.expect(ExpectedCount.times(count),requestTo(FAKE_BASE+PATH)).andExpect(method(HttpMethod.POST))
                .andRespond(request->fakeResponse((MockClientHttpRequest)request,vector));
    }

    private MockClientHttpResponse fakeResponse(MockClientHttpRequest request,Vector vector)throws IOException{
        byte[] requestRaw=request.getBodyAsBytes();var headers=request.getHeaders();
        assertEquals("Bearer "+FAKE_TOKEN,headers.getFirst("Authorization"));
        assertEquals("nexus-chat-backend",headers.getFirst("X-Internal-Service"));
        assertEquals("workbench-ledger",headers.getFirst("X-Internal-Audience"));
        String requestNonce=headers.getFirst("X-Internal-Nonce");
        String wb2=String.join("\n","WB2","POST",PATH,headers.getFirst("X-Internal-Timestamp"),requestNonce,
                WorkbenchCrypto.sha("workbench-ledger"),"7","fake_trace",CanonicalJsonV3.sha256(requestRaw))+"\n";
        assertEquals(crypto.hmac(wb2.getBytes(StandardCharsets.UTF_8)),headers.getFirst("X-Internal-Signature"));
        var inbound=json.readTree(requestRaw);ObjectNode body=json.createObjectNode();
        body.put("registrationVersion",1);body.put("issuer","nexus-agent-backend");body.put("registrationId","3".repeat(32));
        body.put("actorUserId",7);body.put("sessionId","fake_session");body.put("runId","fake_run");body.put("invokeTraceId","fake_trace");
        body.put("scopeBindingHash",CanonicalJsonV3.hash(inbound.path("scope")));
        body.put("registeredAt",clock.get());body.put("expiresAt",clock.get()+120000);
        ObjectNode identity=json.createObjectNode();identity.put("identityVersion",1);identity.put("issuer","nexus-agent-backend");identity.put("storeId","1".repeat(32));
        body.set("storeIdentity",identity);body.put("ledgerOwnerId","2".repeat(32));body.put("requestNonce",requestNonce);
        switch(vector){
            case BODY_NONCE->body.put("requestNonce","fake_other_body_nonce");
            case ACTOR_BINDING->body.put("actorUserId",8);
            case SCOPE->body.put("scopeBindingHash","f".repeat(64));
            case STORE->identity.put("storeId","fake/path");
            case STRICT_INT->body.put("actorUserId",7.0);
            case EXPIRY->{body.put("registeredAt",clock.get()-120000);body.put("expiresAt",clock.get()-1);}
            case EXTRA->body.put("attemptId","fake future attempt");
            default->{}
        }
        byte[] raw=json.writeValueAsBytes(body);String timestamp=Long.toString(vector==Vector.TIME?clock.get()-300001:clock.get());
        String responseNonce="fake_response_nonce_000001",audience="workbench-run-store-route";
        String wbsr1=String.join("\n","WBSR1","200",vector==Vector.PATH?PATH+"/other":PATH,
                vector==Vector.NONCE?"fake_other_request_nonce":requestNonce,CanonicalJsonV3.sha256(requestRaw),timestamp,responseNonce,
                WorkbenchCrypto.sha(audience),vector==Vector.ACCOUNT?"8":"7",vector==Vector.TRACE?"other_trace":"fake_trace",
                CanonicalJsonV3.sha256(raw))+"\n";
        String signature=crypto.hmac(wbsr1.getBytes(StandardCharsets.UTF_8));
        if(vector==Vector.RAW){raw=Arrays.copyOf(raw,raw.length+1);raw[raw.length-1]=32;}
        var response=new MockClientHttpResponse(raw,vector==Vector.STATUS?HttpStatus.CREATED:HttpStatus.OK);
        response.getHeaders().set("X-Workbench-Metadata-Timestamp",timestamp);response.getHeaders().set("X-Workbench-Metadata-Nonce",responseNonce);
        response.getHeaders().set("X-Workbench-Metadata-Audience",vector==Vector.AUDIENCE?"workbench-summary-results":audience);
        response.getHeaders().set("X-Workbench-Metadata-Signature",signature);return response;
    }

    @Test void authenticated_fake_store_route_is_consumed_without_rpc_in_transaction(){
        expect(1,Vector.NONE);var registration=register();fakeHttp.verify();
        TransactionSynchronizationManager.setActualTransactionActive(true);
        try{
            var route=registry.requireRegistered(7,"fake_session","fake_run","fake_trace");
            assertEquals("2".repeat(32),route.ledgerOwnerId());assertEquals("1".repeat(32),route.storeIdentity().path("storeId").asText());
            route.storeIdentity().put("storeId","mutated test copy");
            assertEquals("1".repeat(32),registry.requireRegistered(7,"fake_session","fake_run","fake_trace").storeIdentity().path("storeId").asText());
        }finally{TransactionSynchronizationManager.setActualTransactionActive(false);}
        registry.complete(registration);fakeHttp.verify();
    }

    @Test void failure_cleanup_cannot_delete_other_pending_or_accepted_registration(){
        expect(3,Vector.NONE);var first=register();var second=register();registry.discard(first);
        assertNotNull(registry.requireRegistered(7,"fake_session","fake_run","fake_trace"));registry.complete(second);
        var third=register();registry.discard(third);
        assertNotNull(registry.requireRegistered(7,"fake_session","fake_run","fake_trace"));fakeHttp.verify();
    }

    @Test void raw_response_audience_status_path_nonce_time_account_and_trace_tampering_rejects(){
        for(Vector vector:List.of(Vector.RAW,Vector.AUDIENCE,Vector.STATUS,Vector.PATH,Vector.NONCE,Vector.TIME,Vector.ACCOUNT,Vector.TRACE,Vector.BODY_NONCE)){
            expect(1,vector);var rejected=assertThrows(WorkbenchException.class,this::register,vector.name());
            assertEquals("internal_signature_invalid",rejected.reason(),vector.name());fakeHttp.verify();fakeHttp.reset();
        }
    }

    @Test void authenticated_invalid_store_or_scope_cannot_enter_registry(){
        for(Vector vector:List.of(Vector.ACTOR_BINDING,Vector.SCOPE,Vector.STORE,Vector.STRICT_INT,Vector.EXPIRY,Vector.EXTRA)){
            expect(1,vector);var rejected=assertThrows(WorkbenchException.class,this::register,vector.name());
            String reason=switch(vector){case ACTOR_BINDING->"internal_identity_mismatch";case SCOPE->"input_scope_denied";case EXPIRY->"caller_context_expired";default->"summary_result_invalid";};
            assertEquals(reason,rejected.reason(),vector.name());fakeHttp.verify();fakeHttp.reset();
            assertEquals("caller_not_ready",assertThrows(WorkbenchException.class,
                    ()->registry.requireRegistered(7,"fake_session","fake_run","fake_trace")).reason());
        }
    }

    @Test void unregistered_foreign_and_expired_invokes_reject_without_new_rpc(){
        assertEquals("caller_not_ready",assertThrows(WorkbenchException.class,
                ()->registry.requireRegistered(7,"fake_session","fake_run","fake_trace")).reason());
        expect(1,Vector.NONE);register();
        assertEquals("internal_identity_mismatch",assertThrows(WorkbenchException.class,
                ()->registry.requireRegistered(7,"fake_session","fake_run","other_trace")).reason());
        assertEquals("caller_not_ready",assertThrows(WorkbenchException.class,
                ()->registry.requireRegistered(8,"fake_session","fake_run","fake_trace")).reason());
        clock.addAndGet(120001);assertEquals("caller_context_expired",assertThrows(WorkbenchException.class,
                ()->registry.requireRegistered(7,"fake_session","fake_run","fake_trace")).reason());fakeHttp.verify();
    }

    @Test void registration_cannot_rpc_inside_owner_transaction(){
        TransactionSynchronizationManager.setActualTransactionActive(true);
        try{assertThrows(IllegalStateException.class,this::register);}
        finally{TransactionSynchronizationManager.setActualTransactionActive(false);}
        verifyNoInteractions(fakeScopes);fakeHttp.verify();
    }

    @Test void missing_shared_token_and_query_path_fail_closed_without_model_key(){
        var unconfigured=new WorkbenchLedgerRpc(fakeDb,crypto,FAKE_BASE,"");
        assertEquals("internal_trust_unavailable",assertThrows(WorkbenchException.class,
                ()->unconfigured.metadata(PATH,request())).reason());
        assertEquals("internal_identity_mismatch",assertThrows(WorkbenchException.class,
                ()->rpc.metadata(PATH+"?scope=other",request())).reason());fakeHttp.verify();
    }

    private long requestHeaderBytes(MockClientHttpRequest request){
        long bytes=0;
        for(var entry:request.getHeaders().entrySet())for(String value:entry.getValue())
            bytes+=entry.getKey().getBytes(StandardCharsets.UTF_8).length+value.getBytes(StandardCharsets.UTF_8).length+4;
        return bytes;
    }

    private MockClientHttpResponse fakeBoundaryMetadata(MockClientHttpRequest request,String token)throws IOException{
        assertEquals("Bearer "+token,request.getHeaders().getFirst("Authorization"));assertEquals(32768,requestHeaderBytes(request));
        byte[] requestRaw=request.getBodyAsBytes();String requestNonce=request.getHeaders().getFirst("X-Internal-Nonce");
        byte[] raw=json.writeValueAsBytes(json.createObjectNode().put("requestNonce",requestNonce));
        String timestamp=Long.toString(clock.get()),nonce="fake_boundary_response_01",audience="workbench-run-store-route";
        String signed=String.join("\n","WBSR1","200",PATH,requestNonce,CanonicalJsonV3.sha256(requestRaw),timestamp,nonce,
                WorkbenchCrypto.sha(audience),request.getHeaders().getFirst("X-Actor-User-Id"),request.getHeaders().getFirst("X-Trace-Id"),
                CanonicalJsonV3.sha256(raw))+"\n";
        var response=new MockClientHttpResponse(raw,HttpStatus.OK);
        response.getHeaders().set("X-Workbench-Metadata-Timestamp",timestamp);response.getHeaders().set("X-Workbench-Metadata-Nonce",nonce);
        response.getHeaders().set("X-Workbench-Metadata-Audience",audience);
        response.getHeaders().set("X-Workbench-Metadata-Signature",crypto.hmac(signed.getBytes(StandardCharsets.UTF_8)));return response;
    }

    @Test void explicit_request_headers_at_limit_send_fake_http_and_one_extra_byte_never_sends(){
        var baselineBytes=new AtomicLong();
        fakeHttp.expect(ExpectedCount.once(),requestTo(FAKE_BASE+PATH)).andExpect(method(HttpMethod.POST)).andRespond(request->{
            var incoming=(MockClientHttpRequest)request;baselineBytes.set(requestHeaderBytes(incoming));return fakeResponse(incoming,Vector.NONE);
        });
        rpc.metadata(PATH,request());assertTrue(baselineBytes.get()<32768);fakeHttp.verify();fakeHttp.reset();
        String boundaryToken=FAKE_TOKEN+"x".repeat((int)(32768-baselineBytes.get()));
        var boundary=new WorkbenchLedgerRpc(fakeDb,crypto,FAKE_BASE,boundaryToken);ReflectionTestUtils.setField(boundary,"http",fakeClient);
        fakeHttp.expect(ExpectedCount.once(),requestTo(FAKE_BASE+PATH)).andExpect(method(HttpMethod.POST))
                .andRespond(request->fakeBoundaryMetadata((MockClientHttpRequest)request,boundaryToken));
        assertNotNull(boundary.metadata(PATH,request()));fakeHttp.verify();fakeHttp.reset();
        var oversized=new WorkbenchLedgerRpc(fakeDb,crypto,FAKE_BASE,boundaryToken+"x");ReflectionTestUtils.setField(oversized,"http",fakeClient);
        assertEquals("body_too_large",assertThrows(WorkbenchException.class,()->oversized.metadata(PATH,request())).reason());fakeHttp.verify();
    }

    @Test void request_header_limit_counts_utf8_bytes_not_characters_without_sending(){
        var oversized=new WorkbenchLedgerRpc(fakeDb,crypto,FAKE_BASE,"é".repeat(16384));ReflectionTestUtils.setField(oversized,"http",fakeClient);
        assertEquals("body_too_large",assertThrows(WorkbenchException.class,()->oversized.metadata(PATH,request())).reason());fakeHttp.verify();
    }
}
