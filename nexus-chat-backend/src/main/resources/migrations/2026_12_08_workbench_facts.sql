-- Frozen T1 workbench facts/unit metadata migration. Never run by the static author.
ALTER TABLE messages ADD COLUMN content_revision BIGINT NOT NULL DEFAULT 1;
UPDATE messages SET content_revision=1 WHERE content_revision IS NULL OR content_revision<1;

-- Workbench v2 / unit route v2. Source only; apply with the separately authorized migration.
CREATE TABLE IF NOT EXISTS agent_scope_candidate_cursor (
    cursor_id CHAR(32) NOT NULL PRIMARY KEY,
    actor_user_id BIGINT NOT NULL,
    query_hash CHAR(64) NOT NULL,
    type VARCHAR(8) NOT NULL,
    page_limit INT NOT NULL,
    sort_version VARCHAR(16) NOT NULL,
    directory_version CHAR(64) NOT NULL,
    last_type VARCHAR(8),
    last_empty_rank TINYINT,
    last_name_key VARCHAR(256),
    last_id BIGINT,
    created_at DATETIME(3) NOT NULL,
    expires_at DATETIME(3) NOT NULL,
    INDEX ix_cand_actor_exp(actor_user_id,
    expires_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS agent_fact_chat_versions (
    chat_id BIGINT NOT NULL PRIMARY KEY,
    append_version BIGINT NOT NULL DEFAULT 0,
    mutation_version BIGINT NOT NULL DEFAULT 0,
    last_message_id BIGINT NOT NULL DEFAULT 0,
    deleted BOOLEAN NOT NULL DEFAULT FALSE,
    updated_at DATETIME(3) NOT NULL
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS agent_workbench_manifest (
    manifest_id VARCHAR(64) NOT NULL PRIMARY KEY,
    actor_user_id BIGINT NOT NULL,
    session_id VARCHAR(64) NOT NULL,
    run_id VARCHAR(64) NOT NULL,
    scope_identity_hash CHAR(64) NOT NULL,
    state VARCHAR(24) NOT NULL,
    job_status VARCHAR(24) NOT NULL,
    source_rechecks INT NOT NULL DEFAULT 0,
    model_calls INT NOT NULL DEFAULT 0,
    tool_calls INT NOT NULL DEFAULT 0,
    active_ms BIGINT NOT NULL DEFAULT 0,
    epochs INT NOT NULL DEFAULT 0,
    job_steps INT NOT NULL DEFAULT 0,
    created_at DATETIME(3) NOT NULL,
    expires_at DATETIME(3) NOT NULL,
    metadata_json LONGTEXT NOT NULL,
    UNIQUE KEY uq_wb_run(actor_user_id,
    run_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS agent_workbench_manifest_chat (
    manifest_id VARCHAR(64) NOT NULL,
    chat_id BIGINT NOT NULL,
    boundary_watermark BIGINT NOT NULL,
    boundary_from DATETIME(3),
    boundary_to DATETIME(3),
    boundary_created_at DATETIME(3) NOT NULL,
    source_run_id VARCHAR(64) NOT NULL,
    latest_snapshot_seq BIGINT NOT NULL,
    PRIMARY KEY(manifest_id,
    chat_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS agent_workbench_snapshot (
    snapshot_id VARCHAR(64) NOT NULL PRIMARY KEY,
    manifest_id VARCHAR(64) NOT NULL,
    chat_id BIGINT NOT NULL,
    snapshot_seq BIGINT NOT NULL,
    actor_user_id BIGINT NOT NULL,
    session_id VARCHAR(64) NOT NULL,
    run_id VARCHAR(64) NOT NULL,
    scope_key CHAR(64) NOT NULL,
    session_generation BIGINT NOT NULL,
    binding_version BIGINT NOT NULL,
    authorization_version BIGINT NOT NULL,
    boundary_watermark BIGINT NOT NULL,
    boundary_from DATETIME(3),
    boundary_to DATETIME(3),
    storage_zone VARCHAR(128) NOT NULL,
    append_version BIGINT NOT NULL,
    mutation_version BIGINT NOT NULL,
    state VARCHAR(16) NOT NULL,
    created_at DATETIME(3) NOT NULL,
    expires_at DATETIME(3) NOT NULL,
    metadata_json LONGTEXT NOT NULL,
    UNIQUE KEY uq_wb_snapshot(manifest_id,
    chat_id,
    snapshot_seq)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS agent_workbench_control_permit (
    control_permit_id VARCHAR(64) NOT NULL PRIMARY KEY,
    control_definition_id VARCHAR(64) NOT NULL,
    manifest_id VARCHAR(64) NOT NULL,
    actor_user_id BIGINT NOT NULL,
    run_id VARCHAR(64) NOT NULL,
    attempt_id VARCHAR(64) NOT NULL,
    accepted_meta_receipt_id VARCHAR(64) NOT NULL,
    control_projection_id VARCHAR(64) NOT NULL,
    authority_version BIGINT NOT NULL,
    state VARCHAR(16) NOT NULL,
    expires_at DATETIME(3) NOT NULL,
    metadata_json LONGTEXT NOT NULL,
    UNIQUE KEY uq_control_run(run_id,
    attempt_id,
    control_definition_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS agent_workbench_node_projection (
    projection_id VARCHAR(64) NOT NULL PRIMARY KEY,
    corpus_view_id VARCHAR(64) NOT NULL,
    actor_user_id BIGINT NOT NULL,
    run_id VARCHAR(64) NOT NULL,
    attempt_id VARCHAR(64) NOT NULL,
    runtime_node_id VARCHAR(64) NOT NULL,
    child_scope_key CHAR(64) NOT NULL,
    validated_child_scope_json LONGTEXT NOT NULL,
    child_semantic_scope_hash CHAR(64) NOT NULL,
    read_policy_hash CHAR(64) NOT NULL,
    authorization_partition_hash CHAR(64) NOT NULL,
    projection_kind VARCHAR(16) NOT NULL,
    projection_version BIGINT NOT NULL,
    accepted_meta_receipt_id VARCHAR(64) NOT NULL,
    policy_json LONGTEXT NOT NULL,
    owned_node_json LONGTEXT NOT NULL,
    safe_runtime_json LONGTEXT NOT NULL,
    state VARCHAR(16) NOT NULL,
    expires_at DATETIME(3) NOT NULL,
    metadata_json LONGTEXT NOT NULL,
    UNIQUE KEY uq_projection(corpus_view_id,
    runtime_node_id,
    attempt_id,
    child_scope_key)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS agent_workbench_fact_view (
    view_id VARCHAR(64) NOT NULL PRIMARY KEY,
    manifest_id VARCHAR(64) NOT NULL,
    actor_user_id BIGINT NOT NULL,
    environment_id VARCHAR(64),
    parent_semantic_scope_hash CHAR(64) NOT NULL,
    snapshot_set_hash CHAR(64) NOT NULL,
    view_hash CHAR(64) NOT NULL,
    view_version BIGINT NOT NULL,
    state VARCHAR(16) NOT NULL,
    expires_at DATETIME(3) NOT NULL,
    UNIQUE KEY uq_fact_view(manifest_id,
    snapshot_set_hash,
    parent_semantic_scope_hash)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS agent_fact_chunk_catalog (
    catalog_id VARCHAR(64) NOT NULL PRIMARY KEY,
    chat_id BIGINT NOT NULL,
    ordinal BIGINT NOT NULL,
    lower_id_exclusive BIGINT NOT NULL,
    upper_id_inclusive BIGINT NOT NULL,
    sealed BOOLEAN NOT NULL,
    member_count INT NOT NULL,
    catalog_version BIGINT NOT NULL,
    source_state VARCHAR(16) NOT NULL,
    updated_at DATETIME(3) NOT NULL,
    UNIQUE KEY uq_catalog(chat_id,
    ordinal)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS agent_fact_chunk_member (
    catalog_id VARCHAR(64) NOT NULL,
    message_id BIGINT NOT NULL,
    member_ordinal INT NOT NULL,
    tombstone BOOLEAN NOT NULL,
    content_revision BIGINT NOT NULL,
    PRIMARY KEY(catalog_id,
    message_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS agent_manifest_chunk_ref (
    manifest_id VARCHAR(64) NOT NULL,
    snapshot_id VARCHAR(64) NOT NULL,
    catalog_id VARCHAR(64) NOT NULL,
    corpus_view_id VARCHAR(64) NOT NULL,
    parent_source_projection_hash CHAR(64) NOT NULL,
    catalog_version BIGINT NOT NULL,
    PRIMARY KEY(manifest_id,
    snapshot_id,
    catalog_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS agent_workbench_projection_chunk_ref (
    projection_id VARCHAR(64) NOT NULL,
    catalog_id VARCHAR(64) NOT NULL,
    allowed_member_hash CHAR(64) NOT NULL,
    projection_hash CHAR(64) NOT NULL,
    catalog_version BIGINT NOT NULL,
    projected_member_count INT NOT NULL,
    PRIMARY KEY(projection_id,
    catalog_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS agent_workbench_summary_node (
    corpus_view_id VARCHAR(64) NOT NULL,
    summary_identity_hash CHAR(64) NOT NULL,
    summary_node_id VARCHAR(64) NOT NULL,
    runtime_node_id VARCHAR(64) NOT NULL,
    producer_projection_id VARCHAR(64) NOT NULL,
    child_semantic_scope_hash CHAR(64) NOT NULL,
    node_identity_hash CHAR(64) NOT NULL,
    route_schema VARCHAR(32) NOT NULL,
    unit_definition_json LONGTEXT NOT NULL,
    unit_definition_hash CHAR(64) NOT NULL,
    unit_route_hash CHAR(64) NOT NULL,
    unit_kind VARCHAR(8) NOT NULL,
    unit_role VARCHAR(24) NOT NULL,
    unit_ordinal INT NOT NULL,
    logical_input_coverage_json TEXT NOT NULL,
    exports_catalog BOOLEAN NOT NULL,
    exports_logical BOOLEAN NOT NULL,
    input_hash CHAR(64),
    original_input_verification_id VARCHAR(64),
    source_catalog_ids_json TEXT NOT NULL,
    state VARCHAR(16) NOT NULL,
    result_ref LONGTEXT,
    receipt_digest CHAR(64),
    receipt_json LONGTEXT,
    logical_output_json LONGTEXT,
    node_version BIGINT NOT NULL,
    PRIMARY KEY(corpus_view_id,
    summary_identity_hash,
    summary_node_id),
    INDEX ix_unit_runtime(runtime_node_id,
    unit_route_hash)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS agent_fact_chunk_piece (
    piece_id VARCHAR(64) NOT NULL PRIMARY KEY,
    corpus_view_id VARCHAR(64) NOT NULL,
    summary_identity_hash CHAR(64) NOT NULL,
    runtime_node_id VARCHAR(64) NOT NULL,
    catalog_id VARCHAR(64) NOT NULL,
    piece_ordinal INT NOT NULL,
    summary_node_id VARCHAR(64) NOT NULL,
    producer_projection_id VARCHAR(64) NOT NULL,
    input_hash CHAR(64),
    state VARCHAR(16) NOT NULL,
    result_ref LONGTEXT,
    UNIQUE KEY uq_piece(corpus_view_id,
    summary_identity_hash,
    runtime_node_id,
    catalog_id,
    piece_ordinal)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS agent_fact_chunk_piece_source (
    piece_id VARCHAR(64) NOT NULL,
    source_ordinal INT NOT NULL,
    chat_id BIGINT NOT NULL,
    message_id BIGINT NOT NULL,
    content_revision BIGINT NOT NULL,
    body_sha256 CHAR(64) NOT NULL,
    start_byte BIGINT NOT NULL,
    end_byte BIGINT NOT NULL,
    total_bytes BIGINT NOT NULL,
    PRIMARY KEY(piece_id,
    source_ordinal)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS agent_fact_chunk_dependency (
    corpus_view_id VARCHAR(64) NOT NULL,
    summary_identity_hash CHAR(64) NOT NULL,
    input_node_id VARCHAR(64) NOT NULL,
    parent_node_id VARCHAR(64) NOT NULL,
    binding_index INT NOT NULL,
    edge_kind VARCHAR(16) NOT NULL,
    logical_input_ref_index INT,
    producer_unit_route_hash CHAR(64) NOT NULL,
    producer_input_hash CHAR(64) NOT NULL,
    output_schema_version VARCHAR(32) NOT NULL,
    depth INT NOT NULL,
    PRIMARY KEY(corpus_view_id,
    summary_identity_hash,
    input_node_id,
    parent_node_id),
    UNIQUE KEY uq_unit_binding(corpus_view_id,
    summary_identity_hash,
    input_node_id,
    binding_index)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS agent_workbench_summary_ancestor (
    corpus_view_id VARCHAR(64) NOT NULL,
    summary_identity_hash CHAR(64) NOT NULL,
    catalog_id VARCHAR(64) NOT NULL,
    ancestor_node_id VARCHAR(64) NOT NULL,
    depth INT NOT NULL,
    PRIMARY KEY(corpus_view_id,
    summary_identity_hash,
    catalog_id,
    ancestor_node_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS agent_workbench_read_state (
    manifest_id VARCHAR(64) NOT NULL,
    snapshot_id VARCHAR(64) NOT NULL,
    reader_id VARCHAR(64) NOT NULL,
    actor_user_id BIGINT NOT NULL,
    run_id VARCHAR(64) NOT NULL,
    chat_id BIGINT NOT NULL,
    authorization_partition_hash CHAR(64) NOT NULL,
    latest_page_request_id VARCHAR(64),
    input_cursor_hash CHAR(64),
    last_complete_position BIGINT,
    pending_message_id BIGINT,
    content_revision BIGINT,
    body_sha256 CHAR(64),
    total_bytes BIGINT,
    phase VARCHAR(16) NOT NULL,
    acked_through_byte BIGINT NOT NULL DEFAULT 0,
    completion_proof_id VARCHAR(64),
    resume_cursor_id VARCHAR(64),
    state_version BIGINT NOT NULL,
    metadata_json LONGTEXT NOT NULL,
    PRIMARY KEY(manifest_id,
    snapshot_id,
    reader_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS agent_workbench_page_receipt (
    receipt_id VARCHAR(64) NOT NULL PRIMARY KEY,
    reader_id VARCHAR(64) NOT NULL,
    page_request_id VARCHAR(64) NOT NULL,
    request_fingerprint CHAR(64) NOT NULL,
    snapshot_seq BIGINT NOT NULL,
    issued_message_refs LONGTEXT NOT NULL,
    inline_hashes LONGTEXT NOT NULL,
    acked_inline_refs LONGTEXT NOT NULL,
    inline_completion_proofs LONGTEXT NOT NULL,
    has_more_messages BOOLEAN NOT NULL,
    pending_ref LONGTEXT,
    issued_at DATETIME(3) NOT NULL,
    expires_at DATETIME(3) NOT NULL,
    metadata_json LONGTEXT NOT NULL,
    UNIQUE KEY uq_page_request(reader_id,
    page_request_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS agent_workbench_part_receipt (
    receipt_id VARCHAR(64) NOT NULL PRIMARY KEY,
    reader_id VARCHAR(64) NOT NULL,
    page_request_id VARCHAR(64) NOT NULL,
    snapshot_id VARCHAR(64) NOT NULL,
    message_id BIGINT NOT NULL,
    content_revision BIGINT NOT NULL,
    body_sha256 CHAR(64) NOT NULL,
    start_byte BIGINT NOT NULL,
    end_byte BIGINT NOT NULL,
    part_bytes INT NOT NULL,
    content_sha256 CHAR(64) NOT NULL,
    max_bytes INT NOT NULL,
    next_token_id VARCHAR(64),
    state VARCHAR(16) NOT NULL,
    acked_at DATETIME(3),
    ack_response_json LONGTEXT,
    UNIQUE KEY uq_part(reader_id,
    page_request_id,
    start_byte,
    max_bytes)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS agent_workbench_read_token (
    token_id VARCHAR(64) NOT NULL PRIMARY KEY,
    actor_user_id BIGINT NOT NULL,
    manifest_id VARCHAR(64) NOT NULL,
    snapshot_id VARCHAR(64) NOT NULL,
    reader_id VARCHAR(64) NOT NULL,
    page_request_id VARCHAR(64) NOT NULL,
    kind VARCHAR(8) NOT NULL,
    metadata_json LONGTEXT NOT NULL,
    expected_start BIGINT,
    after_position BIGINT,
    required_proof_id VARCHAR(64),
    expires_at DATETIME(3) NOT NULL
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS agent_workbench_scan_receipt (
    scan_id VARCHAR(64) NOT NULL,
    reader_id VARCHAR(64) NOT NULL,
    snapshot_id VARCHAR(64) NOT NULL,
    input_cursor VARCHAR(64),
    last_id BIGINT,
    visited_id_hash CHAR(64) NOT NULL,
    counts_json TEXT NOT NULL,
    terminal BOOLEAN NOT NULL,
    mutation_version BIGINT NOT NULL,
    scan_boundary_hash CHAR(64) NOT NULL,
    PRIMARY KEY(scan_id,
    snapshot_id,
    reader_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS agent_workbench_input_verification (
    verification_id VARCHAR(64) NOT NULL PRIMARY KEY,
    manifest_id VARCHAR(64) NOT NULL,
    actor_user_id BIGINT NOT NULL,
    run_id VARCHAR(64) NOT NULL,
    attempt_id VARCHAR(64) NOT NULL,
    runtime_node_id VARCHAR(64) NOT NULL,
    summary_node_id VARCHAR(64) NOT NULL,
    unit_route_hash CHAR(64) NOT NULL,
    unit_parent_bindings_hash CHAR(64) NOT NULL,
    step_id VARCHAR(64) NOT NULL,
    job_step_seq BIGINT NOT NULL,
    input_hash CHAR(64) NOT NULL,
    input_proof_digest CHAR(64) NOT NULL,
    receipt_json LONGTEXT NOT NULL,
    step_context_json LONGTEXT NOT NULL,
    cache_identity_json LONGTEXT NOT NULL,
    stable_source_refs_json LONGTEXT NOT NULL,
    source_reader_id VARCHAR(64),
    source_snapshot_id VARCHAR(64),
    expires_at DATETIME(3) NOT NULL,
    UNIQUE KEY uq_input(run_id,
    attempt_id,
    summary_node_id,
    step_id,
    input_hash)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS agent_workbench_internal_nonce (
    service VARCHAR(64) NOT NULL,
    audience VARCHAR(64) NOT NULL,
    nonce VARCHAR(128) NOT NULL,
    expires_at DATETIME(3) NOT NULL,
    PRIMARY KEY(service,
    audience,
    nonce)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS agent_summary_cache (
    environment_id VARCHAR(64) NOT NULL,
    actor_user_id BIGINT NOT NULL,
    cache_key CHAR(64) NOT NULL,
    cache_identity_json LONGTEXT NOT NULL,
    payload LONGTEXT NOT NULL,
    payload_sha256 CHAR(64) NOT NULL,
    payload_bytes INT NOT NULL,
    source_refs_json LONGTEXT NOT NULL,
    semantic_receipt_json LONGTEXT NOT NULL,
    producer_run_id VARCHAR(64) NOT NULL,
    created_at DATETIME(3) NOT NULL,
    last_used_at DATETIME(3) NOT NULL,
    expires_at DATETIME(3) NOT NULL,
    PRIMARY KEY(environment_id,
    actor_user_id,
    cache_key)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS agent_summary_cache_lease (
    environment_id VARCHAR(64) NOT NULL,
    actor_user_id BIGINT NOT NULL,
    cache_key CHAR(64) NOT NULL,
    owner_run_id VARCHAR(64),
    owner_call_id VARCHAR(64),
    owner_attempt_id VARCHAR(64),
    fingerprint CHAR(64),
    ledger_owner_id VARCHAR(64),
    fencing_token BIGINT NOT NULL,
    state VARCHAR(24) NOT NULL,
    acquired_at DATETIME(3),
    renewed_at DATETIME(3),
    expires_at DATETIME(3),
    reconcile_token_hash CHAR(64),
    contender_identity LONGTEXT,
    reconcile_expiry DATETIME(3),
    quota_reservation_id VARCHAR(64),
    metadata_json LONGTEXT,
    last_commit_operation_id VARCHAR(64),
    payload_sha256 CHAR(64),
    evidence_required BOOLEAN NOT NULL,
    PRIMARY KEY(environment_id,
    actor_user_id,
    cache_key)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS agent_summary_cache_lease_history (
    environment_id VARCHAR(64) NOT NULL,
    actor_user_id BIGINT NOT NULL,
    cache_key CHAR(64) NOT NULL,
    fencing_token BIGINT NOT NULL,
    owner_identity_json LONGTEXT NOT NULL,
    closing_state VARCHAR(24) NOT NULL,
    closure_proof_ref LONGTEXT,
    dispatch_evidence_json LONGTEXT,
    evidence_required BOOLEAN NOT NULL,
    closed_at DATETIME(3),
    PRIMARY KEY(environment_id,
    actor_user_id,
    cache_key,
    fencing_token)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS agent_workbench_fence_sequence (
    id INT NOT NULL PRIMARY KEY,
    fencing_token BIGINT NOT NULL
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS agent_workbench_lease (
    lease_id VARCHAR(64) NOT NULL PRIMARY KEY,
    kind VARCHAR(16) NOT NULL,
    manifest_id VARCHAR(64) NOT NULL,
    actor_user_id BIGINT NOT NULL,
    run_id VARCHAR(64) NOT NULL,
    attempt_id VARCHAR(64) NOT NULL,
    holder_id VARCHAR(128) NOT NULL,
    acquire_operation_id VARCHAR(64) NOT NULL,
    request_fingerprint CHAR(64) NOT NULL,
    metadata_json LONGTEXT NOT NULL,
    owner_token_hash CHAR(64) NOT NULL,
    lease_version BIGINT NOT NULL,
    state VARCHAR(16) NOT NULL,
    acquired_at DATETIME(3) NOT NULL,
    renewed_at DATETIME(3) NOT NULL,
    expires_at DATETIME(3) NOT NULL,
    UNIQUE KEY uq_lease_holder(manifest_id,
    kind,
    attempt_id,
    holder_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS agent_workbench_ref (
    manifest_id VARCHAR(64) NOT NULL,
    ref_kind VARCHAR(24) NOT NULL,
    ref_id VARCHAR(64) NOT NULL,
    holder_id VARCHAR(128) NOT NULL,
    lease_id VARCHAR(64) NOT NULL,
    actor_user_id BIGINT NOT NULL,
    run_id VARCHAR(64) NOT NULL,
    attempt_id VARCHAR(64) NOT NULL,
    ref_token_hash CHAR(64) NOT NULL,
    state VARCHAR(16) NOT NULL,
    pinned_until DATETIME(3) NOT NULL,
    metadata_json LONGTEXT,
    PRIMARY KEY(manifest_id,
    ref_kind,
    ref_id,
    holder_id,
    lease_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS agent_workbench_cache_quota (
    environment_id VARCHAR(64) NOT NULL,
    actor_user_id BIGINT NOT NULL,
    used_bytes BIGINT NOT NULL,
    used_entries BIGINT NOT NULL,
    reserved_bytes BIGINT NOT NULL,
    reserved_entries BIGINT NOT NULL,
    PRIMARY KEY(environment_id,
    actor_user_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS agent_workbench_cache_reservation (
    reservation_id VARCHAR(64) NOT NULL PRIMARY KEY,
    environment_id VARCHAR(64) NOT NULL,
    actor_user_id BIGINT NOT NULL,
    cache_key CHAR(64) NOT NULL,
    fencing_token BIGINT NOT NULL,
    reserved_bytes BIGINT NOT NULL,
    reserved_entries BIGINT NOT NULL,
    state VARCHAR(16) NOT NULL,
    UNIQUE KEY uq_reservation(environment_id,
    actor_user_id,
    cache_key,
    fencing_token)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS agent_workbench_cleanup_lease (
    lease_name VARCHAR(64) NOT NULL PRIMARY KEY,
    owner VARCHAR(64) NOT NULL,
    expires_at DATETIME(3) NOT NULL
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS agent_role_profiles (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    owner_user_id BIGINT NOT NULL,
    name VARCHAR(64) NOT NULL,
    role VARCHAR(16) NOT NULL,
    system_prompt TEXT NOT NULL,
    skill_ids_json LONGTEXT NOT NULL,
    provider_id BIGINT,
    enabled BOOLEAN NOT NULL,
    version BIGINT NOT NULL,
    created_at DATETIME(3) NOT NULL,
    updated_at DATETIME(3) NOT NULL,
    UNIQUE KEY uq_role_profile(owner_user_id,
    name)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

INSERT IGNORE INTO agent_workbench_fence_sequence(id,fencing_token) VALUES(1,0);

-- WB operation replay and authenticated cross-runtime owner/source metadata.
CREATE TABLE IF NOT EXISTS agent_workbench_operation_receipt (
 manifest_id VARCHAR(64) NOT NULL,actor_user_id BIGINT NOT NULL,run_id VARCHAR(64) NOT NULL,
 attempt_id VARCHAR(64) NOT NULL,runtime_node_id VARCHAR(64) NOT NULL,
 operation_kind VARCHAR(48) NOT NULL,operation_id VARCHAR(64) NOT NULL,request_sha256 CHAR(64) NOT NULL,
 response_json LONGTEXT NOT NULL,created_at DATETIME(3) NOT NULL,expires_at DATETIME(3) NOT NULL,
 PRIMARY KEY(manifest_id,attempt_id,runtime_node_id,operation_kind,operation_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
CREATE TABLE IF NOT EXISTS agent_workbench_ledger_owner (
 actor_user_id BIGINT NOT NULL,run_id VARCHAR(64) NOT NULL,ledger_owner_id VARCHAR(64) NOT NULL,
 store_identity_json LONGTEXT NOT NULL,accepted_meta_receipt_id VARCHAR(64) NOT NULL,
 registration_proof_json LONGTEXT NOT NULL,registered_at DATETIME(3) NOT NULL,expires_at DATETIME(3) NOT NULL,
 PRIMARY KEY(actor_user_id,run_id,ledger_owner_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
CREATE TABLE IF NOT EXISTS agent_workbench_summary_source_ref (
 manifest_id VARCHAR(64) NOT NULL,result_id VARCHAR(64) NOT NULL,source_index INT NOT NULL,
 source_ref_json TEXT NOT NULL,source_ref_sha256 CHAR(64) NOT NULL,
 PRIMARY KEY(manifest_id,result_id,source_index)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

INSERT IGNORE INTO agent_fact_chat_versions(chat_id,append_version,mutation_version,last_message_id,deleted,updated_at) SELECT c.id,0,0,COALESCE(MAX(m.id),0),FALSE,NOW(3) FROM chats c LEFT JOIN messages m ON m.chat_id=c.id GROUP BY c.id;
