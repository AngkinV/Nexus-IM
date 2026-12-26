"""SOURCE_ONLY deterministic Java-shaped fixtures; tests are not executed in this batch.

Exercises the pure callable consumer/producer, not an authenticated transport,
ordinary _drive, Scope issuer, real runtime/three Ports, RunStore/ledger or model.
All fixture receipt IDs/provider metadata are synthetic. No completed/cache/usage
claim follows from them. Existing facts/budget tests and their assertions are untouched.
"""
from __future__ import annotations

import copy
import hashlib
import json
from dataclasses import replace
from datetime import datetime, timedelta, timezone

import pytest

from app.efficiency.jcs import jcs_bytes, jcs_sha256, jcs_text
from app.efficiency.results import json_bytes
from app.efficiency.workbench_budget import ESTIMATION_METHOD, fixed_frame_digest, semantic_budget_hash
from app.efficiency.workbench_source_evidence import (
    FRAME_KEYS, PROOF_KEYS, SOURCE_REF_KEYS, InputIngredients, ReadBinding,
    SourceEvidenceError, SourceRef, body_ack_material, build_input_material,
    consume_body_ack, consume_page, consume_page_ack, consume_part,
    inline_ack_material, parse_source_ref, render_piece_instruction,
    render_system_text, verify_input_material,
)

BODY = "甲🙂Z"  # 3 + 4 + 1 UTF-8 bytes, no UTF-16/code-point byte-offset guessing.
BASE_MS = 1_796_126_400_000  # Java LocalDateTime.of(2026,12,1,12,0).toInstant(UTC).
USER_INPUT = "Keep literal run=keep and nonce=keep, without normalization."


def sha(value: bytes | str) -> str:
    return hashlib.sha256(value.encode("utf-8") if isinstance(value, str) else value).hexdigest()


def binding(**changes) -> ReadBinding:
    values = dict(actor_user_id=7, session_id="session_1", run_id="run_1", manifest_id="mf_1",
                  authorization_partition_hash="a" * 64, snapshot_id="sn_1", snapshot_seq=1,
                  reader_id="reader_1", page_request_id="page_1", chat_id=12, watermark=100,
                  append_version=1, mutation_version=1, storage_zone="UTC", timezone="Asia/Shanghai",
                  from_inclusive_ms=None, to_exclusive_ms=None, limit=20, max_result_bytes=65536)
    values.update(changes)
    return ReadBinding(**values)


def message(message_id=4, *, agent=False, body=BODY, partial=False, sender=7, name="Alice", timestamp=None) -> dict:
    timestamp = timestamp or f"2026-12-01T12:00:{message_id:02d}Z"
    value = dict(messageId=message_id, chatId=12, timestamp=timestamp, createdAt=timestamp,
                 senderId=None if agent else sender, senderName=None if agent else name,
                 messageType="text", contentRevision=1, messageRevision=8, content=None if partial else body,
                 bodySha256=sha(body), totalBytes=len(body.encode("utf-8")), originalContentBytes=len(body.encode("utf-8")),
                 bodyComplete=not partial, previewBytes=0, receiptId=f"mr_{message_id}")
    if agent:
        value.update(author={"type": "AGENT", "id": "7"}, authorDisplayName="Agent Seven")
    return value


def sized(value: dict) -> dict:
    value["resultBytes"] = 0
    for _ in range(8):
        size = len(json_bytes(value))
        if value["resultBytes"] == size:
            return value
        value["resultBytes"] = size
    raise AssertionError("synthetic fixture size did not converge")


def iso_ms(value: int | None) -> str | None:
    return None if value is None else (datetime(1970, 1, 1, tzinfo=timezone.utc) + timedelta(milliseconds=value)).isoformat().replace("+00:00", "Z")


def page_payload(messages=None, *, capture=None, more=False) -> dict:
    capture = capture or binding()
    messages = [message(5, agent=True), message(4)] if messages is None else copy.deepcopy(messages)
    pending = next((m for m in messages if not m["bodyComplete"]), None)
    pending_ref = None if pending is None else {key: pending[key] for key in ("messageId", "contentRevision", "bodySha256", "totalBytes")}
    if pending_ref is not None:
        pending_ref["partCursor"] = None
    read = len(messages) + int(more)
    return sized(dict(pageVersion=2, snapshotId=capture.snapshot_id,
                      sourceVersion={"appendVersion": capture.append_version, "mutationVersion": capture.mutation_version},
                      snapshotSeq=capture.snapshot_seq, readerId=capture.reader_id, pageRequestId=capture.page_request_id,
                      chatId=capture.chat_id, watermark=capture.watermark, storageTimeZone=capture.storage_zone, timezone=capture.timezone,
                      window={"startAt": iso_ms(capture.from_inclusive_ms), "endAt": iso_ms(capture.to_exclusive_ms), "semantics": "[startAt,endAt)"},
                      messages=messages, readCount=read, returnedCount=len(messages), truncatedCount=read - len(messages),
                      probeCount=int(read > capture.limit), contentTruncatedCount=int(pending is not None), hasMore=more or pending is not None,
                      pageProgress={"hasMoreMessages": more, "nextPageCursor": "tk_next" if more and pending is None else None},
                      bodyProgress={"hasPendingBody": pending is not None, "pendingBodyPart": pending_ref,
                                    "resumeCursorAfterBody": None, "completionProofId": None}))


