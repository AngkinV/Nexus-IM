package com.nexus.chat.service;

import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** One database row serializes pipeline commits; migration must seed it before use.
 * The lock is retained through commit, unlike Redis/auto-increment allocation.
 */
@Service
@org.springframework.context.annotation.DependsOn("messagePipelineSchemaInitializer")
@RequiredArgsConstructor
public class MessageRevisionService {
    private final JdbcTemplate jdbc;

    public void lock() {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Message pipeline requires a transaction");
        }
        jdbc.queryForObject("SELECT revision FROM message_pipeline_clock WHERE id = 1 FOR UPDATE", Long.class);
    }

    public long advance() {
        jdbc.update("UPDATE message_pipeline_clock SET revision = revision + 1 WHERE id = 1");
        return jdbc.queryForObject("SELECT revision FROM message_pipeline_clock WHERE id = 1", Long.class);
    }

    public long current() {
        return jdbc.queryForObject("SELECT revision FROM message_pipeline_clock WHERE id = 1", Long.class);
    }
}
