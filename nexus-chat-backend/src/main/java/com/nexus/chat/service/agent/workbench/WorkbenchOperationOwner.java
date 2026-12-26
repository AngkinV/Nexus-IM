package com.nexus.chat.service.agent.workbench;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.nexus.chat.repository.agent.WorkbenchStateRepository;
import org.springframework.stereotype.Service;

/** Bounded operation receipts under the caller's original owner transaction.
 * Replays are exact raw-request hashes, not merely equal result payloads. */
@Service
public final class WorkbenchOperationOwner {
    private final WorkbenchStateRepository db;
    public WorkbenchOperationOwner(WorkbenchStateRepository db){this.db=db;}
    public ObjectNode replay(WorkbenchResourceGuard.Context c,String kind,String operation,String requestHash){
        var r=db.row("SELECT actor_user_id,run_id,request_sha256,response_json FROM agent_workbench_operation_receipt WHERE manifest_id=? AND attempt_id=? AND runtime_node_id=? AND operation_kind=? AND operation_id=? FOR UPDATE",c.authority().path("manifestId").asText(),c.caller().attemptId(),c.caller().nodeId(),kind,WorkbenchJson.id(db.mapper().valueToTree(operation)));
        if(r==null)return null;if(c.caller().actorUserId()!=WorkbenchResourceGuard.number(r.get("actor_user_id"))||!c.caller().runId().equals(r.get("run_id"))||!requestHash.equals(r.get("request_sha256")))throw WorkbenchException.fail("page_request_conflict");return db.tree(r.get("response_json"));
    }
    public void accepted(WorkbenchResourceGuard.Context c,String kind,String operation,String requestHash,ObjectNode response){
        if(db.encode(response).getBytes(java.nio.charset.StandardCharsets.UTF_8).length>32768)throw WorkbenchException.fail("body_too_large");
        db.update("INSERT INTO agent_workbench_operation_receipt(manifest_id,actor_user_id,run_id,attempt_id,runtime_node_id,operation_kind,operation_id,request_sha256,response_json,created_at,expires_at) VALUES(?,?,?,?,?,?,?,?,?,NOW(3),TIMESTAMPADD(DAY,30,NOW(3)))",c.authority().path("manifestId").asText(),c.caller().actorUserId(),c.caller().runId(),c.caller().attemptId(),c.caller().nodeId(),kind,operation,requestHash,db.encode(response));
    }
}