def coverage(*, processed=0, pending=0, completed=0, known=False, capture=None) -> dict:
    capture = capture or binding()
    value = dict(eligibleTextMessages=processed if known else None, allSourceRows=processed if known else None,
                 excludedRecalledMessages=0, unprocessedMediaMessages=0, excludedUnreadableSourceRows=0,
                 processedTextMessages=processed, pendingBodyParts=pending, bodiesComplete=pending == 0,
                 completedPages=completed, scanComplete=known, countKnown=known, sourceConsistent=True,
                 sourceRechecks=3, completedChunks=0, pendingChunks=0, scanProofs=[])
    if known:
        value["scanProofs"] = [dict(chatId=capture.chat_id, snapshotId=capture.snapshot_id, scanId="sc_1", terminalCursorHash=jcs_sha256(None))]
    return value


def ack_payload(page, requested=None, complete_ids=None, *, proofs=None, page_complete=None, state=3) -> dict:
    requested = [fact.message_id for fact in page.facts if fact.body is not None] if requested is None else list(requested)
    complete_ids = requested if complete_ids is None else list(complete_ids)
    proofs = {message: f"mc_{message}" for message in complete_ids} if proofs is None else proofs
    complete = len(complete_ids) == len(page.facts)
    return dict(accepted=True, ackedMessageIds=requested,
                completionProofs=[dict(messageId=message, contentRevision=page.fact(message).content_revision, completionProofId=proofs[message]) for message in complete_ids],
                pageCompleteProofId=("pc_1" if complete else None) if page_complete is None else page_complete,
                stateVersion=state, coverage=coverage(processed=len(complete_ids), pending=int(page.pending_message_id is not None and page.pending_message_id not in complete_ids),
                                                       completed=int(complete), capture=page.binding))


def receive(messages=None):
    capture = binding(); page = consume_page(page_payload(messages, capture=capture), capture)
    ids = [fact.message_id for fact in page.facts]
    receipt = consume_page_ack(page, ack_payload(page), binding=capture, requested_ids=ids)
    return page, receipt.received_facts


def part_payload(page, start, content, next_cursor, *, receipt=None) -> dict:
    fact = page.fact(page.pending_message_id)
    length = len(content.encode("utf-8")); end = start + length
    return dict(readerId=page.binding.reader_id, pageRequestId=page.binding.page_request_id, receiptId=receipt or f"pt_{start}",
                messageId=fact.message_id, chatId=fact.chat_id, snapshotId=page.binding.snapshot_id, snapshotSeq=page.binding.snapshot_seq,
                contentRevision=fact.content_revision, sha256=fact.body_sha256, totalBytes=fact.total_bytes,
                startByte=start, endByte=end, partBytes=length, content=content, contentSha256=sha(content),
                nextPartCursor=next_cursor, complete=end == fact.total_bytes)


def body_ack(assembly, *, completion=None, resume=None) -> dict:
    final = assembly.last_end == assembly.fact.total_bytes
    return dict(accepted=True, ackedThroughByte=assembly.last_end, bodyComplete=final,
                completionProofId=("bc_5" if final else None) if completion is None else completion,
                resumeCursorAfterBody=resume, hasMoreMessages=assembly.page.has_more_messages)


def scope() -> dict:
    return dict(chatIds=[12], contactUserIds=[9], fromInclusiveMs=None, toExclusiveMs=None,
                timeZone="Asia/Shanghai", visibilityPolicyVersion="wb-visible-text-v1")


def ingredients(raw_count, *, source_binding=None, parents=(), parent_bindings=(), unit_kind="piece", unit_role="piece") -> InputIngredients:
    read_scope = scope()
    options = dict(visibility="PRIVATE_ONLY", maxOutputTokens=512, temperature=None, maxIterations=6, collaborationEnabled=False, webSearchEnabled=False)
    params = dict(paramsSchemaVersion="wb-task-params-v2", operationType="ASSISTANT_CHAT", goals=["summary"], historyMode="day7",
                  mediaPolicy="metadata_only", options=options, language="auto", nodeRole="summary", readScope=read_scope,
                  inputRoutes=[dict(kind="corpus", readScope=copy.deepcopy(read_scope)), dict(kind="user_task", taskSha256=sha(USER_INPUT))],
                  unitRoutes=[dict(kind="raw_fact", sourceIndex=i) for i in range(raw_count)] +
                             [dict(kind="summary_parent", bindingIndex=i, outputSchemaVersion=parent["outputSchemaVersion"]) for i, parent in enumerate(parents)])
    task = dict(userTaskSha256=sha(USER_INPUT), goal="Keep literal goal run=keep / nonce=keep", params=params)
    skills = [dict(skillId="skill_1", version=1, text="Use received facts.", textSha256=sha("Use received facts."))]
    prompt = "Synthetic captured prompt"
    # Literal TaskSemanticMapper fixed rendering: fixed params omit future unitRoutes.
    system = prompt + "\nWB_SKILLS_V1\n" + jcs_text(skills)
    fixed_task = copy.deepcopy(task); del fixed_task["params"]["unitRoutes"]
    tools = [dict(name=name, kind="workbench_mcp_read") for name in ("get_chat_coverage", "get_chat_history_page", "get_chat_message_part")] if raw_count else []
    fixed = [dict(role="system", content=system), dict(role="user", content="WB_TASK_V2\n" + jcs_text(fixed_task))]
    budget = dict(schemaVersion="wb-budget-material-v1", providerId=50, providerAdapter="openai-compatible", model="gpt-synthetic",
                  profileId="11", profileVersion="3", policyVersion="synthetic-policy-v1", inputCapSource="explicit_policy", outputCapSource="explicit_policy",
                  requestedOutputMode="explicit", estimationMethod=ESTIMATION_METHOD, totalEstimateBudgetTokens=4096, reservedOutputTokens=512,
                  fixedFrameEstimatedTokens=512, effectiveInputEstimateCapacity=3072, fixedFrameDeductedOnce=True, fixedFrameDigest=fixed_frame_digest(fixed, tools))
    settings = {"temperature": 0.2}
    settings_hash = jcs_sha256(dict(schemaVersion="wb-model-settings-budget-v1", modelSettings=settings, semanticBudgetHash=semantic_budget_hash(budget)))
    return InputIngredients(task=task, user_task_text=USER_INPUT, prompt_text=prompt, skills=skills, unit_kind=unit_kind, unit_role=unit_role,
                            unit_route_hash="b" * 64, effective_scope_identity=read_scope, parent_result_bindings=list(parent_bindings), parent_semantics=list(parents),
                            model_settings=settings, tool_schemas=tools, tool_schema_hash=jcs_sha256(tools), model_settings_hash=settings_hash,
                            semantic_budget_binding=budget, actual_output_limit=512, source_binding=source_binding)


