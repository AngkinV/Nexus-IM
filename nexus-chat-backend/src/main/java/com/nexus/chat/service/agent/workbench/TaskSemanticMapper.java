package com.nexus.chat.service.agent.workbench;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.nexus.chat.repository.agent.WorkbenchStateRepository;
import org.springframework.stereotype.Service;

/** Complete owned V2 mapper. Authorization locators, producer IDs and unit edge
 * kinds never enter task/unit semantics; literal user/goal text is untouched. */
@Service
public final class TaskSemanticMapper {
    public static final String MODEL_SETTINGS_BUDGET_SCHEMA = "wb-model-settings-budget-v1";
    private static final com.fasterxml.jackson.databind.ObjectMapper HASH_MAPPER = new com.fasterxml.jackson.databind.ObjectMapper();
    public record Mapped(ObjectNode params,ObjectNode task) {}
    public record FixedFrame(ArrayNode messages,ArrayNode tools,String digest) {
        public FixedFrame {
            if(messages==null||tools==null||digest==null||!digest.matches("[a-f0-9]{64}"))throw WorkbenchException.fail("task_params_mismatch");
            messages=messages.deepCopy();tools=tools.deepCopy();
        }
        @Override public ArrayNode messages(){return messages.deepCopy();}
        @Override public ArrayNode tools(){return tools.deepCopy();}
    }
    private final WorkbenchStateRepository db;
    public TaskSemanticMapper(WorkbenchStateRepository db){this.db=db;}

    /** Policy-bound owned tool schema list (data=3 workbench_mcp_read; other legal policy kinds=[]). */
    public static ArrayNode toolsForPolicyKind(com.fasterxml.jackson.databind.ObjectMapper mapper,String nodePolicyKind){
        if(nodePolicyKind==null||!java.util.Set.of("system","data","result_only","fact_only").contains(nodePolicyKind))throw WorkbenchException.fail("task_params_mismatch");
        ArrayNode tools=mapper.createArrayNode();
        if("data".equals(nodePolicyKind)){
            for(String name:java.util.List.of("get_chat_coverage","get_chat_history_page","get_chat_message_part")){
                ObjectNode tool=mapper.createObjectNode();
                tool.put("name",name);
                tool.put("kind","workbench_mcp_read");
                tools.add(tool);
            }
        }
        return tools;
    }

    /** Shared modelSettings + semanticBudgetHash binding without mutating modelSettings wire shape. */
    public static String modelSettingsBudgetHash(ObjectNode modelSettings,String semanticBudgetHash){
        WorkbenchJson.exact(modelSettings,"temperature");
        if(!modelSettings.path("temperature").isNumber()||!Double.isFinite(modelSettings.path("temperature").doubleValue())||modelSettings.path("temperature").doubleValue()<0||modelSettings.path("temperature").doubleValue()>2)throw WorkbenchException.fail("task_params_mismatch");
        if(semanticBudgetHash==null||!semanticBudgetHash.matches("[a-f0-9]{64}"))throw WorkbenchException.fail("task_params_mismatch");
        ObjectNode payload=HASH_MAPPER.createObjectNode();
        payload.put("schemaVersion",MODEL_SETTINGS_BUDGET_SCHEMA);
        payload.set("modelSettings",modelSettings.deepCopy());
        payload.put("semanticBudgetHash",semanticBudgetHash);
        return CanonicalJsonV3.hash(payload);
    }

    /** Fixed owned node/config task portion without future unit/parent/raw inputs. */
    public ObjectNode fixedNodeTask(ObjectNode authority,ObjectNode node,ObjectNode config){
        ObjectNode request=validateConfigAndRequest(authority,config);
        ObjectNode params=baseParams(request,node,config);
        ObjectNode task=db.mapper().createObjectNode();
        String input=WorkbenchJson.text(authority.get("userInput"),Integer.MAX_VALUE,"task_params_mismatch");
        task.put("userTaskSha256",CanonicalJsonV3.sha256(WorkbenchBytes.encode(input)));
        task.set("goal",node.get("goal"));
        task.set("params",params);
        return task;
    }

    public String renderFixedNodeTask(ObjectNode fixedTask){return "WB_TASK_V2\n"+CanonicalJsonV3.text(fixedTask);}

