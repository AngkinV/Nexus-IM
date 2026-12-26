package com.nexus.chat.controller.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.nexus.chat.service.agent.workbench.*;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import java.io.IOException;
import java.util.List;

/** New WB path only. Signature verification consumes the original bounded bytes
 * before JSON/DTO binding; no modification to old MCP/scope/admin filters. */
@RestController
@RequestMapping("/internal/agent/workbench")
public final class InternalWorkbenchController {
    private final WorkbenchCrypto trust;
    private final WorkbenchEnvelopes envelopes;
    private final WorkbenchCallerService callers;
    private final WorkbenchMessageReader reader;
    private final WorkbenchManifestService manifests;
    private final WorkbenchEndpointService operations;
    private final WorkbenchRoleRuntimeSigner roleSigner;
    public InternalWorkbenchController(WorkbenchCrypto trust,WorkbenchEnvelopes envelopes,WorkbenchCallerService callers,WorkbenchMessageReader reader,WorkbenchManifestService manifests,WorkbenchEndpointService operations,WorkbenchRoleRuntimeSigner roleSigner){this.trust=trust;this.envelopes=envelopes;this.callers=callers;this.reader=reader;this.manifests=manifests;this.operations=operations;this.roleSigner=roleSigner;}
    @PostMapping({"/caller/validate","/manifest/open","/manifest/validate","/manifest/coverage","/manifest/account","/manifest/seal","/facts/page-ack","/facts/body-ack","/facts/read-state","/chunks/list","/chunks/commit","/chunks/dirty","/summary-input/verify","/summary-results/authorize","/summary-cache/lookup","/summary-cache/lease","/summary-cache/reconcile","/summary-cache/renew","/summary-cache/commit","/summary-cache/release","/leases/acquire","/leases/renew","/leases/release","/refs/pin","/refs/renew","/refs/unpin","/role-runtime/resolve"})
    public org.springframework.http.ResponseEntity<?> invoke(HttpServletRequest http)throws IOException {
        try{return invokeVerified(http);}catch(org.springframework.dao.DataAccessException unavailable){throw WorkbenchException.fail("reader_config_invalid");}
    }
    private org.springframework.http.ResponseEntity<?> invokeVerified(HttpServletRequest http)throws IOException {
        String path=http.getRequestURI(),suffix=path.substring("/internal/agent/workbench/".length());int cap="summary-cache/commit".equals(suffix)?98304:"chunks/commit".equals(suffix)?65536:32768;
        byte[] raw=http.getInputStream().readNBytes(cap+1);ObjectNode n=trust.verify(http,raw,cap);
        if("role-runtime/resolve".equals(suffix)){try(var ignored=roleSigner.bindTransport(path,http.getHeader("X-Internal-Nonce"))){return operations.resolveRoleRuntime(n,raw);}catch(WorkbenchException wb){throw wb;}catch(Exception impossible){throw new IllegalStateException(impossible);}}
        if("chunks/commit".equals(suffix)){
            byte[] response;int responseStatus=200;
            try{response=trust.responseBytes(operations.invoke(suffix,n,raw));if(response.length>32768)throw WorkbenchException.fail("body_too_large");}
            catch(WorkbenchException wb){responseStatus=wb.getCode().getHttpStatus().value();ObjectNode body=n.objectNode();var error=wb.body();body.put("code",(String)error.get("code"));body.put("reason",(String)error.get("reason"));body.put("retryable",(Boolean)error.get("retryable"));body.put("counted",(Boolean)error.get("counted"));response=trust.responseBytes(body);}
            catch(org.springframework.dao.DataAccessException unavailable){var wb=WorkbenchException.fail("reader_config_invalid");responseStatus=wb.getCode().getHttpStatus().value();ObjectNode body=n.objectNode();var error=wb.body();body.put("code",(String)error.get("code"));body.put("reason",(String)error.get("reason"));body.put("retryable",(Boolean)error.get("retryable"));body.put("counted",(Boolean)error.get("counted"));response=trust.responseBytes(body);}
            var headers=trust.metadataHeaders(responseStatus,path,http.getHeader("X-Internal-Nonce"),raw,"workbench-source-receipt",http.getHeader("X-Actor-User-Id"),http.getHeader("X-Trace-Id"),response);
            var reply=org.springframework.http.ResponseEntity.status(responseStatus).contentType(org.springframework.http.MediaType.APPLICATION_JSON);headers.forEach(reply::header);return reply.body(response);
        }
        ObjectNode result=switch(suffix){
            case "caller/validate" -> callers.confirm(n);
            case "manifest/open" -> manifests.openExisting(envelopes.current(n,"manifest.open-existing","chats","historyMode"),n.get("chats"),text(n,"historyMode",32));
            case "manifest/validate" -> manifests.validateAndRecheck(envelopes.current(n,"manifest.validate","snapshotIds"),n.get("snapshotIds"));
            case "manifest/coverage" -> manifests.coverage(envelopes.current(n,"manifest.coverage","readerId","summaryIdentityHash"),id(n,"readerId"),hash(n,"summaryIdentityHash"));
            case "manifest/account" -> manifests.account(envelopes.current(n,"manifest.account","modelCalls","toolCalls","sourceRechecks","activeMs","epochs","jobSteps"),pick(n,"modelCalls","toolCalls","sourceRechecks","activeMs","epochs","jobSteps"));
            case "manifest/seal" -> manifests.seal(envelopes.current(n,"manifest.seal","readerId","summaryIdentityHash"),id(n,"readerId"),hash(n,"summaryIdentityHash"));
            case "facts/page-ack" -> reader.pageAck(envelopes.current(n,"facts.page-ack","readerId","pageRequestId","proofs"),snapshot(n),id(n,"readerId"),id(n,"pageRequestId"),n.get("proofs"));
            case "facts/body-ack" -> reader.bodyAck(envelopes.current(n,"facts.body-ack","readerId","pageRequestId","receiptId","startByte","endByte","partBytes","contentSha256","assembledBodySha256"),snapshot(n),id(n,"readerId"),id(n,"pageRequestId"),pickOptional(n,"receiptId","startByte","endByte","partBytes","contentSha256","assembledBodySha256"));
            case "facts/read-state" -> reader.readState(envelopes.current(n,"facts.read-state","readerId","snapshotId"),id(n,"snapshotId"),id(n,"readerId"));
            default -> operations.invoke(suffix,n,raw);
        };
        String responseAudience=switch(suffix){case "caller/validate","manifest/open","manifest/validate","manifest/seal","facts/page-ack","facts/body-ack","facts/read-state","leases/acquire","leases/renew","summary-cache/lookup","summary-cache/lease","summary-cache/reconcile","summary-cache/commit","summary-cache/release" -> "workbench-source-receipt";case "summary-input/verify" -> "workbench-input-verification";default -> null;};if(responseAudience!=null){byte[] response=trust.responseBytes(result);int responseCap="summary-cache/lookup".equals(suffix)?131072:32768;if(response.length>responseCap)throw WorkbenchException.fail("body_too_large");var headers=trust.metadataHeaders(200,path,http.getHeader("X-Internal-Nonce"),raw,responseAudience,http.getHeader("X-Actor-User-Id"),http.getHeader("X-Trace-Id"),response);var reply=org.springframework.http.ResponseEntity.ok().contentType(org.springframework.http.MediaType.APPLICATION_JSON);headers.forEach(reply::header);return reply.body(response);}
        return org.springframework.http.ResponseEntity.ok(result);
    }
    private static String snapshot(ObjectNode n){var ids=WorkbenchJson.array(n.get("snapshotIds"),1,"bad_plan_node");if(ids.size()!=1)throw WorkbenchException.fail("bad_plan_node");return WorkbenchJson.id(ids.get(0));}
    private static String id(ObjectNode n,String k){return WorkbenchJson.id(n.get(k));}
    private static String hash(ObjectNode n,String k){return WorkbenchJson.hash(n.get(k));}
    private static String text(ObjectNode n,String k,int cap){return WorkbenchJson.text(n.get(k),cap,"bad_plan_node");}
    private static ObjectNode pick(ObjectNode n,String... fields){ObjectNode out=n.objectNode();for(String k:fields){if(!n.has(k))throw WorkbenchException.fail("unknown_field");out.set(k,n.get(k));}return out;}
    private static ObjectNode pickOptional(ObjectNode n,String... fields){ObjectNode out=n.objectNode();for(String k:fields)if(n.has(k))out.set(k,n.get(k));return out;}
}
