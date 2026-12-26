package com.nexus.chat.service.agent.workbench;

import com.nexus.chat.repository.agent.WorkbenchStateRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import java.util.Map;

/** Called only inside the message/group writer's existing transaction. Read,
 * reactions and delivery never enter this owner, so old revision still advances.
 */
@Service
public final class WorkbenchFactVersionService {
    private final WorkbenchStateRepository db;
    public WorkbenchFactVersionService(WorkbenchStateRepository db){this.db=db;}
    public void appended(long chat,long message) {
        requireWriteTransaction();
        if(chat<1||message<1)throw new IllegalArgumentException("Persisted chat and message IDs required");
        db.update("INSERT INTO agent_fact_chat_versions(chat_id,append_version,mutation_version,last_message_id,deleted,updated_at) VALUES(?,1,0,?,FALSE,NOW(3)) "
                + "ON DUPLICATE KEY UPDATE append_version=append_version+1,last_message_id=GREATEST(last_message_id,VALUES(last_message_id)),updated_at=NOW(3)",chat,message);
    }
    public void mutated(long chat,long message,boolean deleted) {
        requireWriteTransaction();
        // The existing group deletion caller uses message=0; body edits/recalls require a persisted message.
        if(chat<1||message<0||message==0&&!deleted)throw new IllegalArgumentException("Persisted mutation target required");
        db.update("INSERT INTO agent_fact_chat_versions(chat_id,append_version,mutation_version,last_message_id,deleted,updated_at) VALUES(?,0,1,?,?,NOW(3)) "
                + "ON DUPLICATE KEY UPDATE mutation_version=mutation_version+1,deleted=(deleted OR VALUES(deleted)),updated_at=NOW(3)",chat,message,deleted);
        // This marks the exact owned catalog/summary dependency closure in the
        // same transaction. No payload read and no full-chat blanket cache hit.
        db.update("UPDATE agent_fact_chunk_catalog c JOIN agent_fact_chunk_member m ON m.catalog_id=c.catalog_id "
                + "SET c.catalog_version=c.catalog_version+1,c.source_state='dirty',c.updated_at=NOW(3) WHERE c.chat_id=? AND m.message_id=?",chat,message);
        db.update("UPDATE agent_workbench_summary_node s JOIN agent_workbench_summary_ancestor a ON a.ancestor_node_id=s.summary_node_id "
                + "AND a.corpus_view_id=s.corpus_view_id AND a.summary_identity_hash=s.summary_identity_hash "
                + "JOIN agent_fact_chunk_catalog c ON c.catalog_id=a.catalog_id JOIN agent_fact_chunk_member m ON m.catalog_id=c.catalog_id "
                + "SET s.state='dirty',s.node_version=s.node_version+1 WHERE c.chat_id=? AND m.message_id=? AND (JSON_CONTAINS(JSON_EXTRACT(s.unit_definition_json,'$.rawSourceBindings'),JSON_OBJECT('source',JSON_OBJECT('chatId',?,'messageId',?))) OR EXISTS(SELECT 1 FROM agent_workbench_input_verification i WHERE i.verification_id=s.original_input_verification_id AND JSON_CONTAINS(i.stable_source_refs_json,JSON_OBJECT('chatId',?,'messageId',?))) OR EXISTS(SELECT 1 FROM agent_fact_chunk_dependency d JOIN agent_workbench_input_verification i ON i.summary_node_id=d.parent_node_id AND i.unit_route_hash=d.producer_unit_route_hash AND i.input_hash=d.producer_input_hash AND JSON_UNQUOTE(JSON_EXTRACT(i.receipt_json,'$.corpusViewId'))=d.corpus_view_id WHERE d.corpus_view_id=s.corpus_view_id AND d.summary_identity_hash=s.summary_identity_hash AND d.input_node_id=s.summary_node_id AND JSON_CONTAINS(i.stable_source_refs_json,JSON_OBJECT('chatId',?,'messageId',?))))",chat,message,chat,message,chat,message,chat,message);
        if(deleted){
            db.update("UPDATE agent_fact_chunk_catalog SET source_state='deleted',catalog_version=catalog_version+1,updated_at=NOW(3) WHERE chat_id=?",chat);
            db.update("UPDATE agent_workbench_snapshot SET state='deleted' WHERE chat_id=?",chat);
            db.update("UPDATE agent_workbench_summary_node s JOIN agent_workbench_summary_ancestor a ON a.ancestor_node_id=s.summary_node_id "
                    + "AND a.corpus_view_id=s.corpus_view_id AND a.summary_identity_hash=s.summary_identity_hash JOIN agent_fact_chunk_catalog c ON c.catalog_id=a.catalog_id "
                    + "SET s.state='dirty',s.node_version=s.node_version+1 WHERE c.chat_id=?",chat);
        }
    }
    private static void requireWriteTransaction(){
        if(!TransactionSynchronizationManager.isActualTransactionActive()
                ||TransactionSynchronizationManager.isCurrentTransactionReadOnly()){
            throw new IllegalStateException("Fact versions require the message/group owner's existing write transaction");
        }
    }
    public Map<String,Object> current(long chat){
        Map<String,Object> row=db.row("SELECT chat_id,append_version,mutation_version,last_message_id,deleted FROM agent_fact_chat_versions WHERE chat_id=?",chat);
        if(row==null)throw WorkbenchException.unavailable("reader_config_invalid");
        return row;
    }
}