    /** Builds the owned fixed frame (messages + policy tools) and its JCS SHA-256 digest without future unit/raw/parent inputs. */
    public FixedFrame buildFixedFrame(ObjectNode authority,ObjectNode node,ObjectNode config,String promptText,ArrayNode skills,String nodePolicyKind){
        String systemText=renderSystemPromptAndSkills(promptText,skills);
        String fixedTaskText=renderFixedNodeTask(fixedNodeTask(authority,node,config));
        ArrayNode fixedMessages=db.mapper().createArrayNode();
        fixedMessages.add(db.mapper().createObjectNode().put("role","system").put("content",systemText));
        fixedMessages.add(db.mapper().createObjectNode().put("role","user").put("content",fixedTaskText));
        ArrayNode fixedTools=toolsForPolicyKind(db.mapper(),nodePolicyKind);
        ObjectNode frameNode=db.mapper().createObjectNode();
        frameNode.set("messages",fixedMessages);
        frameNode.set("tools",fixedTools);
        return new FixedFrame(fixedMessages,fixedTools,CanonicalJsonV3.hash(frameNode));
    }

    public Mapped fromOwnedRequestNodeAndUnit(ObjectNode authority,ObjectNode node,ObjectNode unit,ObjectNode config){
        ObjectNode request=validateConfigAndRequest(authority,config);
        ObjectNode params=baseParams(request,node,config);
        ArrayNode actual=db.mapper().createArrayNode();int source=0;for(var raw:unit.path("rawSourceBindings")){if(raw.path("sourceIndex").asInt()!=source)throw WorkbenchException.fail("input_proof_mismatch");ObjectNode route=db.mapper().createObjectNode();route.put("kind","raw_fact");route.put("sourceIndex",source++);actual.add(route);}int parent=0;for(var edge:unit.path("parentEdges")){if(edge.path("bindingIndex").asInt()!=parent)throw WorkbenchException.fail("input_proof_mismatch");ObjectNode route=db.mapper().createObjectNode();route.put("kind","summary_parent");route.put("bindingIndex",parent++);route.set("outputSchemaVersion",edge.get("outputSchemaVersion"));actual.add(route);}params.set("unitRoutes",actual);ObjectNode task=db.mapper().createObjectNode();String input=WorkbenchJson.text(authority.get("userInput"),Integer.MAX_VALUE,"task_params_mismatch");task.put("userTaskSha256",CanonicalJsonV3.sha256(WorkbenchBytes.encode(input)));task.set("goal",node.get("goal"));task.set("params",params);return new Mapped(params,task);
    }

    private ObjectNode validateConfigAndRequest(ObjectNode authority,ObjectNode config){
        WorkbenchJson.exact(config,"configSchemaVersion","configHash","taskSchemaVersion","promptVersion","pieceInstructionVersion","outputSchemaVersion","outputLanguage","visibilityPolicyVersion","outputLimitPolicyVersion");ObjectNode configBody=config.deepCopy();configBody.remove("configHash");if(!"wb-safe-config-v1".equals(config.path("configSchemaVersion").asText())||!"wb-task-2".equals(config.path("taskSchemaVersion").asText())||!"wb-piece-render-v2".equals(config.path("pieceInstructionVersion").asText())||!CanonicalJsonV3.hash(configBody).equals(WorkbenchJson.hash(config.get("configHash"))))throw WorkbenchException.fail("task_params_mismatch");
        ObjectNode request=WorkbenchJson.object(authority.get("taskRequest"),"task_params_mismatch");WorkbenchJson.exact(request,"requestSchemaVersion","operationType","goals","historyMode","mediaPolicy","options");if(!"wb-task-request-v1".equals(request.path("requestSchemaVersion").asText())||!"metadata_only".equals(request.path("mediaPolicy").asText()))throw WorkbenchException.fail("task_params_mismatch");ObjectNode options=WorkbenchJson.object(request.get("options"),"task_params_mismatch");
        if (options.has("reasoningEffort")) {
            WorkbenchJson.exact(options,"visibility","maxOutputTokens","temperature","maxIterations","collaborationEnabled","webSearchEnabled","reasoningEffort");
            WorkbenchJson.enumValue(options.get("reasoningEffort"),java.util.Set.of("none","minimal","low","medium","high","xhigh","max"),"task_params_mismatch");
        } else {
            WorkbenchJson.exact(options,"visibility","maxOutputTokens","temperature","maxIterations","collaborationEnabled","webSearchEnabled");
        }
        WorkbenchJson.enumValue(options.get("visibility"),java.util.Set.of("PRIVATE_ONLY","PUBLISH_TO_CHAT"),"task_params_mismatch");if(!options.path("maxOutputTokens").isNull())WorkbenchJson.integer(options.get("maxOutputTokens"),1,Integer.MAX_VALUE,"task_params_mismatch");WorkbenchJson.integer(options.get("maxIterations"),1,32,"task_params_mismatch");if(!options.path("temperature").isNull()&&(!options.path("temperature").isNumber()||!Double.isFinite(options.path("temperature").doubleValue())||options.path("temperature").doubleValue()<0||options.path("temperature").doubleValue()>2)||!options.path("collaborationEnabled").isBoolean()||!options.path("webSearchEnabled").isBoolean())throw WorkbenchException.fail("task_params_mismatch");
        return request;
    }