def raw_binding(index, fact, start=0, end=None) -> dict:
    return dict(sourceIndex=index, logicalInputRefIndex=0, source=fact.source_ref(start, end).to_dict())


def build_pair(*, typed=True):
    page, received = receive() if typed else receive([message(4)])
    raw = [raw_binding(0, page.fact(5)), raw_binding(1, page.fact(4), 3, 7), raw_binding(2, page.fact(4), 0, 3)] if typed else [raw_binding(0, page.fact(4))]
    owned = ingredients(len(raw), source_binding=page.binding)
    return page, received, raw, owned, build_input_material(raw, received, owned)


def test_user_fields_and_agent_null_typed_same_numeric_id_remain_distinct():
    page, received = receive()
    agent, user = page.facts
    assert (agent.sender_id, agent.sender_name, agent.author_type, agent.author_id, agent.author_display_name) == (None, None, "AGENT", "7", "Agent Seven")
    assert (user.sender_id, user.sender_name, user.author_type, user.author_id) == (7, "Alice", "USER", "7")
    assert (agent.author_type, agent.author_id) != (user.author_type, user.author_id)
    assert received[0].body == BODY.encode("utf-8")
    assert set(inline_ack_material(page)[0]) == {"receiptId", "messageId", "contentRevision", "bodySha256", "utf8Bytes"}
    assert set(agent.source_ref().to_dict()) == SOURCE_REF_KEYS
    assert "author" not in agent.source_ref().to_dict()
    assert page.binding.timezone == "Asia/Shanghai" and agent.timestamp_ms == BASE_MS + 5000


def test_legacy_user_null_name_and_full_positive_long_sender_are_not_fake_zero():
    maximum = (1 << 63) - 1
    page, received = receive([message(4, sender=maximum, name=None)])
    assert page.fact(4).sender_id == maximum
    assert page.fact(4).author_id == str(maximum)
    assert page.fact(4).sender_name is None
    owned = ingredients(1, source_binding=page.binding)
    with pytest.raises(SourceEvidenceError):
        build_input_material([raw_binding(0, page.fact(4))], received, owned)  # Java JCS rejects unsafe binary64 integers; never rounds.
    empty, received_empty = receive([message(4, body="", name=None)])
    assert received_empty[0].body == b""
    material = build_input_material([raw_binding(0, empty.fact(4))], received_empty, ingredients(1, source_binding=empty.binding))
    assert material.frame["orderedFacts"][0]["senderNameSha256"] == sha("")


def test_missing_broken_author_and_invoker_role_or_zero_substitution_are_rejected():
    cases = []
    for sender in (0, False, 7.0):
        value = message(4); value["senderId"] = sender; cases.append(value)
    for field in ("author", "authorDisplayName", "senderId", "senderName"):
        value = message(5, agent=True); del value[field]; cases.append(value)
    for author in (None, {}, {"type": "USER", "id": "7"}, {"type": "AGENT", "id": 7}, {"type": "AGENT", "id": ""},
                   {"type": "AGENT", "id": "bad/id"}, {"type": "AGENT", "id": "7", "role": "summary"}):
        value = message(5, agent=True); value["author"] = author; cases.append(value)
    for display in (None, "", " \t\n"):
        value = message(5, agent=True); value["authorDisplayName"] = display; cases.append(value)
    for field, value in (("senderId", 7), ("senderName", "Invoker"), ("invokingUserId", 7), ("agentId", "summary"), ("role", "summary")):
        m = message(5, agent=True); m[field] = value; cases.append(m)
    m = message(4); m["author"] = {"type": "USER", "id": "7"}; cases.append(m)
    for invalid in cases:
        with pytest.raises(SourceEvidenceError):
            consume_page(page_payload([invalid]), binding())
    legitimate = message(5, agent=True); legitimate["authorDisplayName"] = "\u00a0"
    assert consume_page(page_payload([legitimate]), binding()).fact(5).author_display_name == "\u00a0"  # Java String.isBlank compatibility.


