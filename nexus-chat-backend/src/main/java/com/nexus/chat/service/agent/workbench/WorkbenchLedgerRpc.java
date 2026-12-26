package com.nexus.chat.service.agent.workbench;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.nexus.chat.repository.agent.WorkbenchStateRepository;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.client.RestClient;
import java.nio.charset.StandardCharsets;
import java.net.URI;
import java.util.UUID;

/** Existing Python service only; bounded WB2 request / WBSR1 response. No
 * caller/model URL, SQLite access, model SDK, or cross-database transaction. */
@Service
public final class WorkbenchLedgerRpc {
    public record Response(ObjectNode body,String signature,String requestNonce) {}
    private final WorkbenchStateRepository db;
    private final WorkbenchCrypto crypto;
    private final RestClient http;
    private final String token;
    private final boolean ready;
    public WorkbenchLedgerRpc(WorkbenchStateRepository db,WorkbenchCrypto crypto,@Value("${agent.python.base-url:http://localhost:8100}") String base,
            @Value("${agent.internal.token:}") String token){
        this.db=db;this.crypto=crypto;this.token=token;boolean valid=false;try{URI uri=URI.create(base);valid=java.util.Set.of("http","https").contains(uri.getScheme())&&uri.getHost()!=null&&uri.getUserInfo()==null&&uri.getQuery()==null&&uri.getFragment()==null;}catch(IllegalArgumentException ignored){}
        ready=valid&&!token.isBlank()&&!"dev-internal-token-change-me".equals(token);SimpleClientHttpRequestFactory f=new SimpleClientHttpRequestFactory(){@Override protected void prepareConnection(java.net.HttpURLConnection connection,String method)throws java.io.IOException{super.prepareConnection(connection,method);connection.setInstanceFollowRedirects(false);}};f.setConnectTimeout(3000);f.setReadTimeout(5000);http=RestClient.builder().baseUrl(valid?base:"http://localhost:8100").requestFactory(f).build();
    }
    private String verifyMetadataHeaders(org.springframework.http.HttpHeaders headers,int status,String path,String requestNonce,byte[] requestRaw,String actor,String trace,byte[] responseRaw){int bytes=0;for(var entry:headers.entrySet())for(String value:entry.getValue())bytes+=entry.getKey().getBytes(StandardCharsets.UTF_8).length+value.getBytes(StandardCharsets.UTF_8).length+4;if(bytes>32768)throw WorkbenchException.fail("body_too_large");String timestamp=one(headers,"X-Workbench-Metadata-Timestamp"),nonce=one(headers,"X-Workbench-Metadata-Nonce"),audience=one(headers,"X-Workbench-Metadata-Audience"),signature=one(headers,"X-Workbench-Metadata-Signature");if(!timestamp.matches("[1-9][0-9]{0,18}")||!nonce.matches("[A-Za-z0-9_-]{16,128}")||!("/v1/agent/workbench/run-store/register".equals(path)?"workbench-run-store-route":"/v1/agent/workbench/steps/query".equals(path)?"workbench-step-evidence":"workbench-summary-results").equals(audience)||!signature.matches("[a-f0-9]{64}"))throw WorkbenchException.fail("internal_signature_invalid");long time;try{time=Long.parseLong(timestamp);}catch(NumberFormatException invalid){throw WorkbenchException.fail("internal_signature_invalid");}long now=db.now();if(time<now-300000||time>now+300000)throw WorkbenchException.fail("internal_signature_invalid");String signed=String.join("\n","WBSR1",Integer.toString(status),path,requestNonce,CanonicalJsonV3.sha256(requestRaw),timestamp,nonce,WorkbenchCrypto.sha(audience),actor,trace,CanonicalJsonV3.sha256(responseRaw))+"\n";if(!WorkbenchCrypto.equal(signature,crypto.hmac(signed.getBytes(StandardCharsets.UTF_8))))throw WorkbenchException.fail("internal_signature_invalid");return signature;}
    private static String one(org.springframework.http.HttpHeaders headers,String name){var values=headers.get(name);if(values==null||values.size()!=1||values.get(0)==null)throw WorkbenchException.fail("internal_signature_invalid");return values.get(0);}
    public Response metadata(String path,ObjectNode request){
        if(TransactionSynchronizationManager.isActualTransactionActive())throw new IllegalStateException("WB metadata RPC must be outside Java owner transaction");
        if(!ready)throw WorkbenchException.fail("internal_trust_unavailable");
        if(!java.util.Set.of("/v1/agent/workbench/summary-results/metadata","/v1/agent/workbench/summary-results/holds/renew","/v1/agent/workbench/summary-results/holds/release","/v1/agent/workbench/ledger/query","/v1/agent/workbench/run-store/register","/v1/agent/workbench/steps/query").contains(path))throw WorkbenchException.fail("internal_identity_mismatch");
        byte[] raw=db.encode(request).getBytes(StandardCharsets.UTF_8);if(raw.length>32768)throw WorkbenchException.fail("body_too_large");String nonce=UUID.randomUUID().toString().replace("-","");String timestamp=Long.toString(db.now());String actor=request.path("actorUserId").asText(),trace=request.path("traceId").asText();String audience="workbench-ledger";
        String signed="WB2\nPOST\n"+path+"\n"+timestamp+"\n"+nonce+"\n"+WorkbenchCrypto.sha(audience)+"\n"+actor+"\n"+trace+"\n"+CanonicalJsonV3.sha256(raw)+"\n";String signature=crypto.hmac(signed.getBytes(StandardCharsets.UTF_8));
        try{return http.post().uri(path).contentType(MediaType.APPLICATION_JSON).header("Authorization","Bearer "+token).header("X-Internal-Service","nexus-chat-backend").header("X-Internal-Audience",audience).header("X-Internal-Timestamp",timestamp).header("X-Internal-Nonce",nonce).header("X-Actor-User-Id",actor).header("X-Trace-Id",trace).header("X-Internal-Signature",signature).headers(headers->{
            headers.setContentLength(raw.length);
            int bytes=0;
            for(var entry:headers.entrySet())for(String value:entry.getValue())
                bytes+=entry.getKey().getBytes(StandardCharsets.UTF_8).length+value.getBytes(StandardCharsets.UTF_8).length+4;
            if(bytes>32768)throw WorkbenchException.fail("body_too_large");
        }).body(raw).exchange((req,res)->{
            boolean registry="/v1/agent/workbench/run-store/register".equals(path);
            boolean stepQuery="/v1/agent/workbench/steps/query".equals(path);
            if(!registry&&!stepQuery&&!res.getStatusCode().is2xxSuccessful())throw WorkbenchException.fail("summary_result_unavailable");byte[] body=res.getBody().readNBytes(32769);if(body.length>32768)throw WorkbenchException.fail("body_too_large");boolean ledger="/v1/agent/workbench/ledger/query".equals(path);String proof=ledger?null:verifyMetadataHeaders(res.getHeaders(),res.getStatusCode().value(),path,nonce,raw,actor,trace,body);ObjectNode decoded=WorkbenchJson.parse(db.mapper(),body);
            if(stepQuery&&res.getStatusCode().value()!=200){
                if(!res.getStatusCode().isError()||decoded.size()!=1||!decoded.path("reason").isTextual()
                        ||!decoded.path("reason").asText().matches("[a-z_]{1,128}"))throw WorkbenchException.fail("internal_identity_mismatch");
                String category=res.getStatusCode().value()==413?"body_too_large":res.getStatusCode().value()==403?"scope_denied":"caller_not_ready";
                throw new com.nexus.chat.exception.agent.AgentException(WorkbenchReason.code(category),decoded.path("reason").asText(),
                    java.util.Map.of("reason",decoded.path("reason").asText(),"retryable",false,"counted",false));
            }
            if(stepQuery&&!nonce.equals(decoded.path("requestNonce").asText()))throw WorkbenchException.fail("internal_signature_invalid");
            if(registry&&res.getStatusCode().value()!=200){
                if(!res.getStatusCode().isError()||decoded.size()!=1||!decoded.path("reason").isTextual())throw WorkbenchException.fail("internal_identity_mismatch");
                String registryReason=decoded.path("reason").textValue();
                String reason=switch(registryReason){
                    case "registered_route_request_invalid"->"not_object";
                    case "internal_identity_mismatch","scope_denied","internal_nonce_capacity","internal_replay"->registryReason;
                    case "internal_signature_expired"->"internal_signature_invalid";
                    case "registered_route_expired"->"caller_context_expired";
                    case "registered_route_conflict","registered_run_already_claimed"->"summary_result_conflict";
                    case "registered_route_capacity"->"summary_result_capacity";
                    case "registered_store_unavailable"->"reader_config_invalid";
                    default->throw WorkbenchException.fail("internal_identity_mismatch");
                };
                throw new com.nexus.chat.exception.agent.AgentException(WorkbenchReason.code(reason),reason,java.util.Map.of("reason",reason,"registryReason",registryReason,"retryable",WorkbenchReason.retryable(reason),"counted",false));
            }
            if(registry&&!nonce.equals(decoded.path("requestNonce").asText()))throw WorkbenchException.fail("internal_signature_invalid");
            if(ledger){ObjectNode statement=decoded.deepCopy();statement.remove("proofSignature");if(!WorkbenchCrypto.equal(decoded.path("proofSignature").asText(),crypto.hmac(CanonicalJsonV3.bytes(statement)))||!nonce.equals(decoded.path("requestNonce").asText()))throw WorkbenchException.fail("internal_signature_invalid");proof=decoded.path("proofSignature").asText();}return new Response(decoded,proof,nonce);
        });}catch(WorkbenchException e){throw e;}catch(com.nexus.chat.exception.agent.AgentException e){if("/v1/agent/workbench/run-store/register".equals(path)||"/v1/agent/workbench/steps/query".equals(path))throw e;throw WorkbenchException.fail("summary_result_unavailable");}catch(RuntimeException e){throw WorkbenchException.fail("summary_result_unavailable");}
    }
}
