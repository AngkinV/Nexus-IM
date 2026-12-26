package com.nexus.chat.repository.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.nexus.chat.service.agent.workbench.WorkbenchException;
import com.nexus.chat.service.agent.workbench.WorkbenchJson;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import java.util.List;
import java.util.Map;

/** Parameterized SQL over the frozen WB tables; all mutating owners use the
 * surrounding REQUIRED transaction. No connection to Python SQLite exists.
 */
@Repository
public class WorkbenchStateRepository {
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    public WorkbenchStateRepository(JdbcTemplate jdbc,ObjectMapper json){this.jdbc=jdbc;this.json=json;}
    public List<Map<String,Object>> rows(String sql,Object... args){return jdbc.queryForList(sql,args);}
    public Map<String,Object> row(String sql,Object... args){var rows=rows(sql,args);return rows.size()==1?rows.get(0):null;}
    public long number(String sql,Object... args){Long n=jdbc.queryForObject(sql,Long.class,args);return n==null?0:n;}
    public int update(String sql,Object... args){
        if(!TransactionSynchronizationManager.isActualTransactionActive())throw new IllegalStateException("WB write requires a transaction");
        return jdbc.update(sql,args);
    }
    public ObjectNode tree(Object value){
        if(!(value instanceof String))throw WorkbenchException.unavailable("reader_config_invalid");
        try{return WorkbenchJson.object(json.readTree((String)value),"not_object");}
        catch(java.io.IOException e){throw WorkbenchException.unavailable("reader_config_invalid");}
    }
    public String encode(Object value){try{return json.writeValueAsString(value);}catch(java.io.IOException e){throw new IllegalArgumentException("Invalid WB metadata",e);}}
    public ObjectMapper mapper(){return json;}
    public long now(){return number("SELECT CAST(UNIX_TIMESTAMP(NOW(3))*1000 AS UNSIGNED)");}
    public Map<String,Object> ownedRun(long actor,String session,String run){
        var row=row("SELECT payload_json,status FROM agent_run WHERE user_id=? AND session_id=? AND run_id=?",actor,session,run);
        if(row==null)throw WorkbenchException.denied("manifest_foreign");return row;
    }
}