def test_unknown_page_version_fields_legacy_shape_and_quantity_forgery_do_not_fallback():
    for version in (1, 3, "2", True):
        value = page_payload(); value["pageVersion"] = version
        with pytest.raises(SourceEvidenceError):
            consume_page(sized(value), binding())
    for field in ("scopeConfirmed", "summary_context", "readWatermark", "completed", "writeAuthorization"):
        value = page_payload(); value[field] = True
        with pytest.raises(SourceEvidenceError):
            consume_page(sized(value), binding())
    for field, replacement in (("readCount", 0), ("returnedCount", 1), ("truncatedCount", 1), ("probeCount", 1), ("hasMore", True), ("contentTruncatedCount", 1)):
        value = page_payload(); value[field] = replacement
        with pytest.raises(SourceEvidenceError):
            consume_page(sized(value), binding())
    value = page_payload(); value["window"]["semantics"] = "[start,end)"
    with pytest.raises(SourceEvidenceError):
        consume_page(sized(value), binding())
    value = page_payload(); del value["pageVersion"]; value["nextCursor"] = None
    with pytest.raises(SourceEvidenceError):
        consume_page(sized(value), binding())
    assert consume_page(page_payload([], capture=binding()), binding()).facts == ()


def test_boundary_source_versions_bytes_order_and_storage_offset_are_checked():
    capture = binding(from_inclusive_ms=BASE_MS + 4000, to_exclusive_ms=BASE_MS + 5000)
    assert consume_page(page_payload([message(4)], capture=capture), capture).fact(4).timestamp_ms == capture.from_inclusive_ms
    with pytest.raises(SourceEvidenceError):
        consume_page(page_payload([message(5)], capture=capture), capture)
    for field, replacement in (("snapshotId", "other_snapshot"), ("readerId", "other_reader"), ("chatId", 13), ("watermark", 101), ("snapshotSeq", True)):
        value = page_payload(); value[field] = replacement
        with pytest.raises(SourceEvidenceError):
            consume_page(sized(value), binding())
    value = page_payload(); value["sourceVersion"]["mutationVersion"] = 2
    with pytest.raises(SourceEvidenceError):
        consume_page(sized(value), binding())
    for field, replacement in (("content", "changed"), ("bodySha256", "0" * 64), ("totalBytes", 9), ("originalContentBytes", 9),
                               ("previewBytes", 1), ("messageType", "image"), ("createdAt", "2026-12-01T12:00:05Z")):
        invalid = message(4); invalid[field] = replacement
        with pytest.raises(SourceEvidenceError):
            consume_page(page_payload([invalid]), binding())
    value = page_payload(); value["resultBytes"] = 1
    with pytest.raises(SourceEvidenceError):
        consume_page(value, binding())
    with pytest.raises(SourceEvidenceError):
        consume_page(page_payload(), binding(max_result_bytes=128))
    for messages in ([message(4), message(5, agent=True)], [message(4), message(4)]):
        with pytest.raises(SourceEvidenceError):
            consume_page(page_payload(messages), binding())
    bad = message(4, timestamp="2026-12-01T12:00:04+08:00")
    with pytest.raises(SourceEvidenceError):
        consume_page(page_payload([bad]), binding())  # Output time is storage-zone offset, not the scope UI timezone.
    ambiguous = message(4, timestamp="2026-11-01T01:30:00-04:00")
    capture = binding(storage_zone="America/New_York")
    with pytest.raises(SourceEvidenceError):
        consume_page(page_payload([ambiguous], capture=capture), capture)


def test_replay_rejects_self_consistent_body_revision_author_name_and_run_changes():
    payload = page_payload(); capture = binding(); original = consume_page(payload, capture)
    assert consume_page(copy.deepcopy(payload), capture, previous=original) == original
    variants = []
    for field, replacement in (("author", {"type": "AGENT", "id": "8"}), ("authorDisplayName", "Changed Agent"), ("messageRevision", 9), ("contentRevision", 2)):
        value = copy.deepcopy(payload); value["messages"][0][field] = replacement; variants.append(value)
    value = copy.deepcopy(payload); changed = message(5, agent=True, body="changed"); value["messages"][0] = changed; variants.append(value)
    value = copy.deepcopy(payload); changed = message(5, body=BODY); value["messages"][0] = changed; variants.append(value)  # Same numeric ID cannot erase AGENT.
    for value in variants:
        with pytest.raises(SourceEvidenceError):
            consume_page(sized(value), capture, previous=original)
    with pytest.raises(SourceEvidenceError):
        consume_page(payload, replace(capture, run_id="run_2"), previous=original)


def test_inline_ack_requires_correlated_proof_ids_and_preserves_partial_and_unknown_coverage():
    capture = binding(); page = consume_page(page_payload(), capture)
    assert len(inline_ack_material(page)) == 2
    first_payload = ack_payload(page, [5], [5])
    first = consume_page_ack(page, first_payload, binding=capture, requested_ids=[5])
    assert first.page_complete_proof_id is None and len(first.received_facts) == 1
    assert json.loads(first.coverage_json)["eligibleTextMessages"] is None
    assert json.loads(first.coverage_json)["allSourceRows"] is None
    second_payload = ack_payload(page, [4], [5, 4], state=4)
    second = consume_page_ack(page, second_payload, binding=capture, requested_ids=[4], previous=first)
    assert second.page_complete_proof_id == "pc_1" and len(second.received_facts) == 2
    assert consume_page_ack(page, second_payload, binding=capture, requested_ids=[4], previous=second) == second
    for mutation in (lambda a: a.update(ackedMessageIds=[4]), lambda a: a.update(completionProofs=[]),
                     lambda a: a["completionProofs"][0].update(completionProofId=None),
                     lambda a: a["completionProofs"][0].update(contentRevision=2), lambda a: a.update(extra=True)):
        wrong = copy.deepcopy(first_payload); mutation(wrong)
        with pytest.raises(SourceEvidenceError):
            consume_page_ack(page, wrong, binding=capture, requested_ids=[5])
    wrong = copy.deepcopy(second_payload); wrong["completionProofs"][0]["completionProofId"] = "changed_proof"
    with pytest.raises(SourceEvidenceError):
        consume_page_ack(page, wrong, binding=capture, requested_ids=[4], previous=second)
    wrong = copy.deepcopy(second_payload); wrong["pageCompleteProofId"] = "changed_page_proof"
    with pytest.raises(SourceEvidenceError):
        consume_page_ack(page, wrong, binding=capture, requested_ids=[4], previous=second)
    with pytest.raises(SourceEvidenceError):
        consume_page_ack(page, first_payload, binding=replace(capture, run_id="other_run"), requested_ids=[5])


