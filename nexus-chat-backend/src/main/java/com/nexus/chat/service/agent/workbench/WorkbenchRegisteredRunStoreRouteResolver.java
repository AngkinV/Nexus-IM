package com.nexus.chat.service.agent.workbench;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.nexus.chat.repository.agent.WorkbenchStateRepository;
import com.nexus.chat.service.agent.scope.AgentScopeService;
import com.nexus.chat.service.agent.scope.ScopeDtos.AuthorizedScope;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

@Service
public final class WorkbenchRegisteredRunStoreRouteResolver implements WorkbenchRuntimePorts.AcceptedLedgerRouteResolver {
    private record InvokeKey(long actorUserId,String sessionId,String runId) {}
    private record StoreIdentity(int identityVersion,String issuer,String storeId) {}
    private record RegisteredRoute(InvokeKey key,String invokeTraceId,String scopeBindingHash,
            String registrationId,long registeredAt,long expiresAt,String ledgerOwnerId,StoreIdentity storeIdentity) {}
    private static final class RegistrySlot {
        private final RegisteredRoute route;
        private final Set<Registration> pending=new HashSet<>();
        private boolean accepted;
        private RegistrySlot(RegisteredRoute route){this.route=route;}
    }
    public static final class Registration {
        private final RegistrySlot slot;
        private Registration(RegistrySlot slot){this.slot=slot;}
    }
    private final WorkbenchStateRepository db;
    private final AgentScopeService scopes;
    private final WorkbenchLedgerRpc rpc;
    private final Map<InvokeKey,RegistrySlot> registry=new HashMap<>();
    private int pendingCount;

    public WorkbenchRegisteredRunStoreRouteResolver(WorkbenchStateRepository db,AgentScopeService scopes,WorkbenchLedgerRpc rpc){
        this.db=db;this.scopes=scopes;this.rpc=rpc;
    }