    private ObjectNode baseParams(ObjectNode request,ObjectNode node,ObjectNode config){
        ObjectNode params=db.mapper().createObjectNode();params.put("paramsSchemaVersion","wb-task-params-v2");for(String key:new String[]{"operationType","goals","historyMode","mediaPolicy","options"})params.set(key,request.get(key));params.set("language",config.get("outputLanguage"));params.set("nodeRole",node.get("role"));params.set("readScope",node.get("readScope"));ArrayNode logical=db.mapper().createArrayNode();int ordinal=0;for(var input:node.path("inputRefs")){ObjectNode route=(ObjectNode)input.deepCopy();if("node_result".equals(route.path("kind").asText())){route.remove("nodeId");route.put("bindingIndex",ordinal++);}logical.add(route);}params.set("inputRoutes",logical);return params;
    }
    public ObjectNode descriptor(ObjectNode unit,ArrayNode raw,ArrayNode orderedParents,int output){ObjectNode d=db.mapper().createObjectNode();d.set("unitKind",unit.get("unitKind"));d.set("unitRole",unit.get("unitRole"));d.set("orderedSources",raw);d.set("orderedParents",orderedParents);d.put("actualOutputLimit",output);return d;}
    public String render(Mapped mapped,ObjectNode descriptor){return "WB_TASK_V2\n"+CanonicalJsonV3.text(mapped.task())+"\nWB_UNIT_V2\n"+CanonicalJsonV3.text(descriptor);}
    public String renderSystemPromptAndSkills(String promptText,ArrayNode skills){
        if(promptText==null||promptText.length()>65536||skills==null||skills.size()>32)throw WorkbenchException.fail("task_params_mismatch");
        String previous="";long previousVersion=-1;
        for(var skill:skills){
            WorkbenchJson.exact(skill,"skillId","version","text","textSha256");
            String id=WorkbenchJson.id(skill.get("skillId"));
            WorkbenchJson.integer(skill.get("version"),1,Long.MAX_VALUE,"task_params_mismatch");
            String text=WorkbenchJson.text(skill.get("text"),32768,"task_params_mismatch");
            if(!WorkbenchCrypto.sha(text).equals(WorkbenchJson.hash(skill.get("textSha256"))))throw WorkbenchException.fail("task_params_mismatch");
            long version=skill.path("version").asLong();
            int order=id.compareTo(previous);
            if(order<0||order==0&&version<=previousVersion)throw WorkbenchException.fail("task_params_mismatch");
            previous=id;previousVersion=version;
        }
        return promptText+"\nWB_SKILLS_V1\n"+CanonicalJsonV3.text(skills);
    }
    public String systemText(ObjectNode resolved){WorkbenchJson.keys(resolved,java.util.Set.of("promptText","skills","modelSettings","modelSettingsHash","toolSchemaHash","providerId","providerAdapter","model","profileVersion","promptSha256","skillsHash","configHash","outputLimitPolicyVersion","actualOutputLimit","nodeId","taskInputHash"),java.util.Set.of("promptText","skills","modelSettings","toolSchemaHash","actualOutputLimit"));String prompt=WorkbenchJson.text(resolved.get("promptText"),65536,"task_params_mismatch");ArrayNode skills=WorkbenchJson.array(resolved.get("skills"),32,"task_params_mismatch");return renderSystemPromptAndSkills(prompt,skills);}
}