def test_inline_ack_and_page_ack_reject_non_strict_or_duplicate_message_ids():
    capture = binding(); page = consume_page(page_payload(), capture)
    assert [item["messageId"] for item in inline_ack_material(page, (4, 5))] == [4, 5]
    payload = ack_payload(page, [5], [5])
    invalid_cases = (
        [{"messageId": 5}], [5, {"messageId": 4}],
        [[5]], [5, [4]],
        [True], [False],
        ["5"],
        [5.0],
        [None],
        [0], [-1],
        [5, 5], (5, 4, 5),
    )
    for invalid_ids in invalid_cases:
        with pytest.raises(SourceEvidenceError) as inline_error:
            inline_ack_material(page, invalid_ids)
        assert inline_error.value.reason == "body_proof_invalid"
        with pytest.raises(SourceEvidenceError) as ack_error:
            consume_page_ack(page, payload, binding=capture, requested_ids=invalid_ids)
        assert ack_error.value.reason == "body_proof_invalid"


def test_utf8_parts_need_predecessor_ack_whole_sha_and_final_completion_proof():
    capture = binding(); page = consume_page(page_payload([message(5, agent=True, partial=True)]), capture)
    assert page.pending_message_id == 5 and inline_ack_material(page) == []
    first_payload = part_payload(page, 0, "甲", "tk_3")
    first = consume_part(page, first_payload, binding=capture, cursor=None, max_part_bytes=4, max_body_bytes=8)
    assert first.data == "甲".encode("utf-8")
    assert "assembledBodySha256" not in body_ack_material(first)
    with pytest.raises(SourceEvidenceError):
        first.received_fact()
    middle_payload = part_payload(page, 3, "🙂", "tk_7")
    with pytest.raises(SourceEvidenceError):
        consume_part(page, middle_payload, binding=capture, cursor="tk_3", max_part_bytes=4, max_body_bytes=8, assembly=first)
    first = consume_body_ack(first, body_ack(first), binding=capture, receipt_id=first.last_receipt_id)
    assert consume_part(page, first_payload, binding=capture, cursor=None, max_part_bytes=4, max_body_bytes=8, assembly=first) == first
    middle = consume_part(page, middle_payload, binding=capture, cursor="tk_3", max_part_bytes=4, max_body_bytes=8, assembly=first)
    middle = consume_body_ack(middle, body_ack(middle), binding=capture, receipt_id=middle.last_receipt_id)
    final = consume_part(page, part_payload(page, 7, "Z", None), binding=capture, cursor="tk_7", max_part_bytes=4, max_body_bytes=8, assembly=middle)
    assert final.data == BODY.encode("utf-8") and body_ack_material(final)["assembledBodySha256"] == sha(BODY)
    with pytest.raises(SourceEvidenceError):
        final.received_fact()  # EOF/complete=True is not a receive ACK.
    missing = body_ack(final); missing["completionProofId"] = None
    with pytest.raises(SourceEvidenceError):
        consume_body_ack(final, missing, binding=capture, receipt_id=final.last_receipt_id)
    done = consume_body_ack(final, body_ack(final), binding=capture, receipt_id=final.last_receipt_id)
    assert done.received_fact().fact.author_type == "AGENT" and done.received_fact().body == BODY.encode("utf-8")
    assert consume_body_ack(done, body_ack(done), binding=capture, receipt_id=done.last_receipt_id) == done
    changed = body_ack(done); changed["completionProofId"] = "other_completion"
    with pytest.raises(SourceEvidenceError):
        consume_body_ack(done, changed, binding=capture, receipt_id=done.last_receipt_id)
    with pytest.raises(SourceEvidenceError):
        consume_body_ack(final, body_ack(final), binding=capture, receipt_id="foreign_receipt")
    with pytest.raises(SourceEvidenceError):
        consume_part(page, first_payload, binding=capture, cursor=None, max_part_bytes=4, max_body_bytes=7)


