package com.nexus.chat.service.agent.workbench;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.stereotype.Service;

/** Structural summary payload validation, not a model.text conversion. The full
 * consumed input closure is separately verified from the original Java I and
 * exact-store receipt, regardless of which output citations the model selected. */
@Service
public final class WorkbenchSummaryPayload {
    public byte[] validate(ObjectNode payload,ArrayNode inputClosure,String closureHash,int declaredInputs){
        WorkbenchJson.exact(payload,"outputSchemaVersion","themes","decisions","risks","todos","unknowns","sourceRefs","coverage");if(!"wb-summary-1".equals(payload.path("outputSchemaVersion").asText()))throw WorkbenchException.fail("summary_result_invalid");ArrayNode citations=WorkbenchJson.array(payload.get("sourceRefs"),32768,"summary_result_invalid");for(var source:citations){WorkbenchSourceRefs.strict(source);boolean owned=false;for(var input:inputClosure)if(input.path("chatId").asLong()==source.path("chatId").asLong()&&input.path("messageId").asLong()==source.path("messageId").asLong()&&input.path("contentRevision").asLong()==source.path("contentRevision").asLong()&&input.path("bodySha256").asText().equals(source.path("bodySha256").asText())&&input.path("startByte").asLong()<=source.path("startByte").asLong()&&input.path("endByte").asLong()>=source.path("endByte").asLong())owned=true;if(!owned)throw WorkbenchException.fail("summary_result_invalid");}
        for(String key:new String[]{"themes","decisions","risks","unknowns"})for(var item:WorkbenchJson.array(payload.get(key),1024,"summary_result_invalid")){WorkbenchJson.exact(item,"text","sourceRefIndexes");WorkbenchJson.text(item.get("text"),8192,"summary_result_invalid");indexes(item.get("sourceRefIndexes"),citations.size());}
        for(var todo:WorkbenchJson.array(payload.get("todos"),1024,"summary_result_invalid")){WorkbenchJson.exact(todo,"task","owner","dueAt","sourceRefIndexes");WorkbenchJson.text(todo.get("task"),8192,"summary_result_invalid");for(String key:new String[]{"owner","dueAt"})if(!todo.path(key).isNull())WorkbenchJson.text(todo.get(key),8192,"summary_result_invalid");indexes(todo.get("sourceRefIndexes"),citations.size());}
        JsonNode coverage=WorkbenchJson.object(payload.get("coverage"),"summary_result_invalid");WorkbenchJson.exact(coverage,"inputSourceRefsHash","declaredInputCount","receivedInputCount","complete","incompleteReasons");if(!closureHash.equals(WorkbenchJson.hash(coverage.get("inputSourceRefsHash")))||WorkbenchJson.integer(coverage.get("declaredInputCount"),0,Integer.MAX_VALUE,"summary_result_invalid")!=declaredInputs||WorkbenchJson.integer(coverage.get("receivedInputCount"),0,Integer.MAX_VALUE,"summary_result_invalid")!=declaredInputs||!coverage.path("complete").isBoolean()||!coverage.path("complete").asBoolean()||!WorkbenchJson.array(coverage.get("incompleteReasons"),128,"summary_result_invalid").isEmpty())throw WorkbenchException.fail("previous_result_incomplete");byte[] bytes=CanonicalJsonV3.bytes(payload);if(bytes.length>65536)throw WorkbenchException.fail("payload_too_large");return bytes;
    }
    private void indexes(JsonNode indexes,int count){ArrayNode ids=WorkbenchJson.array(indexes,32768,"summary_result_invalid");if(ids.isEmpty())throw WorkbenchException.fail("summary_result_invalid");java.util.Set<Long> unique=new java.util.HashSet<>();for(var id:ids)if(!unique.add(WorkbenchJson.integer(id,0,count-1,"summary_result_invalid")))throw WorkbenchException.fail("summary_result_invalid");}
}
