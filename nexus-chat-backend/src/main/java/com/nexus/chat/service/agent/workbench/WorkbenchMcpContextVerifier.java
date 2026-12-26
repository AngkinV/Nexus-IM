package com.nexus.chat.service.agent.workbench;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.Enumeration;
import java.util.HexFormat;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/** Stateless capsule: verifies actual bytes/old headers; no attempt/node is
 * looked up or substituted here. The callback rechecks current authority.
 */
@Service
public final class WorkbenchMcpContextVerifier {
    private final String token;
    private final ObjectMapper json;
    private final com.nexus.chat.repository.agent.WorkbenchStateRepository db;
    public WorkbenchMcpContextVerifier(@Value("${agent.internal.token:}") String token,ObjectMapper json,com.nexus.chat.repository.agent.WorkbenchStateRepository db){this.token=token;this.json=json;this.db=db;}
    public ObjectNode verify(HttpServletRequest http){
        String encoded=http.getHeader("X-Agent-Workbench-Context"),signature=http.getHeader("X-Agent-Workbench-Signature");
        if(encoded==null&&signature==null)return null;
        if(encoded!=null&&encoded.length()>8192)throw WorkbenchException.fail("caller_context_too_large");
        if(token.isBlank()||encoded==null||signature==null||!encoded.matches("[A-Za-z0-9_-]+"))throw WorkbenchException.denied("caller_context_invalid");
        int headerBytes=0;Enumeration<String> names=http.getHeaderNames();
        while(names.hasMoreElements()){String name=names.nextElement();Enumeration<String> values=http.getHeaders(name);while(values.hasMoreElements())headerBytes+=name.length()+values.nextElement().getBytes(StandardCharsets.UTF_8).length+4;}
        if(headerBytes>32768)throw WorkbenchException.fail("caller_context_too_large");
        byte[] raw;try{raw=Base64.getUrlDecoder().decode(encoded);}catch(IllegalArgumentException e){throw WorkbenchException.denied("caller_context_invalid");}
        if(raw.length>6144)throw WorkbenchException.fail("caller_context_too_large");
        String signText="WBMC1\n/internal/agent/mcp\n"+CanonicalJsonV3.sha256(raw)+"\n";
        if(!WorkbenchCrypto.equal(hmac(signText.getBytes(StandardCharsets.US_ASCII)),signature))throw WorkbenchException.denied("caller_context_invalid");
        ObjectNode n=WorkbenchJson.parse(json,raw);
        WorkbenchJson.exact(n,"contextVersion","contextId","actorUserId","sessionId","runId","attemptId","agentId","nodeId","traceId","scope","manifestId","corpusViewId","projectionId","issuedAtMs","expiresAtMs");
        WorkbenchJson.integer(n.get("contextVersion"),1,1,"caller_context_invalid");WorkbenchJson.id(n.get("contextId"));
        WorkbenchCallerService.caller(n,json);WorkbenchJson.id(n.get("manifestId"));WorkbenchJson.id(n.get("corpusViewId"));WorkbenchJson.id(n.get("projectionId"));
        long issued=WorkbenchJson.integer(n.get("issuedAtMs"),0,Long.MAX_VALUE,"caller_context_invalid"),expires=WorkbenchJson.integer(n.get("expiresAtMs"),0,Long.MAX_VALUE,"caller_context_invalid"),now=db.now();
        if(expires<=now)throw WorkbenchException.fail("caller_context_expired");
        if(issued>now||expires-issued>120000||expires<issued)throw WorkbenchException.fail("caller_context_invalid");
        if(!n.path("actorUserId").asText().equals(http.getHeader("X-Actor-User-Id"))||!n.path("traceId").asText().equals(http.getHeader("X-Trace-Id")))throw WorkbenchException.denied("caller_identity_mismatch");
        String oldScope=http.getHeader("X-Agent-Scope");
        try{
            var decoded=WorkbenchJson.parse(json,Base64.getUrlDecoder().decode(oldScope==null?"":oldScope));
            WorkbenchJson.same(decoded,n.get("scope"),"caller_identity_mismatch");
        }catch(IllegalArgumentException e){throw WorkbenchException.denied("caller_context_invalid");}
        return n;
    }
    private String hmac(byte[] bytes){try{Mac mac=Mac.getInstance("HmacSHA256");mac.init(new SecretKeySpec(token.getBytes(StandardCharsets.UTF_8),"HmacSHA256"));return HexFormat.of().formatHex(mac.doFinal(bytes));}catch(java.security.GeneralSecurityException e){throw WorkbenchException.denied("caller_context_invalid");}}
}