def test_partial_shape_gaps_body_changes_and_binding_changes_do_not_issue_received_facts():
    capture = binding(); partial = page_payload([message(5, agent=True, partial=True)])
    for mutate in (lambda p: p["bodyProgress"].update(hasPendingBody=False),
                   lambda p: p["bodyProgress"]["pendingBodyPart"].update(contentRevision=2),
                   lambda p: p["messages"][0].update(content="preview"), lambda p: p["messages"][0].update(bodyComplete=True)):
        bad = copy.deepcopy(partial); mutate(bad)
        with pytest.raises(SourceEvidenceError):
            consume_page(sized(bad), capture)
    page = consume_page(partial, capture)
    for mutate in (lambda p: p.update(startByte=1), lambda p: p.update(partBytes=1), lambda p: p.update(complete=True),
                   lambda p: p.update(sha="0" * 64), lambda p: p.update(contentSha256="0" * 64), lambda p: p.update(snapshotSeq=2),
                   lambda p: p.update(author={"type": "AGENT", "id": "7"}), lambda p: p.update(nextPartCursor=None)):
        bad = part_payload(page, 0, "甲", "tk_3"); mutate(bad)
        with pytest.raises(SourceEvidenceError):
            consume_part(page, bad, binding=capture, cursor=None, max_part_bytes=4, max_body_bytes=8)
    first = consume_part(page, part_payload(page, 0, "甲", "tk_3"), binding=capture, cursor=None, max_part_bytes=4, max_body_bytes=8)
    first = consume_body_ack(first, body_ack(first), binding=capture, receipt_id=first.last_receipt_id)
    with pytest.raises(SourceEvidenceError):
        consume_part(page, part_payload(page, 3, "🙂X", None), binding=capture, cursor="tk_3", max_part_bytes=8, max_body_bytes=8, assembly=first)
    with pytest.raises(SourceEvidenceError):
        consume_part(page, part_payload(page, 3, "🙂", "tk_7"), binding=replace(capture, run_id="other_run"), cursor="tk_3", max_part_bytes=4, max_body_bytes=8, assembly=first)
    with pytest.raises(SourceEvidenceError):
        replace(first, data=b"bad", last_end=3)


def test_whole_body_receipt_and_inline_receipt_are_distinct_before_page_completion():
    capture = binding(); page = consume_page(page_payload([message(6), message(5, agent=True, partial=True)], more=True), capture)
    assembled = consume_part(page, part_payload(page, 0, BODY, None), binding=capture, cursor=None, max_part_bytes=8, max_body_bytes=8)
    assembled = consume_body_ack(assembled, body_ack(assembled), binding=capture, receipt_id=assembled.last_receipt_id)
    assert assembled.resume_cursor_after_body is None  # Other inline ACK is still outstanding; never invent a next page cursor.
    body_received = assembled.received_fact()
    ack = ack_payload(page, [6], [6, 5], proofs={6: "mc_6", 5: body_received.completion_proof_id})
    receipt = consume_page_ack(page, ack, binding=capture, requested_ids=[6], known_facts=[body_received])
    assert receipt.page_complete_proof_id == "pc_1"
    assert receipt.received_facts[1].completion_proof_id == "bc_5"
    assert page.next_page_cursor is None  # Original page is immutable; continuation belongs to Java read-state/ACK.


def test_source_ref_has_only_six_keys_and_utf8_empty_slice_cannot_split_a_codepoint():
    page, received = receive([message(4)])
    full = page.fact(4).source_ref().to_dict()
    assert parse_source_ref(full).to_dict() == full
    for field in ("author", "senderId", "receiptId", "snapshotId", "revision", "readWatermark"):
        with pytest.raises(SourceEvidenceError):
            parse_source_ref({**full, field: 1})
    fact = received[0]
    assert fact.slice(page.fact(4).source_ref(0, 3)) == "甲".encode("utf-8")
    assert fact.slice(page.fact(4).source_ref(3, 7)) == "🙂".encode("utf-8")
    assert fact.slice(page.fact(4).source_ref(0, 0)) == b""
    for start, end in ((1, 1), (1, 2), (3, 4), (0, 9)):
        with pytest.raises(SourceEvidenceError):
            fact.slice(page.fact(4).source_ref(start, end))
    with pytest.raises(SourceEvidenceError):
        fact.slice(replace(page.fact(4).source_ref(), content_revision=2))


