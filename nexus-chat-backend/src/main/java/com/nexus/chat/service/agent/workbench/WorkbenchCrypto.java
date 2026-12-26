package com.nexus.chat.service.agent.workbench;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.nexus.chat.repository.agent.WorkbenchStateRepository;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Set;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/** WB2/raw bytes and existing domain-separated metadata signatures. */
@Service
public final class WorkbenchCrypto {
    private final String token,secret;
    private final WorkbenchStateRepository db;
    private final TransactionTemplate tx;
    public WorkbenchCrypto(@Value("${agent.internal.token:}") String token,
            @Value("${agent.internal.signing-secret:}") String secret,
            WorkbenchStateRepository db,PlatformTransactionManager manager){this.token=token;this.secret=secret;this.db=db;this.tx=new TransactionTemplate(manager);}
    public ObjectNode verify(HttpServletRequest http,byte[] raw,int limit){
        if(raw.length>limit)throw new WorkbenchException(com.nexus.chat.exception.agent.AgentErrorCode.AGENT_WORKBENCH_41307,"body_too_large",false);
        if(token.isBlank()||secret.isBlank()||"dev-internal-token-change-me".equals(token)||"dev-signing-secret-change-me".equals(secret))
            throw WorkbenchException.unavailable("internal_trust_unavailable");
        String auth=http.getHeader("Authorization"),signature=http.getHeader("X-Internal-Signature");
        if(auth==null||!equal(token,auth.startsWith("Bearer ")?auth.substring(7):""))throw WorkbenchException.denied("internal_signature_invalid");
        String audience=http.getHeader("X-Internal-Audience"),service=http.getHeader("X-Internal-Service");
        if(!"workbench".equals(audience)||!"nexus-agent-backend".equals(service))throw WorkbenchException.denied("internal_identity_mismatch");
        String time=http.getHeader("X-Internal-Timestamp"),nonce=http.getHeader("X-Internal-Nonce"),actor=http.getHeader("X-Actor-User-Id"),trace=http.getHeader("X-Trace-Id");
        if(time==null||!time.matches("[1-9][0-9]{0,18}")||nonce==null||!nonce.matches("[A-Za-z0-9_-]{16,128}")
                ||actor==null||!actor.matches("[1-9][0-9]{0,18}")||trace==null||!trace.matches("[A-Za-z0-9_-]{1,128}"))throw WorkbenchException.denied("internal_identity_mismatch");
        long timestamp;try{timestamp=Long.parseLong(time);}catch(NumberFormatException e){throw WorkbenchException.denied("internal_identity_mismatch");}
        long now=db.now();if(timestamp<now-300000||timestamp>now+300000)throw WorkbenchException.denied("internal_signature_invalid");
        String bytes="WB2\nPOST\n"+http.getRequestURI()+"\n"+time+"\n"+nonce+"\n"+sha(audience)+"\n"+actor+"\n"+trace+"\n"+CanonicalJsonV3.sha256(raw)+"\n";
        if(!"POST".equals(http.getMethod())||http.getQueryString()!=null||signature==null||!equal(hmac(bytes.getBytes(StandardCharsets.UTF_8)),signature))throw WorkbenchException.denied("internal_signature_invalid");
        ObjectNode body=WorkbenchJson.parse(db.mapper(),raw);
        if(!actor.equals(body.path("actorUserId").asText())||!trace.equals(body.path("traceId").asText()))throw WorkbenchException.denied("internal_identity_mismatch");
        tx.executeWithoutResult(status->{
            // One persistent row serializes capacity checks across JVMs; nonce
            // insertion never increments or resets the fencing high watermark.
            db.number("SELECT fencing_token FROM agent_workbench_fence_sequence WHERE id=1 FOR UPDATE");
            if(db.number("SELECT COUNT(*) FROM agent_workbench_internal_nonce WHERE service=? AND audience=? AND expires_at>NOW(3)",service,audience)>=10000)
                throw WorkbenchException.unavailable("internal_nonce_capacity");
            int rows=db.update("INSERT IGNORE INTO agent_workbench_internal_nonce(service,audience,nonce,expires_at) VALUES(?,?,?,TIMESTAMPADD(SECOND,600,NOW(3)))",service,audience,nonce);
            if(rows!=1)throw WorkbenchException.denied("internal_replay");
        });
        return body;
    }
    public byte[] responseBytes(ObjectNode body){return db.encode(body).getBytes(StandardCharsets.UTF_8);}
    public java.util.Map<String,String> metadataHeaders(int status,String path,String requestNonce,byte[] requestRaw,String audience,String actor,String trace,byte[] responseRaw){if(!Set.of("workbench-input-verification","workbench-source-receipt").contains(audience))throw WorkbenchException.fail("internal_identity_mismatch");String timestamp=Long.toString(db.now()),nonce=java.util.UUID.randomUUID().toString().replace("-","");String signed=String.join("\n","WBSR1",Integer.toString(status),path,requestNonce,CanonicalJsonV3.sha256(requestRaw),timestamp,nonce,sha(audience),actor,trace,CanonicalJsonV3.sha256(responseRaw))+"\n";return java.util.Map.of("X-Workbench-Metadata-Timestamp",timestamp,"X-Workbench-Metadata-Nonce",nonce,"X-Workbench-Metadata-Audience",audience,"X-Workbench-Metadata-Signature",hmac(signed.getBytes(StandardCharsets.UTF_8)));}
    public String sign(String domain,ObjectNode body,String signatureField){
        if(!Set.of("WBI1","WBSP1","WBCH1","WBSQ1","WBSH1","WBCV1").contains(domain)||secret.isBlank())throw WorkbenchException.unavailable("internal_trust_unavailable");
        ObjectNode copy=body.deepCopy();copy.remove(signatureField);
        byte[] prefix=(domain+"\n").getBytes(StandardCharsets.US_ASCII),json=CanonicalJsonV3.bytes(copy);
        byte[] bytes=new byte[prefix.length+json.length+1];System.arraycopy(prefix,0,bytes,0,prefix.length);System.arraycopy(json,0,bytes,prefix.length,json.length);bytes[bytes.length-1]='\n';return hmac(bytes);
    }
    public void verifySigned(String domain,ObjectNode body,String field){if(!equal(sign(domain,body,field),WorkbenchJson.text(body.get(field),64,"internal_signature_invalid")))throw WorkbenchException.denied("internal_signature_invalid");}
    public String hmac(byte[] bytes){if(secret==null||secret.isBlank()||"dev-signing-secret-change-me".equals(secret))throw WorkbenchException.fail("internal_trust_unavailable");try{Mac mac=Mac.getInstance("HmacSHA256");mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8),"HmacSHA256"));return HexFormat.of().formatHex(mac.doFinal(bytes));}catch(java.security.GeneralSecurityException e){throw WorkbenchException.unavailable("internal_trust_unavailable");}}
    public static String sha(String s){return CanonicalJsonV3.sha256(s.getBytes(StandardCharsets.UTF_8));}
    public static boolean equal(String a,String b){return a!=null&&b!=null&&MessageDigest.isEqual(a.getBytes(StandardCharsets.US_ASCII),b.getBytes(StandardCharsets.US_ASCII));}
}
