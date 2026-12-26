package com.nexus.chat.service.agent.workbench;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.nexus.chat.dto.agent.WorkbenchDtos;
import com.nexus.chat.service.agent.scope.ScopeDtos;
import org.springframework.stereotype.Service;

/** Confirmation is read-only. It cannot accept meta, create a permit or turn a
 * data projection into a control permit by changing the actor/node name. */
@Service
public final class WorkbenchCallerService {
    private final WorkbenchResourceGuard guard;
    private final ObjectMapper json;
    public WorkbenchCallerService(WorkbenchResourceGuard guard,ObjectMapper json){this.guard=guard;this.json=json;}
    public ObjectNode confirm(ObjectNode request){
        String kind=WorkbenchJson.text(request.get("callerKind"),16,"caller_context_invalid");
        if("control".equals(kind))WorkbenchJson.exact(request,"actorUserId","traceId","sessionId","runId","attemptId","agentId","nodeId","scope","callerKind","manifestId","controlDefinitionId");
        else if("node".equals(kind))WorkbenchJson.exact(request,"actorUserId","traceId","sessionId","runId","attemptId","agentId","nodeId","scope","callerKind","manifestId","projectionId");
        else throw WorkbenchException.denied("caller_context_invalid");
        var actual=caller(request,json);
        var ctx=guard.validateCurrent(actual,"control".equals(kind)?"caller.control-confirm":"caller.node-confirm",
                WorkbenchJson.id(request.get("manifestId")),WorkbenchJson.id(request.get("control".equals(kind)?"controlDefinitionId":"projectionId")),kind);
        ObjectNode p=ctx.projection(),out=json.createObjectNode();out.put("valid",true);out.put("callerKind",kind);
        ObjectNode echo=json.createObjectNode();for(String key:new String[]{"actorUserId","sessionId","runId","attemptId","agentId","nodeId","traceId"})echo.set(key,request.get(key));
        out.set("echoCaller",echo);out.put("permitKind",ctx.kind());out.set("manifestId",request.get("manifestId"));
        out.set("corpusViewId",p.get("corpusViewId"));out.set("corpusVersion",p.get("corpusVersion"));
        if("control".equals(kind)){out.set("controlDefinitionId",request.get("controlDefinitionId"));out.set("controlPermitId",p.get("controlPermitId"));out.set("projectionId",p.get("controlProjectionId"));out.set("projectionVersion",p.get("controlProjectionVersion"));out.putNull("childSemanticScopeHash");out.putNull("authorizationPartitionHash");}
        else{out.putNull("controlDefinitionId");out.putNull("controlPermitId");out.set("projectionId",p.get("projectionId"));out.set("projectionVersion",p.get("projectionVersion"));out.set("childSemanticScopeHash",p.get("childSemanticScopeHash"));out.set("authorizationPartitionHash",p.get("authorizationPartitionHash"));}
        out.set("policyHash",p.get("policyHash"));out.set("authorityVersion",p.get("authorityVersion"));out.set("expiresAt",p.get("expiresAt"));
        out.put("callerBindingHash",CanonicalJsonV3.hash(out));return out;
    }
    public static WorkbenchDtos.ActualCaller caller(ObjectNode n,ObjectMapper json){
        WorkbenchEnvelopes.strictScope(n.get("scope"));String trace=WorkbenchJson.text(n.get("traceId"),128,"caller_context_invalid");
        if(!trace.matches("[A-Za-z0-9_-]{1,128}"))throw WorkbenchException.fail("caller_context_invalid");
        return new WorkbenchDtos.ActualCaller(WorkbenchJson.integer(n.get("actorUserId"),1,Long.MAX_VALUE,"caller_context_invalid"),
                WorkbenchJson.text(n.get("traceId"),128,"caller_context_invalid"),WorkbenchJson.id(n.get("sessionId")),WorkbenchJson.id(n.get("runId")),WorkbenchJson.id(n.get("attemptId")),
                WorkbenchJson.id(n.get("agentId")),WorkbenchJson.id(n.get("nodeId")),json.convertValue(n.get("scope"),ScopeDtos.AuthorizedScope.class));
    }
}