def test_typed_frame_and_proof_match_java_field_by_field_and_canonical_source_order():
    page, received, raw, owned, material = build_pair()
    sources = [entry["source"] for entry in raw]
    # Literal Java TaskSemanticMapper.render/SystemText contract, independent of the new renderer functions.
    system = owned.prompt_text + "\nWB_SKILLS_V1\n" + jcs_text(list(owned.skills))
    descriptor = dict(unitKind="piece", unitRole="piece", orderedSources=sources, orderedParents=[], actualOutputLimit=512)
    instruction = "WB_TASK_V2\n" + jcs_text(dict(owned.task)) + "\nWB_UNIT_V2\n" + jcs_text(descriptor)
    expected_facts = []
    for ref, sender, name, author_type, actor_id, display, at, content in (
            (sources[2], 7, "Alice", "USER", "7", "Alice", BASE_MS + 4000, "甲"),
            (sources[1], 7, "Alice", "USER", "7", "Alice", BASE_MS + 4000, "🙂"),
            (sources[0], None, None, "AGENT", "7", "Agent Seven", BASE_MS + 5000, BODY)):
        expected_facts.append({**ref, "contentSha256": sha(content), "senderId": sender, "timestampMs": at,
                               "senderNameSha256": sha(name or ""), "author": {"type": author_type, "id": actor_id}, "authorDisplayNameSha256": sha(display)})
    expected_frame = dict(frameSchemaVersion="wb-input-frame-v3", unitKind="piece", unitRole="piece", task=dict(owned.task),
                          systemPromptSha256=sha(system), pieceInstructionSha256=sha(instruction), orderedFacts=expected_facts,
                          orderedParentSummaries=[], toolSchemaHash=owned.tool_schema_hash, modelSettings=dict(owned.model_settings), actualOutputLimit=512,
                          effectiveScopeIdentity=dict(owned.effective_scope_identity), mediaPolicy="metadata_only", language="auto")
    expected_proof = dict(proofSchemaVersion="wb-input-proof-v4", unitRouteHash=owned.unit_route_hash, unitParentBindingsHash=jcs_sha256([]),
                          safeTaskParams=owned.task["params"], userTaskSha256=sha(USER_INPUT), goalAndParamsHash=jcs_sha256(dict(goal=owned.task["goal"], params=owned.task["params"])),
                          systemPromptSha256=sha(system), pieceInstructionVersion="wb-piece-render-v2", pieceInstructionSha256=sha(instruction),
                          toolSchemaHash=owned.tool_schema_hash, modelSettingsHash=owned.model_settings_hash, actualOutputLimit=512,
                          orderedSourceIndexes=[2, 1, 0], orderedParents=[], modelInputSemanticHash=jcs_sha256(expected_frame))
    assert material.frame == expected_frame and set(material.frame) == FRAME_KEYS
    assert material.proof == expected_proof and set(material.proof) == PROOF_KEYS
    assert material.frame_json == jcs_bytes(expected_frame) and material.proof_json == jcs_bytes(expected_proof)
    assert material.system_text == system and material.piece_instruction == instruction
    assert render_system_text(owned.prompt_text, owned.skills) == system
    assert render_piece_instruction(owned.task, "piece", "piece", sources, [], 512) == instruction
    assert material.ordered_contents == ("甲", "🙂", BODY)
    assert material.completion_proof_ids == ("mc_4", "mc_5")
    assert material.verification_fields()["sourceMembers"] == sources
    assert material.verification_fields()["readerId"] == page.binding.reader_id
    assert verify_input_material(expected_frame, expected_proof, raw_bindings=raw, received_facts=received, ingredients=owned) == material
    assert "Keep literal goal run=keep / nonce=keep" == material.frame["task"]["goal"]
    assert "agentId" not in material.frame and "usage" not in material.frame and "completed" not in material.verification_fields()
    detached = material.frame; detached["orderedFacts"][0]["senderId"] = 0
    assert material.frame["orderedFacts"][0]["senderId"] == 7


def test_user_only_v2_does_not_silently_gain_author_fields_or_accept_v4_labels():
    _, received, raw, owned, material = build_pair(typed=False)
    assert material.frame["frameSchemaVersion"] == "wb-input-frame-v2" and material.proof["proofSchemaVersion"] == "wb-input-proof-v3"
    fact = material.frame["orderedFacts"][0]
    assert set(fact) == SOURCE_REF_KEYS | {"contentSha256", "senderId", "timestampMs", "senderNameSha256"}
    assert fact["senderId"] == 7 and fact["senderNameSha256"] == sha("Alice")
    frame, proof = material.frame, material.proof
    frame["frameSchemaVersion"] = "wb-input-frame-v3"; proof["proofSchemaVersion"] = "wb-input-proof-v4"
    frame["orderedFacts"][0].update(author={"type": "USER", "id": "7"}, authorDisplayNameSha256=sha("Alice"))
    proof["modelInputSemanticHash"] = jcs_sha256(frame)
    with pytest.raises(SourceEvidenceError):
        verify_input_material(frame, proof, raw_bindings=raw, received_facts=received, ingredients=owned)
    with pytest.raises(TypeError):
        build_input_material(raw, received, owned, typed=True)  # There is deliberately no client bool/version-selection argument.


def test_recomputed_candidate_hash_cannot_hide_zero_empty_author_unknown_fields_or_order():
    _, received, raw, owned, material = build_pair()
    cases = []
    for replacement in (0, 7):
        frame = material.frame; frame["orderedFacts"][2]["senderId"] = replacement; cases.append(frame)
    for replacement in (None, {}, {"type": "USER", "id": "7"}):
        frame = material.frame; frame["orderedFacts"][2]["author"] = replacement; cases.append(frame)
    frame = material.frame; del frame["orderedFacts"][2]["authorDisplayNameSha256"]; cases.append(frame)
    frame = material.frame; frame["orderedFacts"][0]["role"] = "summary"; cases.append(frame)
    frame = material.frame; frame["frameSchemaVersion"] = "wb-input-frame-v2"; cases.append(frame)
    for frame in cases:
        proof = material.proof; proof["modelInputSemanticHash"] = jcs_sha256(frame)
        with pytest.raises(SourceEvidenceError):
            verify_input_material(frame, proof, raw_bindings=raw, received_facts=received, ingredients=owned)
    for key, value in (("orderedSourceIndexes", [0, 1, 2]), ("pieceInstructionVersion", "wb-piece-render-v3"), ("proofSchemaVersion", "wb-input-proof-v99")):
        proof = material.proof; proof[key] = value
        with pytest.raises(SourceEvidenceError):
            verify_input_material(material.frame, proof, raw_bindings=raw, received_facts=received, ingredients=owned)
    with pytest.raises(SourceEvidenceError):
        verify_input_material({**material.frame, "completed": True}, material.proof, raw_bindings=raw, received_facts=received, ingredients=owned)