    public Registration register(long actor,String session,String run,String trace,AuthorizedScope scope){
        if(TransactionSynchronizationManager.isActualTransactionActive())throw new IllegalStateException("WB registry RPC must be outside Java owner transaction");
        if(trace==null||!trace.matches("[A-Za-z0-9_-]{1,128}"))throw WorkbenchException.fail("bad_trace_id");
        var currentScope=scopes.validate(actor,session,run,scope);
        ObjectNode scopeJson=db.mapper().valueToTree(currentScope);
        ObjectNode request=db.mapper().createObjectNode();
        request.put("actorUserId",actor);request.put("sessionId",session);request.put("runId",run);request.put("traceId",trace);
        request.set("scope",scopeJson);
        var response=rpc.metadata("/v1/agent/workbench/run-store/register",request);
        ObjectNode body=response.body();
        var fields=Set.of("registrationVersion","issuer","registrationId","actorUserId","sessionId","runId",
                "invokeTraceId","scopeBindingHash","registeredAt","expiresAt","storeIdentity","ledgerOwnerId","requestNonce");
        if(body.size()!=fields.size())throw WorkbenchException.fail("summary_result_invalid");
        for(String field:fields)if(!body.has(field))throw WorkbenchException.fail("summary_result_invalid");
        for(String field:Set.of("issuer","registrationId","sessionId","runId","invokeTraceId","scopeBindingHash","ledgerOwnerId","requestNonce"))
            if(!body.path(field).isTextual())throw WorkbenchException.fail("summary_result_invalid");
        if(!body.path("registrationVersion").isInt()||body.path("registrationVersion").intValue()!=1
                ||!"nexus-agent-backend".equals(body.path("issuer").textValue()))throw WorkbenchException.fail("summary_result_invalid");
        for(String field:Set.of("actorUserId","registeredAt","expiresAt"))
            if(!body.path(field).isIntegralNumber()||!body.path(field).canConvertToLong())throw WorkbenchException.fail("summary_result_invalid");
        if(body.path("actorUserId").longValue()!=actor||!session.equals(body.path("sessionId").textValue())
                ||!run.equals(body.path("runId").textValue())||!trace.equals(body.path("invokeTraceId").textValue()))
            throw WorkbenchException.fail("internal_identity_mismatch");
        if(!CanonicalJsonV3.hash(scopeJson).equals(body.path("scopeBindingHash").textValue()))throw WorkbenchException.fail("input_scope_denied");
        if(!body.path("registrationId").textValue().matches("[a-f0-9]{32}")
                ||!body.path("ledgerOwnerId").textValue().matches("[a-f0-9]{32}"))throw WorkbenchException.fail("summary_result_invalid");
        if(!body.path("storeIdentity").isObject())throw WorkbenchException.fail("summary_result_invalid");
        var identity=body.path("storeIdentity");
        if(identity.size()!=3||!identity.path("identityVersion").isInt()||identity.path("identityVersion").intValue()!=1
                ||!"nexus-agent-backend".equals(identity.path("issuer").textValue())||!identity.path("storeId").isTextual()
                ||!identity.path("storeId").textValue().matches("[a-f0-9]{32}"))throw WorkbenchException.fail("summary_result_invalid");
        long registeredAt=body.path("registeredAt").longValue(),expiresAt=body.path("expiresAt").longValue(),now=db.now();
        if(registeredAt<=0||registeredAt>now+300000||expiresAt<=registeredAt||expiresAt-registeredAt>120000)
            throw WorkbenchException.fail("summary_result_invalid");
        if(expiresAt<=now)throw WorkbenchException.fail("caller_context_expired");
        var route=new RegisteredRoute(new InvokeKey(actor,session,run),trace,body.path("scopeBindingHash").textValue(),
                body.path("registrationId").textValue(),registeredAt,expiresAt,body.path("ledgerOwnerId").textValue(),
                new StoreIdentity(1,"nexus-agent-backend",identity.path("storeId").textValue()));
        synchronized(this){
            registry.entrySet().removeIf(entry->{
                if(entry.getValue().route.expiresAt()>now)return false;
                pendingCount-=entry.getValue().pending.size();return true;
            });
            if(pendingCount>=10000)throw WorkbenchException.fail("summary_result_capacity");
            var slot=registry.get(route.key());
            if(slot!=null&&!slot.route.equals(route))throw WorkbenchException.fail("summary_result_conflict");
            if(slot==null){
                if(registry.size()>=10000)throw WorkbenchException.fail("summary_result_capacity");
                slot=new RegistrySlot(route);registry.put(route.key(),slot);
            }
            var registration=new Registration(slot);slot.pending.add(registration);pendingCount++;
            return registration;
        }
    }

    public synchronized void complete(Registration registration){
        var slot=registration.slot;
        if(registry.get(slot.route.key())!=slot||!slot.pending.remove(registration))return;
        pendingCount--;slot.accepted=true;
    }

    public synchronized void discard(Registration registration){
        var slot=registration.slot;
        if(registry.get(slot.route.key())!=slot||!slot.pending.remove(registration))return;
        pendingCount--;
        if(!slot.accepted&&slot.pending.isEmpty())registry.remove(slot.route.key(),slot);
    }

    @Override public synchronized WorkbenchRuntimePorts.AcceptedLedgerRoute requireRegistered(
            long actor,String session,String run,String trace){
        var slot=registry.get(new InvokeKey(actor,session,run));
        if(slot==null)throw WorkbenchException.fail("caller_not_ready");
        var route=slot.route;
        if(!trace.equals(route.invokeTraceId()))throw WorkbenchException.fail("internal_identity_mismatch");
        if(route.expiresAt()<=db.now())throw WorkbenchException.fail("caller_context_expired");
        return new WorkbenchRuntimePorts.AcceptedLedgerRoute(route.ledgerOwnerId(),db.mapper().valueToTree(route.storeIdentity()));
    }
}