def test_missing_receipts_body_source_or_author_changes_fail_fresh_input_comparison():
    _, received, raw, owned, material = build_pair()
    with pytest.raises(SourceEvidenceError):
        build_input_material(raw, received[:1], owned)  # Required USER source is missing; no dropping.
    changed_ref = copy.deepcopy(raw); changed_ref[0]["source"]["contentRevision"] = 2
    with pytest.raises(SourceEvidenceError):
        build_input_material(changed_ref, received, owned)
    changed = replace(received[0], fact=replace(received[0].fact, author_id="8"))
    with pytest.raises(SourceEvidenceError):
        verify_input_material(material.frame, material.proof, raw_bindings=raw, received_facts=[changed, received[1]], ingredients=owned)
    changed = replace(received[0], fact=replace(received[0].fact, author_display_name="Changed Agent"))
    with pytest.raises(SourceEvidenceError):
        verify_input_material(material.frame, material.proof, raw_bindings=raw, received_facts=[changed, received[1]], ingredients=owned)
    with pytest.raises(SourceEvidenceError):
        replace(received[0], body=b"other body")
    with pytest.raises(SourceEvidenceError):
        replace(received[0], completion_proof_id="")
    with pytest.raises(SourceEvidenceError):
        build_input_material(raw, received, replace(owned, source_binding=replace(owned.source_binding, run_id="other_run")))
    with pytest.raises(SourceEvidenceError):
        build_input_material(raw, received, replace(owned, source_binding=replace(owned.source_binding, mutation_version=2)))


def test_owned_scope_task_skills_tools_settings_and_budget_are_not_client_permissions():
    _, received, raw, owned, _ = build_pair()
    variants = []
    narrower = copy.deepcopy(owned.effective_scope_identity); narrower["toExclusiveMs"] = BASE_MS + 5000
    task = copy.deepcopy(owned.task); task["params"]["readScope"] = narrower; task["params"]["inputRoutes"][0]["readScope"] = narrower
    variants.append(replace(owned, task=task, effective_scope_identity=narrower))
    task = copy.deepcopy(owned.task); task["params"]["inputRoutes"][0]["readScope"]["chatIds"] = [12, 13]
    variants.append(replace(owned, task=task))
    task = copy.deepcopy(owned.task); task["params"]["paramsSchemaVersion"] = "wb-task-params-v3"; variants.append(replace(owned, task=task))
    task = copy.deepcopy(owned.task); task["params"]["scopeConfirmed"] = True; variants.append(replace(owned, task=task))
    task = copy.deepcopy(owned.task); task["userTaskSha256"] = "0" * 64; variants.append(replace(owned, task=task))
    skills = copy.deepcopy(list(owned.skills)); skills[0]["text"] = "Changed skill"; variants.append(replace(owned, skills=skills))
    tools = copy.deepcopy(list(owned.tool_schemas)); tools[0]["apiKey"] = "synthetic-not-a-credential"; variants.append(replace(owned, tool_schemas=tools))
    variants += [replace(owned, model_settings={"temperature": None}), replace(owned, model_settings={"temperature": False}),
                 replace(owned, model_settings_hash="0" * 64), replace(owned, actual_output_limit=513), replace(owned, actual_output_limit=0),
                 replace(owned, source_binding=None), replace(owned, unit_kind="root")]
    budget = dict(owned.semantic_budget_binding); budget["providerId"] = None; variants.append(replace(owned, semantic_budget_binding=budget))
    budget = dict(owned.semantic_budget_binding); budget["ownerUserId"] = 7; variants.append(replace(owned, semantic_budget_binding=budget))
    for invalid in variants:
        with pytest.raises(SourceEvidenceError):
            build_input_material(raw, received, invalid)
    assert owned.task["params"]["options"]["temperature"] is None  # Do not fill unknown/request-auto values with zero.
    assert owned.model_settings == {"temperature": 0.2}


def test_parent_only_uses_v2_and_same_java_semantic_triples_and_full_binding_hash():
    parents = [dict(outputSchemaVersion="wb-summary-1", semanticPayloadSha256=sha("summary from typed source"), stableSourceRefsHash=jcs_sha256([]))]
    bindings = [dict(bindingIndex=0, edgeKind="internal_unit", logicalInputRefIndex=None, producerNodeId="summary_0", producerSummaryNodeId="parent_1",
                     producerUnitRouteHash="c" * 64, resultRef={"refVersion": 1, "refKind": "run_summary", "ledgerOwnerId": "ledger_1", "resultId": "result_1"}, receiptDigest="d" * 64)]
    owned = ingredients(0, parents=parents, parent_bindings=bindings, unit_kind="block", unit_role="merge")
    material = build_input_material([], [], owned)
    assert material.frame["frameSchemaVersion"] == "wb-input-frame-v2" and material.proof["proofSchemaVersion"] == "wb-input-proof-v3"
    assert material.frame["orderedFacts"] == [] and material.reader_id is None
    assert material.frame["orderedParentSummaries"] == parents
    assert material.proof["orderedParents"] == [{**parents[0], "bindingIndex": 0}]
    assert material.proof["unitParentBindingsHash"] == jcs_sha256(bindings)
    assert "producerNodeId" not in material.frame["orderedParentSummaries"][0]
    assert material.verification_fields()["parentResultBindings"] == bindings
    with pytest.raises(SourceEvidenceError):
        build_input_material([], [], replace(owned, parent_semantics=[]))
    with pytest.raises(SourceEvidenceError):
        build_input_material([], [], replace(owned, parent_semantics=[{**parents[0], "author": {"type": "AGENT", "id": "7"}}]))
    assert verify_input_material(material.frame, material.proof, raw_bindings=[], received_facts=[], ingredients=owned) == material
