"""Thin DI consumers of owner modules; no permission, hash, pool or journal implementation.

Pass the actual app.scope/app.efficiency classes after owner integration. Missing
SDK dispatch, snapshot hydration and atomic journal hooks remain NotReady.
This module never imports a sibling worktree or creates a transport/session.
"""
from __future__ import annotations
import base64
import json
import inspect
import hashlib
import uuid
from dataclasses import dataclass, replace
from collections.abc import Callable
from contextlib import AsyncExitStack, aclosing
from datetime import datetime, timezone
from ..efficiency import workbench_source_evidence as source_evidence
from ..efficiency.workbench_transport import WorkbenchInputOwner, WorkbenchTransport, WorkbenchTransportError, WorkbenchMcpContext, WorkbenchResponse
from ..efficiency.jcs import jcs_bytes, jcs_sha256
from ..llm.base import LLMChunk
from ..scope import AuthorizedScope, ScopeClient, narrow_scope
from ..schemas import WorkbenchRunSnapshot
from ..mcp_tools import ToolExecutor
from ..checkpoint import RunStore, WorkbenchModelInput, WorkbenchSystemInput, WorkbenchCacheHit, WorkbenchRunOwner, WorkbenchRegistryError, ModelLifecycleError
from .contracts import NotReady
from .worker import scope_identity


class ScopeAdapter:
    def __init__(self, scope_module, client, child_selection, binding_parts):
        # child_selection supplies explicit trusted subsets, not model parameters.
        self.module, self.client = scope_module, client
        self.child_selection, self.binding_parts = child_selection, binding_parts

    def parsed(self, identity, scope):
        return self.module.AuthorizedScope.model_validate(scope).bind(
            int(identity['actorId']), identity['sessionId'], identity['runId'])

    async def narrow(self, identity, inherited, role):
        parent = self.parsed(identity, inherited)
        child = self.module.narrow_scope(parent, **self.child_selection(identity, role))
        return child.model_dump(mode='json')

    async def verify(self, identity, scope, role):
        await self.client.validate(self.parsed(identity, scope))
        return True

    def binding(self, state, node, scope):
        # Stable content identity, not the replaceable grant/authVersion. Owner
        # parts must include snapshot/schema/provenance/watermark identity.
        parts = self.binding_parts(state, node, scope)
        if parts is None:
            raise NotReady('Per-node snapshot/provenance binding unavailable')
        return json.dumps([state['identity']['runId'], state['inputVersion'],
                           state['input'], node['role'], scope_identity(scope), parts,
                           node['parentIds'], node['parentVersions'] if not node['parentIds'] else
                           {k: state['nodes'][k]['version'] for k in node['parentIds']}],
                          sort_keys=True, separators=(',', ':'))

    async def resume(self, state, current):
        parsed = self.parsed(state['identity'], current)
        # Delegates the frozen v1 rule. No scopehash or permission reimplementation.
        self.module.resume_scope({'scope': state.get('runScope', state['scope'])}, parsed)
        await self.client.validate(parsed)
        state['scope'] = parsed.model_dump(mode='json')  # keeps original runScope and commits


@dataclass(frozen=True)
class _WorkbenchManifestWitness(WorkbenchResponse):
    """The actual signed control response that opened this exact manifest."""
    control_response: WorkbenchResponse | None = None


class WorkbenchSourceAdapter:
    """Receive one fixed Java page through the existing T4 tool executor and ACK owners."""
    def __init__(self, transport: WorkbenchTransport, *, run_store: RunStore | None = None):
        self.transport = transport
        self.run_store = run_store

    async def open_manifest(self, caller_request, *, actor_user_id, trace_id, chat_ids, history_mode):
        confirmed = await self.transport.validate_control(
            caller_request, actor_user_id=actor_user_id, trace_id=trace_id)
        self.control_response = confirmed
        envelope = {
            **caller_request,
            'controlPermitId': confirmed.body['controlPermitId'],
            'controlProjectionId': confirmed.body['projectionId'],
            'authorityVersion': confirmed.body['authorityVersion'],
        }
        manifest = await self.transport.post(
'workbench/manifest/open',
            {**envelope, 'chats': [{ 'chatId': chat_id} for chat_id in chat_ids],
             'historyMode': history_mode},
            actor_user_id=actor_user_id, trace_id=trace_id, response_audience='workbench-source-receipt')
        manifest_chats = manifest.body['chats']
        if (manifest.body['manifestId'] != caller_request['manifestId']
                or not isinstance(manifest_chats, list) or len(manifest_chats) != len(chat_ids)):
            raise WorkbenchTransportError('manifest_snapshot_invalid')
        snapshot_ids = []
        returned_chat_ids = set()
        for chat in manifest_chats:
            if (not isinstance(chat, dict) or type(chat.get('chatId')) is not int
                    or not isinstance(chat.get('latestSnapshotId'), str)):
                raise WorkbenchTransportError('manifest_snapshot_invalid')
            returned_chat_ids.add(chat['chatId'])
            snapshot_ids.append(chat['latestSnapshotId'])
        if returned_chat_ids != set(chat_ids):
            raise WorkbenchTransportError('manifest_snapshot_invalid')
        await self.transport.post('workbench/manifest/validate',
                                  {**envelope, 'snapshotIds': snapshot_ids},
                                  actor_user_id=actor_user_id, trace_id=trace_id,
                                  response_audience='workbench-source-receipt')
        witnessed = _WorkbenchManifestWitness(manifest.body, manifest.raw_body, manifest.path, manifest.request_nonce,
            manifest.request_raw, manifest.headers, status_code=manifest.status_code,
            owned_input=manifest.owned_input, control_response=confirmed)
        return witnessed, tuple(snapshot_ids)


    @staticmethod
    def _time_ms(value):
        if value is None:
            return None
        moment = datetime.fromisoformat(value.replace('Z', '+00:00')).astimezone(timezone.utc)
        delta = moment - datetime(1970, 1, 1, tzinfo=timezone.utc)
        return delta.days * 86400000 + delta.seconds * 1000 + delta.microseconds // 1000

    def _envelope(self, caller_request, snapshot_id, *, snapshot_ids=None, **fields):
        request = caller_request
        return dict(actorUserId=request['actorUserId'], traceId=request['traceId'],
                    sessionId=request['sessionId'], runId=request['runId'], attemptId=request['attemptId'],
                    agentId=request['agentId'], nodeId=request['nodeId'], scope=request['scope'],
                    manifestId=request['manifestId'],
                    snapshotIds=[snapshot_id] if snapshot_ids is None else snapshot_ids, **fields)

    async def receive_page(self, executor, caller_context, *, snapshot_id, chat_id, max_body_bytes,
                           reader_id=None, page_request_id=None, cursor=None):
        caller_request = caller_context.caller_request
        if reader_id is None:
            reader_id = uuid.uuid4().hex
        if page_request_id is None:
            page_request_id = uuid.uuid4().hex
        actor, trace_id = caller_request['actorUserId'], caller_request['traceId']
        before = await self.transport.post(
            'workbench/facts/read-state',
            self._envelope(caller_request, snapshot_id, snapshotId=snapshot_id, readerId=reader_id),
            actor_user_id=actor, trace_id=trace_id, response_audience='workbench-source-receipt')
        page_payload, _ = await executor.execute('get_chat_history_page', {
            'chat_id': chat_id, 'snapshot_id': snapshot_id, 'reader_id': reader_id,
            'page_request_id': page_request_id, 'cursor': cursor, 'limit': 80, 'max_result_bytes': 65536})
        window = page_payload['window']
        source_version = page_payload['sourceVersion']
        binding = source_evidence.ReadBinding(
            actor_user_id=actor, session_id=caller_request['sessionId'], run_id=caller_request['runId'],
            manifest_id=caller_request['manifestId'],
            authorization_partition_hash=caller_context.authorization_partition_hash,
            snapshot_id=snapshot_id, snapshot_seq=page_payload['snapshotSeq'], reader_id=reader_id,
            page_request_id=page_request_id, chat_id=chat_id, watermark=page_payload['watermark'],
            append_version=source_version['appendVersion'], mutation_version=source_version['mutationVersion'],
            storage_zone=page_payload['storageTimeZone'], timezone=page_payload['timezone'],
            from_inclusive_ms=self._time_ms(window['startAt']), to_exclusive_ms=self._time_ms(window['endAt']),
            limit=80, max_result_bytes=65536, request_cursor=cursor)
        page = source_evidence.consume_page(page_payload, binding)
        requested_ids = [fact.message_id for fact in page.facts if fact.body is not None]
        inline_ack = await self.transport.post(
            'workbench/facts/page-ack',
            self._envelope(caller_request, snapshot_id, readerId=reader_id, pageRequestId=page_request_id,
                           proofs=source_evidence.inline_ack_material(page, requested_ids)),
            actor_user_id=actor, trace_id=trace_id, response_audience='workbench-source-receipt')
        inline = source_evidence.consume_page_ack(page, inline_ack.body, binding=binding,
                                                  requested_ids=requested_ids)
        received = list(inline.received_facts)
        if page.pending_message_id is not None:
            fact = page.fact(page.pending_message_id)
            cursor = None
            assembly = None
            while assembly is None or assembly.completion_proof_id is None:
                part, _ = await executor.execute('get_chat_message_part', {
                    'message_id': fact.message_id, 'snapshot_id': snapshot_id, 'reader_id': reader_id,
                    'page_request_id': page_request_id, 'body_sha256': fact.body_sha256,
                    'part_cursor': cursor, 'max_bytes': 4096})
                assembly = source_evidence.consume_part(
                    page, part, binding=binding, cursor=cursor, max_part_bytes=4096,
                    max_body_bytes=max_body_bytes, assembly=assembly)
                ack = await self.transport.post(
                    'workbench/facts/body-ack',
                    self._envelope(caller_request, snapshot_id, readerId=reader_id, pageRequestId=page_request_id,
                                   **source_evidence.body_ack_material(assembly)),
                    actor_user_id=actor, trace_id=trace_id,
                    response_audience='workbench-source-receipt')
                assembly = source_evidence.consume_body_ack(
                    assembly, ack.body, binding=binding, receipt_id=assembly.last_receipt_id)
                cursor = assembly.next_part_cursor
            received.append(assembly.received_fact())
        after = await self.transport.post(
            'workbench/facts/read-state',
            self._envelope(caller_request, snapshot_id, snapshotId=snapshot_id, readerId=reader_id),
            actor_user_id=actor, trace_id=trace_id, response_audience='workbench-source-receipt')
        return binding, page, tuple(received), before, after

    async def verify_input(self, caller_context, *, owner: WorkbenchInputOwner, ingredients, raw_bindings, received_facts, snapshot_ids, history_closure=None, executor=None, producer_unit=None):
        if self.run_store is None:
            raise NotReady("registered_run_store_route_missing")
        if producer_unit is None or owner.unit_route_raw != producer_unit.route_raw:
            raise NotReady("workbench_unit_producer_witness_not_provided")
        try:
            entered = await self.run_store.enter_workbench_step(self.transport, caller_context, owner)
            approved = await self.run_store.route_approved(entered)
        except (WorkbenchRegistryError, WorkbenchTransportError) as error:
            raise NotReady(error.reason) from None
        material = source_evidence.build_input_material(raw_bindings, received_facts, ingredients)
        frame, proof = material.frame, material.proof
        caller = approved.caller_request
        try:
            response = await self.transport.post(
                'workbench/summary-input/verify',
                self._envelope(caller, snapshot_ids[0], snapshot_ids=snapshot_ids,
                               verificationPhase=approved.verification_phase,
                               originalInputVerificationId=approved.original_input_verification_id,
                               unitKind=ingredients.unit_kind, summaryNodeId=approved.summary_node_id,
                               unitRouteHash=approved.unit_route_hash, stepContext=approved.step_context,
                               historyClosure=history_closure, **material.verification_fields()),
                actor_user_id=caller['actorUserId'], trace_id=caller['traceId'],
                response_audience='workbench-input-verification')
            receipt = response.body['receipt']
            if not isinstance(receipt, dict):
                raise NotReady('Java input verification receipt unavailable')
            self.transport.verify_signed_receipt('WBI1', receipt, 'receiptSignature')
        except WorkbenchTransportError as error:
            raise NotReady(error.reason) from None
        if response.body['verificationPhase'] != approved.verification_phase:
            raise NotReady('Java input verification phase mismatch')
        cache_identity = response.body.get('cacheIdentity')
        history_identity = response.body.get('historyIdentity')
        if not isinstance(cache_identity, dict):
            raise NotReady('workbench_cache_identity_not_provided')
        if receipt.get('cacheEligible') is True and (
                not isinstance(history_closure, dict) or not isinstance(history_identity, dict)
                or source_evidence.jcs_sha256(cache_identity) != receipt.get('cacheKey')):
            raise NotReady('workbench_history_source_closure_not_provided')
        if (receipt['actorUserId'] != caller['actorUserId'] or receipt['sessionId'] != caller['sessionId']
                or receipt['runId'] != caller['runId'] or receipt['attemptId'] != caller['attemptId']
                or receipt['agentId'] != caller['agentId'] or receipt['nodeId'] != caller['nodeId']
                or receipt['manifestId'] != caller['manifestId']
                or receipt['summaryNodeId'] != approved.summary_node_id
                or receipt['unitKind'] != ingredients.unit_kind
                or receipt['unitRouteHash'] != approved.unit_route_hash
                or receipt['inputProofDigest'] != source_evidence.jcs_sha256(proof)
                or receipt['modelInputSemanticHash'] != proof['modelInputSemanticHash']):
            raise NotReady('Java input verification receipt binding mismatch')
        material = source_evidence.verify_input_material(frame, proof, raw_bindings=raw_bindings,
            received_facts=received_facts, ingredients=ingredients)
        try:
            owned_input = await self.run_store.accept_workbench_input(self.transport, caller_context,
                approved, owner, material, response, executor=executor, producer_unit=producer_unit,
                history_closure=history_closure)
        except (WorkbenchRegistryError, WorkbenchTransportError) as error:
            raise NotReady(error.reason) from None
        return frame, proof, receipt, replace(response, owned_input=owned_input)

    async def verify_cache_hit_completion(self, caller_context, *, owner: WorkbenchInputOwner,
            original: WorkbenchModelInput, snapshot_ids, hit: WorkbenchCacheHit):
        if self.run_store is None:
            raise NotReady("registered_run_store_route_missing")
        try:
            entered = await self.run_store.enter_workbench_step(self.transport, caller_context, owner)
            approved = await self.run_store.route_approved(entered)
            record = json.loads(original.record_json)
            caller = approved.caller_request
            response = await self.transport.post("workbench/summary-input/verify",
                self._envelope(caller, snapshot_ids[0], snapshot_ids=snapshot_ids,
                    verificationPhase="completion", originalInputVerificationId=original.verification_id,
                    unitKind=record["receipt"]["unitKind"], summaryNodeId=approved.summary_node_id,
                    unitRouteHash=approved.unit_route_hash, stepContext=approved.step_context,
                    historyClosure=record.get("historyClosure"), inputSemanticProof=record["proof"],
                    sourceMembers=record["sourceMembers"], readerId=record["sourceNamespaces"]["readerId"],
                    parentResultBindings=record["parentResultBindings"],
                    cacheHitReceiptId=hit.receipt["cacheHitReceiptId"], cacheHitLeaseId=hit.lease_id,
                    cacheHitHolderId=hit.holder_id, cacheHitLeaseVersion=hit.lease_version,
                    cacheHitOwnerTokenHash=hit.owner_token_hash), actor_user_id=caller["actorUserId"],
                trace_id=caller["traceId"], response_audience="workbench-input-verification")
            return await self.transport.verify_completion(caller_context, original, approved, response,
                cache_hit_receipt_id=hit.receipt["cacheHitReceiptId"], cache_hit_lease_id=hit.lease_id,
                cache_hit_holder_id=hit.holder_id, cache_hit_lease_version=hit.lease_version,
                cache_hit_owner_token_hash=hit.owner_token_hash)
        except (WorkbenchRegistryError, WorkbenchTransportError) as error:
            raise NotReady(error.reason) from None

    async def verify_completion(self, caller_context, *, owner: WorkbenchInputOwner,
                                original: WorkbenchModelInput, snapshot_ids):
        if self.run_store is None:
            raise NotReady("registered_run_store_route_missing")
        try:
            closed = await self.run_store.closed_workbench_input_evidence(self.transport, caller_context, original.binding_id)
            if isinstance(closed, str):
                raise NotReady("workbench_closed_model_evidence_not_provided")
            if closed["state"] != "closed_candidate":
                raise NotReady(closed["reason"])
            entered = await self.run_store.enter_workbench_step(self.transport, caller_context, owner)
            approved = await self.run_store.route_approved(entered)
            record = json.loads(original.record_json)
            caller = approved.caller_request
            response = await self.transport.post("workbench/summary-input/verify",
                self._envelope(caller, snapshot_ids[0], snapshot_ids=snapshot_ids, verificationPhase="completion",
                    originalInputVerificationId=original.verification_id, unitKind=record["receipt"]["unitKind"],
                    summaryNodeId=approved.summary_node_id, unitRouteHash=approved.unit_route_hash,
                    stepContext=approved.step_context, historyClosure=record.get("historyClosure"),
                    inputSemanticProof=record["proof"], sourceMembers=record["sourceMembers"],
                    readerId=record["sourceNamespaces"]["readerId"], parentResultBindings=record["parentResultBindings"]),
                actor_user_id=caller["actorUserId"], trace_id=caller["traceId"], response_audience="workbench-input-verification")
            return await self.transport.verify_completion(caller_context, original, approved, response)
        except (WorkbenchRegistryError, WorkbenchTransportError) as error:
            raise NotReady(error.reason) from None


@dataclass(frozen=True)
class WorkbenchNodeRuntime:
    caller: WorkbenchMcpContext
    role: dict[str, object]
    binding: dict[str, object]
    executor: ToolExecutor | None


@dataclass(frozen=True)
class WorkbenchUnitRuntime:
    descriptor: dict[str, object]
    route_raw: bytes
    ingredients: source_evidence.InputIngredients
    raw_bindings: tuple[dict[str, object], ...]
    received: tuple[source_evidence.ReceivedFact, ...]
    commit_context_json: bytes
    registration_response: WorkbenchResponse | None = None

    def registered_node_version(self, transport: WorkbenchTransport, caller: dict[str, object]) -> int:
        response = self.registration_response
        if not isinstance(response, WorkbenchResponse):
            raise NotReady("workbench_unit_registration_witness_not_provided")
        transport._metadata_witness(response, "workbench/chunks/commit", actor=caller["actorUserId"],
            trace=caller["traceId"], audience="workbench-source-receipt")
        request, body = json.loads(response.request_raw), json.loads(response.raw_body)
        route, context = json.loads(self.route_raw), json.loads(self.commit_context_json)
        if (request.get("operation") != "register" or request.get("registrationPhase") != "route"
                or request.get("registrations") != [self.descriptor]
                or any(request.get(key) != caller.get(key) for key in
                    ("actorUserId", "sessionId", "runId", "attemptId", "agentId", "nodeId", "traceId", "manifestId", "scope"))
                or any(request.get(key) != value for key, value in context.items())
                or body.get("accepted") is not True
                or body.get("registeredNodeIds") != [self.descriptor["summaryNodeId"]]):
            raise NotReady("workbench_unit_registration_binding_mismatch")
        routes, versions = body.get("unitRoutes"), body.get("registeredNodeVersions")
        if not isinstance(routes, list) or len(routes) != 1 or not isinstance(versions, list) or len(versions) != 1:
            raise NotReady("workbench_unit_registration_version_not_provided")
        transport.verify_signed_receipt("WBSQ1", routes[0], "routeSignature")
        immutable = lambda value: {key: item for key, item in value.items()
            if key not in {"issuedAt", "expiresAt", "routeSignature"}}
        version = versions[0]
        if (immutable(routes[0]) != immutable(route) or not isinstance(version, dict)
                or set(version) != {"summaryNodeId", "unitRouteHash", "nodeVersion"}
                or version["summaryNodeId"] != self.descriptor["summaryNodeId"]
                or version["unitRouteHash"] != route["unitRouteHash"]
                or type(version["nodeVersion"]) is not int or not 1 <= version["nodeVersion"] <= 9223372036854775807):
            raise NotReady("workbench_unit_registration_version_mismatch")
        return version["nodeVersion"]


class WorkbenchGraphModel:
    supports_dispatch_gate = True

    def __init__(self, execution: WorkbenchGraphExecution):
        self.execution = execution

    def stream_dispatch(self, prepared, options, dispatch_gate):
        execution = self.execution
        return execution.active_client.complete(list(prepared.messages), tools=list(prepared.tools),
            max_tokens=prepared.reserved_output_tokens, temperature=options["temperature"],
            timeout_sec=options["timeout_sec"], tool_choice=None, _workbench_input=execution.active_input,
            _workbench_graph_owner=execution.owner, _workbench_graph_call_id=execution.active_call_id,
            _workbench_dispatch_gate=dispatch_gate)


class WorkbenchGraphExecution:
    def __init__(self, store: RunStore, owner: WorkbenchRunOwner, captured: WorkbenchRunSnapshot,
            source: WorkbenchSourceAdapter, manifest: WorkbenchResponse, budget, model_factory: Callable,
            emit: Callable, cancelled: Callable):
        self.store, self.owner, self.captured, self.source = store, owner, captured, source
        self.transport, self.manifest, self.budget = owner.transport, manifest, budget
        self.model_factory, self.publisher, self.cancellation = model_factory, emit, cancelled
        self.stack = AsyncExitStack()
        self.nodes: dict[str, WorkbenchNodeRuntime] = {}
        self.units: dict[str, tuple[WorkbenchUnitRuntime, ...]] = {}
        self.seal_inputs: dict[str, tuple[str, str]] = {}
        self.history_closures: dict[str, dict[str, object] | None] = {}
        self.inputs: dict[str, WorkbenchModelInput | WorkbenchSystemInput] = {}
        self.active_input: WorkbenchModelInput | WorkbenchSystemInput | None = None
        self.active_input_route_raw: bytes | None = None
        self.active_client = None
        self.active_call_id: str | None = None
        self.active_caller = None

    async def aclose(self) -> None:
        await self.stack.aclose()

    def call_id(self, identity: dict[str, str], node_id: str, binding: str,
                ordinal: int, provider_id: str) -> str:
        return "wg_" + jcs_sha256({"runId": self.owner.runtime.run_id, "attemptId": self.owner.runtime.current_attempt_id,
            "nodeId": node_id, "binding": binding, "ordinal": ordinal, "provider": provider_id})[:48]

    async def narrow(self, identity, inherited, role):
        node = next(node for node in self.plan["nodes"] if node["role"] == role)
        return next(binding["scope"] for binding in self.plan_scopes if binding["nodeId"] == node["nodeId"])

    async def verify(self, identity, scope, role):
        await ScopeClient().validate(AuthorizedScope.model_validate(scope))
        return True

    def binding(self, state, node, scope):
        return jcs_sha256({"runId": self.owner.runtime.run_id, "attemptId": self.owner.runtime.current_attempt_id,
            "nodeId": node["nodeId"], "role": node["role"], "scope": scope,
            "inputVersion": state["inputVersion"], "parents": node["parentIds"]})

    async def prepare(self, state, node, scope):
        runtime = await self.node_runtime(node["nodeId"])
        if runtime.binding["permitKind"] == "system":
            self.inputs[node["nodeId"]] = await self.store.accept_workbench_system_input(
                self.owner, self.roles, runtime.caller, self.lease)
            return {"factIds": [], "sourceIds": [], "content": ""}
        if runtime.role["nodePolicyKind"] == "fact_only":
            raise NotReady("workbench_fact_only_source_closure_not_provided")
        definition = next(item for item in self.plan["nodes"] if item["nodeId"] == node["nodeId"])
        self.units[node["nodeId"]] = await self.prepare_units(runtime, definition)
        return {"factIds": [fact.fact.message_id for unit in self.units[node["nodeId"]] for fact in unit.received],
            "sourceIds": [fact.completion_proof_id for unit in self.units[node["nodeId"]] for fact in unit.received],
            "content": "\\n".join(fact.body.decode("utf-8") for unit in self.units[node["nodeId"]] for fact in unit.received)}

    async def select(self, manifest, state, node, scope):
        selected = await self.prepare(state, node, scope) if node["nodeId"] not in self.units and node["nodeId"] not in self.inputs else None
        return selected or {"factIds": [fact.fact.message_id for unit in self.units.get(node["nodeId"], ()) for fact in unit.received],
            "sourceIds": [fact.completion_proof_id for unit in self.units.get(node["nodeId"], ()) for fact in unit.received],
            "content": "\\n".join(fact.body.decode("utf-8") for unit in self.units.get(node["nodeId"], ()) for fact in unit.received)}

    async def query(self, call_id):
        pending_replay_input = None
        pending_replay_route = None
        async with self.store.saver.lock:
            await self.store._require_model_runtime(self.owner.runtime, live=True)
            cursor = await self.store.saver.conn.execute("SELECT * FROM agent_workbench_graph_call WHERE thread_id=? AND call_id=?",
                (self.owner.runtime.thread_id, call_id))
            graph_call = await cursor.fetchone()
            call = None if graph_call is None else (graph_call[2], graph_call[3], graph_call[4], graph_call[5], graph_call[6])
            if call is None:
                return {"status": "unknown", "reason": "workbench_graph_call_not_registered"}
            if call[4] == "data" and (not isinstance(self.active_input, WorkbenchModelInput)
                    or self.active_call_id != call_id or self.active_input.binding_id != call[1]
                    or not any(candidate.descriptor["summaryNodeId"] == json.loads(self.active_input.record_json)["receipt"]["summaryNodeId"]
                        and candidate.route_raw == self.active_input_route_raw for candidate in self.units.get(call[0], ()))):
                cursor = await self.store.saver.conn.execute("SELECT * FROM agent_workbench_owned_input WHERE binding_id=? AND thread_id=?",
                    (call[1], self.owner.runtime.thread_id))
                row = await cursor.fetchone()
                if (row is None or row[4] != call[2] or row[6] != call[3]
                        or row[4] != self.owner.runtime.current_attempt_id or row[9] <= int(datetime.now(timezone.utc).timestamp() * 1000)):
                    return {"status": "unknown", "reason": "workbench_summary_resume_owned_context_not_provided"}
                stored = json.loads(row[7])
                input_receipt = stored.get("receipt")
                if stored.get("modelFingerprint") != call[3]:
                    return {"status": "unknown", "reason": "workbench_summary_resume_fingerprint_changed"}
                if (not isinstance(input_receipt, dict) or input_receipt.get("verificationId") != row[5]
                        or input_receipt.get("attemptId") != row[4] or input_receipt.get("nodeId") != call[0]
                        or input_receipt.get("expiresAt") != row[9]):
                    return {"status": "unknown", "reason": "workbench_summary_resume_owned_context_mismatch"}
                try:
                    step = await self.store._read_workbench_step(self.owner.runtime.thread_id, row[2])
                except WorkbenchRegistryError as error:
                    return {"status": "unknown", "reason": error.reason}
                if (step.node_id != call[0] or step.evidence() != stored.get("stepEvidence")
                        or step.epoch != row[3] or step.entry_attempt_id != call[2]):
                    return {"status": "unknown", "reason": "workbench_summary_resume_step_changed"}
                cursor = await self.store.saver.conn.execute("SELECT snapshot_hash,plan_hash,plan_json FROM agent_workbench_graph "
                    "WHERE thread_id=? AND attempt_id=?", (self.owner.runtime.thread_id, self.owner.runtime.current_attempt_id))
                graph = await cursor.fetchone()
                if (graph is None or graph[0] != self.owner.snapshot_hash or graph[1] != stored.get("planHash")):
                    return {"status": "unknown", "reason": "workbench_summary_resume_plan_changed"}
                definition = next((item for item in json.loads(graph[2])["nodes"] if item["nodeId"] == call[0]), None)
                if definition is None:
                    return {"status": "unknown", "reason": "workbench_summary_resume_plan_changed"}
                cursor = await self.store.saver.conn.execute("SELECT result_id FROM agent_workbench_summary_result "
                    "WHERE thread_id=? AND binding_id=? AND store_id=? AND ledger_owner_id=? AND attempt_id=?",
                    (self.owner.runtime.thread_id, call[1], self.owner.runtime.store_id,
                     self.owner.runtime.ledger_owner_id, self.owner.runtime.current_attempt_id))
                winner = await cursor.fetchone()
                summary, request, descriptor = None, None, None
                if winner is not None:
                    summary = await self.store._read_workbench_summary(self.owner.runtime.thread_id, winner[0], finished=False)
                    provenance = json.loads(summary.provenance_json)
                    sealed = provenance.get("finishRequest")
                    request = json.loads(summary.finish_json)["request"] if summary.finish_json is not None else (
                        None if sealed is None else sealed["request"])
                    descriptor = provenance.get("descriptor")
                    if (summary.plan_hash != graph[1] or provenance.get("graphCallId") != call_id
                            or provenance.get("input") != stored):
                        return {"status": "unknown", "reason": "workbench_summary_resume_winner_changed"}
                producer = stored.get("producerUnit")
                if descriptor is None and isinstance(producer, dict):
                    descriptor = producer.get("descriptor")
                if (not isinstance(descriptor, dict) or descriptor.get("logicalNodeId") != call[0]
                        or descriptor.get("nodeTaskInputHash") != definition["taskInputHash"]
                        or descriptor.get("summaryNodeId") != stored["receipt"].get("summaryNodeId")
                        or descriptor.get("outputSchemaVersion") != stored["receipt"].get("outputSchemaVersion")):
                    return {"status": "unknown", "reason": "workbench_summary_resume_producer_witness_not_provided"}
                if request is None and isinstance(producer, dict) and producer.get("descriptor") != descriptor:
                    return {"status": "unknown", "reason": "workbench_summary_resume_producer_witness_conflict"}
                if request is None:
                    if summary is not None and summary.finish_json is not None:
                        return {"status": "unknown", "reason": "workbench_summary_resume_finish_receipt_invalid"}
                    if not isinstance(producer, dict):
                        return {"status": "unknown", "reason": "workbench_summary_resume_producer_witness_not_provided"}
                    context = producer.get("commitContext")
                    registration = producer.get("registration")
                    if not isinstance(context, dict) or not isinstance(registration, dict):
                        return {"status": "unknown", "reason": "workbench_summary_resume_producer_witness_not_provided"}
                    try:
                        request_raw = base64.b64decode(registration["requestRaw"], validate=True)
                        response_raw = base64.b64decode(registration["responseRaw"], validate=True)
                        if json.loads(request_raw).get("snapshotIds") != list(self.owner.snapshot_ids):
                            return {"status": "unknown", "reason": "workbench_summary_resume_snapshot_changed"}
                        registration_response = WorkbenchResponse(json.loads(response_raw), response_raw,
                            registration["path"], registration["requestNonce"], request_raw,
                            registration["responseHeaders"], registration["statusCode"])
                        unit = WorkbenchUnitRuntime(descriptor, step.unit_route_raw, None, (), (),
                            jcs_bytes(context), registration_response)
                        node_version = unit.registered_node_version(self.transport, step.caller_request)
                    except (WorkbenchTransportError, NotReady, KeyError, TypeError, ValueError) as error:
                        return {"status": "unknown", "reason": str(error) or "workbench_summary_resume_registration_witness_invalid"}
                    if type(producer.get("nodeVersion")) is not int or producer["nodeVersion"] != node_version:
                        return {"status": "unknown", "reason": "workbench_summary_resume_registration_version_changed"}
                else:
                    if summary is None:
                        return {"status": "unknown", "reason": "workbench_summary_resume_finish_without_winner"}
                    if (request.get("operation") != "finish" or request.get("resultRef") != summary.receipt["resultRef"]
                            or request.get("summaryNodeId") != descriptor["summaryNodeId"]
                            or request.get("unitRouteHash") != summary.receipt["unitRouteHash"]):
                        return {"status": "unknown", "reason": "workbench_summary_resume_finish_request_conflict"}
                    context = {key: request[key] for key in ("catalogId", "expectedCatalogVersion", "corpusViewId",
                        "expectedCorpusVersion", "projectionId", "expectedProjectionVersion", "projectionHash", "summaryIdentity")}
                    unit = WorkbenchUnitRuntime(descriptor, step.unit_route_raw, None, (), (), jcs_bytes(context))
                try:
                    route = json.loads(step.unit_route_raw)
                    self.transport.verify_signed_receipt("WBSQ1", route, "routeSignature")
                except (WorkbenchTransportError, KeyError, TypeError, ValueError) as error:
                    return {"status": "unknown", "reason": str(error) or "workbench_summary_resume_route_witness_invalid"}
                if (route["unitDefinitionHash"] != jcs_sha256(descriptor)
                        or route["summaryNodeId"] != descriptor["summaryNodeId"]
                        or route["unitRouteHash"] != stored["receipt"]["unitRouteHash"]):
                    return {"status": "unknown", "reason": "workbench_summary_resume_route_changed"}
                from ..checkpoint import _WORKBENCH_INPUT_FACTORY
                step_record = json.loads(step.record_json)
                replay_caller = WorkbenchMcpContext(step.caller_request, step_record["callerBindingHash"],
                    step_record["authorizationPartitionHash"], {})
                pending_replay_input = WorkbenchModelInput(*row[:8], row[9],
                    None if stored["modelMessages"] is None else jcs_bytes(stored["modelMessages"]),
                    jcs_bytes(stored["modelTools"]), self.transport, replay_caller, _WORKBENCH_INPUT_FACTORY)
                pending_replay_route = step.unit_route_raw
                existing_units = self.units.get(call[0], ())
                if any(candidate.descriptor["summaryNodeId"] == descriptor["summaryNodeId"] for candidate in existing_units):
                    self.units[call[0]] = tuple(unit if candidate.descriptor["summaryNodeId"] == descriptor["summaryNodeId"]
                        else candidate for candidate in existing_units)
                else:
                    self.units[call[0]] = (*existing_units, unit)
        if call[4] == "data":
            candidate = pending_replay_input if pending_replay_input is not None else self.active_input
            if not isinstance(candidate, WorkbenchModelInput) or (pending_replay_input is None and self.active_call_id != call_id):
                return {"status": "unknown", "reason": "workbench_summary_resume_owned_context_not_provided"}
            try:
                checked = await self.store.recheck_workbench_model_input(self.owner.runtime, candidate,
                    list(self.owner.snapshot_ids))
            except (ModelLifecycleError, WorkbenchTransportError, WorkbenchRegistryError) as error:
                self.active_input = None
                self.active_call_id = None
                self.active_input_route_raw = None
                self.active_caller = None
                return {"status": "unknown", "reason": getattr(error, "reason", "workbench_lease_recheck_failed")}
            if pending_replay_input is not None:
                self.active_input = pending_replay_input
                self.active_input_route_raw = pending_replay_route
                self.active_call_id = call_id
            self.active_caller = checked.caller_context
        if self.active_caller is None:
            return {"status": "unknown", "reason": "workbench_graph_caller_not_provided"}
        record = await self.store.query_workbench_graph_call(self.owner, call_id, self.active_caller)
        if record["status"] == "committed":
            actual = record["response"]
            if actual["kind"] != "ModelResponse":
                raise NotReady("workbench_ordinary_model_response_required")
            response = {**actual, "calls": actual["toolCalls"], "finish": actual["finishReason"],
                "error": actual["errorCode"] is not None, "streamClosed": True}
            summary_eligible = (actual["endKind"] == "eof" and actual["errorCode"] is None
                and actual["finishReason"] == "stop" and bool(actual["text"]) and not actual["toolCalls"])
            if call[4] == "data" and summary_eligible:
                try:
                    await self.model_end(call_id, None, actual["finishReason"], response)
                except NotReady as error:
                    if str(error) != "workbench_summary_finish_rpc_unknown":
                        raise
                    return {"status": "unknown", "reason": "workbench_summary_finish_rpc_unknown"}
            return {**record, "response": response}
        return record


    async def commit_tool(self, call_id, provider_call_id, request, invoke):
        raise NotReady("workbench_tool_commit_not_provided")

    async def schemas(self, identity, role, scope):
        runtime = await self.node_runtime(next(node["nodeId"] for node in self.plan["nodes"] if node["role"] == role))
        if runtime.binding["permitKind"] == "system":
            return []
        semantic = self._semantic_tools(runtime)
        if not semantic:
            return []
        if runtime.executor is None:
            raise NotReady("workbench_model_tool_authority_not_provided")
        catalog = await runtime.executor.schemas()
        tools = [tool for descriptor in semantic for tool in catalog if tool["function"]["name"] == descriptor["name"]]
        if len(tools) != len(semantic) or len({tool["function"]["name"] for tool in tools}) != len(semantic):
            raise NotReady("workbench_model_tool_schema_not_provided")
        return tools

    async def authorize(self, identity, role, scope, call):
        runtime = await self.node_runtime(call["nodeId"])
        if runtime.executor is None:
            return False
        await ScopeClient().validate(AuthorizedScope.model_validate(scope))
        return True

    async def execute(self, identity, scope, call_id, call):
        raise NotReady("workbench_tool_commit_not_provided")

    async def close(self, identity, node_ids):
        return None

    def control_envelope(self) -> dict[str, object]:
        envelope = json.loads(self.owner.control_response.request_raw)
        confirmed = json.loads(self.owner.control_response.raw_body)
        return {**envelope, "controlPermitId": confirmed["controlPermitId"],
                "controlProjectionId": confirmed["projectionId"], "authorityVersion": confirmed["authorityVersion"]}

    async def resolve(self, phase: str, proposals: list[dict[str, object]]) -> None:
        from ..scope import epoch
        request = self.captured.request
        parent = request.scope
        normalized, scopes = [], []
        user_hash = hashlib.sha256(request.input.text.encode()).hexdigest()
        for proposed in proposals:
            node = dict(proposed)
            node["parentIds"] = sorted(set(node["parentIds"]))
            node["inputRefs"] = sorted(node["inputRefs"], key=jcs_bytes)
            child = narrow_scope(parent, chat_ids=node["readScope"]["chatIds"],
                contact_user_ids=node["readScope"]["contactUserIds"], time_range={
                    "fromInclusive": None if node["readScope"]["fromInclusiveMs"] is None else
                        datetime.fromtimestamp(node["readScope"]["fromInclusiveMs"] / 1000, timezone.utc).isoformat(),
                    "toExclusive": None if node["readScope"]["toExclusiveMs"] is None else
                        datetime.fromtimestamp(node["readScope"]["toExclusiveMs"] / 1000, timezone.utc).isoformat(),
                    "timeZone": node["readScope"]["timeZone"]})
            await ScopeClient().validate(child)
            node["taskInputHash"] = jcs_sha256({"userTaskSha256": user_hash, "goal": node["goal"],
                "inputRefs": node["inputRefs"], "readScope": node["readScope"]})
            normalized.append(node)
            scopes.append({"nodeId": node["nodeId"], "scope": child.model_dump(mode="json")})
        normalized.sort(key=lambda node: node["nodeId"])
        scopes.sort(key=lambda binding: binding["nodeId"])
        plan = {"planSchemaVersion": "wb-logical-v3", "planPhase": phase, "nodes": normalized}
        self.roles = await self.transport.post("workbench/role-runtime/resolve",
            {**self.control_envelope(), "catalogVersion": "wb-role-catalog-v1", **plan,
             "planHash": jcs_sha256(plan), "scopeBindings": scopes},
            actor_user_id=self.owner.runtime.actor_user_id, trace_id=self.owner.trace_id, role_runtime=True)
        self.plan = self.transport.authenticate_roles(self.owner, self.roles)
        self.plan_scopes = scopes
        self.nodes.clear()
        self.units.clear()
        self.history_closures.clear()
        self.seal_inputs.clear()
        self.inputs.clear()
        self.lease = await self.transport.post("workbench/leases/acquire",
            {**self.control_envelope(), "kind": "execute", "holderId": "wg_" + uuid.uuid4().hex,
             "operationId": "wl_" + uuid.uuid4().hex, "ttlSeconds": 120},
            actor_user_id=self.owner.runtime.actor_user_id, trace_id=self.owner.trace_id,
            response_audience="workbench-source-receipt")

    def proposal(self, node_id: str, role: str, *, system: bool = False,
                 profile_id: str | None = None, profile_version: int | None = None) -> dict[str, object]:
        read_scope = self.captured.request.workbenchBootstrap.controlDefinition.authorizationScope.model_dump(mode="json")
        if system:
            read_scope = {**read_scope, "chatIds": [], "contactUserIds": []}
        refs = [{"kind": "user_task", "taskSha256": hashlib.sha256(self.captured.request.input.text.encode()).hexdigest()}]
        if not system and (read_scope["chatIds"] or read_scope["contactUserIds"]):
            refs.append({"kind": "corpus", "readScope": read_scope})
        return {"nodeId": node_id, "role": role, "goal": self.captured.request.input.text,
            "parentIds": [], "inputRefs": refs, "required": True, "profileId": profile_id,
            "expectedProfileVersion": profile_version, "taskInputHash": None, "readScope": read_scope}

    def initial_state(self):
        from .state import new_node
        nodes = {}
        for definition in self.plan["nodes"]:
            node = new_node(definition["role"], list(definition["parentIds"]))
            node.update(nodeId=definition["nodeId"], agentId=definition["role"])
            nodes[node["nodeId"]] = node
        scope = json.loads(self.owner.scope_json)
        return {"identity": {"actorId": str(self.owner.runtime.actor_user_id), "sessionId": self.owner.runtime.session_id,
            "runId": self.owner.runtime.run_id, "attemptId": self.owner.runtime.current_attempt_id},
            "input": self.captured.request.input.text, "inputVersion": self.owner.snapshot_hash,
            "scope": scope, "runScope": scope, "nodes": nodes, "facts": {}, "factsPrepared": False,
            "active": None, "cancelled": False, "cancelRequested": False, "cancelError": None,
            "output": {}, "sealed": False}

    async def persist(self, state) -> None:
        if self.plan["planPhase"] == "logical":
            completed = getattr(self, "completed_summaries", {})
            for node_id, node in state["nodes"].items():
                summaries = completed.get(node_id, {})
                units = self.units.get(node_id, ())
                ordered = [summaries[unit.descriptor["summaryNodeId"]] for unit in units
                    if unit.descriptor["summaryNodeId"] in summaries]
                node["summaryResultRefs"] = [summary.receipt["resultRef"] for summary in ordered]
                terminals = [summary for summary in ordered
                    if summary.finish_json is not None and json.loads(summary.finish_json)["response"]["logicalOutput"] is not None]
                if len(terminals) > 1:
                    raise NotReady("workbench_duplicate_logical_summary")
                if terminals:
                    node["summaryResultRef"] = terminals[0].receipt["resultRef"]
                    node["summaryReceiptDigest"] = terminals[0].receipt["receiptDigest"]
                    if terminals[0].receipt.get("producerKind") != "cache_hit":
                        node.pop("cacheHitResultRef", None)
                        node.pop("cacheHitReceiptId", None)
                        node.pop("cacheHitReceiptDigest", None)
                else:
                    node.pop("summaryResultRef", None)
                    node.pop("summaryReceiptDigest", None)
                    node.pop("cacheHitResultRef", None)
                    node.pop("cacheHitReceiptId", None)
                    node.pop("cacheHitReceiptDigest", None)
                    if node["status"] == "succeeded":
                        if not ordered or len(ordered) != node["modelOrdinal"]:
                            raise NotReady("workbench_required_unit_finish_not_provided")
                        node.update(status="running", phase="model")
        await self.store.save_workbench_graph(self.owner, self.roles, state)

    async def emit(self, kind: str, payload: dict[str, object]) -> None:
        await self.publisher(kind, payload)

    async def cancelled(self, identity) -> bool:
        return await self.cancellation()

    async def dispatch(self, state):
        if await self.cancelled(state["identity"]):
            state.update(cancelled=True, active=None)
            for node in state["nodes"].values():
                if node["status"] != "succeeded":
                    node.update(status="cancelled", errorCode="CANCELLED")
            await self.persist(state)
            return state
        state["active"] = None
        for definition in self.plan["nodes"]:
            node = state["nodes"][definition["nodeId"]]
            if node["status"] in {"succeeded", "failed", "limited", "cancelled", "interrupted", "skipped"}:
                continue
            parents = [state["nodes"][parent] for parent in definition["parentIds"]]
            if any(parent["status"] in {"failed", "limited", "cancelled", "interrupted", "skipped"} for parent in parents):
                node.update(status="skipped", errorCode="MISSING_DEPENDENCY")
                continue
            if all(parent["status"] == "succeeded" for parent in parents):
                state["active"] = definition["nodeId"]
                break
        await self.persist(state)
        return state

    async def node_runtime(self, node_id: str) -> WorkbenchNodeRuntime:
        if node_id in self.nodes:
            return self.nodes[node_id]
        body = json.loads(self.roles.raw_body)
        role = next(role for role in body["roleRuntime"] if role["nodeId"] == node_id)
        binding = next(binding for binding in body["bindings"] if binding["nodeId"] == node_id)
        caller = {"actorUserId": self.owner.runtime.actor_user_id, "sessionId": self.owner.runtime.session_id,
            "runId": self.owner.runtime.run_id, "attemptId": self.owner.runtime.current_attempt_id,
            "agentId": binding["agentId"], "nodeId": node_id, "traceId": self.owner.trace_id,
            "scope": binding["validatedChildScope"], "manifestId": self.owner.manifest_id,
            "callerKind": "node", "projectionId": binding["projectionId"]}
        context = await self.transport.confirm_caller(caller, actor_user_id=self.owner.runtime.actor_user_id,
            trace_id=self.owner.trace_id)
        executor = None
        if binding["permitKind"] == "data":
            executor = await self.stack.enter_async_context(ToolExecutor(self.owner.runtime.actor_user_id,
                self.owner.trace_id, scope=AuthorizedScope.model_validate(binding["validatedChildScope"]),
                workbench_transport=self.transport, workbench_context=context, deadline=json.loads(self.owner.policy_json)["deadline"]))
        runtime = WorkbenchNodeRuntime(context, role, binding, executor)
        self.nodes[node_id] = runtime
        return runtime

    async def prepare_node(self, state, node) -> None:
        runtime = await self.node_runtime(node["nodeId"])
        if runtime.binding["permitKind"] == "system":
            self.inputs[node["nodeId"]] = await self.store.accept_workbench_system_input(
                self.owner, self.roles, runtime.caller, self.lease)
            node.update(phase="model", status="running")
            return
        definition = next(definition for definition in self.plan["nodes"] if definition["nodeId"] == node["nodeId"])
        if definition["parentIds"]:
            await self.store.require_workbench_parent_outputs(self.owner, runtime.caller, definition["parentIds"])
        if runtime.role["nodePolicyKind"] == "fact_only":
            await self.read_sources(runtime)
            node.update(status="succeeded", phase="prepare", finishReason="fact_only", text="", version=node["version"] + 1)
            return
        units = await self.prepare_units(runtime, definition)
        self.units[node["nodeId"]] = units
        node.update(phase="model", status="running")

    async def read_sources(self, runtime: WorkbenchNodeRuntime) -> tuple[tuple[source_evidence.ReceivedFact, ...], str]:
        snapshots = {chat["chatId"]: chat["latestSnapshotId"] for chat in self.manifest.body["chats"]}
        received = []
        entries = []
        chat_ids = sorted(runtime.caller.caller_request["scope"]["chatIds"])
        reader_id = "wr_" + uuid.uuid4().hex
        for chat in chat_ids:
            cursor = None
            pages, states = [], []
            seen_cursors = set()
            while True:
                binding, page, facts, _, after = await self.source.receive_page(runtime.executor, runtime.caller,
                    chat_id=chat, snapshot_id=snapshots[chat], reader_id=reader_id, max_body_bytes=65536,
                    page_request_id="wp_" + uuid.uuid4().hex, cursor=cursor)
                state = source_evidence.consume_read_state(after.body, binding=binding, page=page)
                pages.append(page)
                states.append(state)
                received.extend(facts)
                if not page.has_more_messages:
                    if state["resumeCursorAfterBody"] is not None:
                        raise NotReady("workbench_history_terminal_cursor_not_closed")
                    break
                cursor = state["resumeCursorAfterBody"]
                if cursor is None or cursor in seen_cursors:
                    raise NotReady("workbench_history_keyset_not_closed")
                seen_cursors.add(cursor)
            if pages:
                entries.append((pages[0].binding, tuple(pages), tuple(states)))
            cursor = None
            seen_cursors.clear()
            while True:
                if await self.cancellation():
                    raise NotReady("workbench_job_cancelled_or_unconfirmed")
                scan, _ = await runtime.executor.execute("get_chat_coverage", {
                    "chat_id": chat, "snapshot_id": snapshots[chat], "reader_id": reader_id,
                    "scan_cursor": cursor, "limit": 200})
                cursor = scan["nextScanCursor"]
                if scan["scanComplete"] and cursor is None:
                    break
                if scan["scanComplete"] or cursor is None or cursor in seen_cursors:
                    raise NotReady("workbench_scan_not_closed")
                seen_cursors.add(cursor)
        self.history_closures[runtime.caller.caller_request["nodeId"]] = (
            None if not entries else source_evidence.build_history_closure(entries, expected_chat_ids=chat_ids))
        return tuple(received), reader_id

    def _semantic_tools(self, runtime: WorkbenchNodeRuntime) -> list[dict[str, object]]:
        names = ("get_chat_coverage", "get_chat_history_page", "get_chat_message_part")
        tools = [{"name": name, "kind": "workbench_mcp_read"} for name in names]
        if runtime.role["toolSchemaHash"] == jcs_sha256(tools):
            return tools
        if runtime.role["toolSchemaHash"] == jcs_sha256([]):
            return []
        raise NotReady("workbench_owned_tool_schema_not_supported")

    async def prepare_units(self, runtime: WorkbenchNodeRuntime, definition: dict[str, object]) -> tuple[WorkbenchUnitRuntime, ...]:
        received, reader_id = await self.read_sources(runtime)
        caller = runtime.caller.caller_request
        summary_identity = {"planHash": self.plan["planHash"], "nodeBindingsHash": self.roles.body["nodeBindingsHash"],
            "taskIdentity": {"userTaskSha256": hashlib.sha256(self.captured.request.input.text.encode()).hexdigest(),
                "request": self.captured.request.workbenchBootstrap.controlDefinition.taskRequest.model_dump(mode="json"),
                "configHash": self.captured.request.workbenchBootstrap.configHash}}
        catalogs = []
        for chat in caller["scope"]["chatIds"]:
            cursor = None
            seen_cursors = set()
            while True:
                response = await self.transport.post("workbench/chunks/list",
                    self.source._envelope(caller, self.owner.snapshot_ids[0], snapshot_ids=list(self.owner.snapshot_ids),
                        chatId=chat, cursor=cursor, limit=1, summaryIdentity=summary_identity),
                    actor_user_id=caller["actorUserId"], trace_id=caller["traceId"])
                self.seal_inputs[caller["nodeId"]] = reader_id, response.body["summaryIdentityHash"]
                catalogs.extend((chat, catalog) for catalog in response.body["chunks"])
                cursor = response.body["nextCursor"]
                if cursor is None:
                    break
                if cursor in seen_cursors:
                    raise NotReady("workbench_chunk_cursor_loop")
                seen_cursors.add(cursor)
        catalog_facts = []
        for chat, catalog in catalogs:
            members = {member["messageId"] for member in catalog["members"]}
            facts = tuple(fact for fact in received if fact.fact.message_id in members
                and fact.fact.chat_id == chat)
            if not facts:
                continue
            if len(facts) > 64:
                raise NotReady("workbench_unit_required_source_capacity")
            catalog_facts.append((chat, catalog, facts))
        logical_parents = len(definition["parentIds"])
        planned_parents = 0 if len(catalog_facts) == 1 and logical_parents == 0 else (
            0 if len(catalog_facts) + logical_parents == 0 else max(1, (len(catalog_facts) + logical_parents + 5) // 7))
        if len(catalog_facts) + planned_parents > 512:
            raise NotReady("workbench_summary_unit_capacity")
        units = []
        for chat, catalog, facts in catalog_facts:
            raw = []
            for fact in facts:
                for index, logical in enumerate(definition["inputRefs"]):
                    if logical["kind"] != "corpus" or fact.fact.chat_id not in logical["readScope"]["chatIds"]:
                        continue
                    raw.append({"sourceIndex": len(raw), "logicalInputRefIndex": index, "source": fact.fact.source_ref().to_dict()})
            coverage = sorted({binding["logicalInputRefIndex"] for binding in raw} |
                {index for index, logical in enumerate(definition["inputRefs"]) if logical["kind"] == "user_task"})
            descriptor = {"routeSchemaVersion": "wb-unit-route-v2", "logicalNodeId": definition["nodeId"],
                "unitKind": "piece", "unitRole": "catalog_terminal", "catalogId": catalog["catalogId"], "unitOrdinal": 0,
                "nodeTaskInputHash": definition["taskInputHash"], "nodeBindingsHash": self.roles.body["nodeBindingsHash"],
                "outputSchemaVersion": "wb-summary-1", "rawSourceBindings": raw, "parentEdges": [],
                "logicalInputCoverage": coverage, "exportsCatalog": True,
                "exportsLogical": len(catalog_facts) == 1 and len(coverage) == len(definition["inputRefs"])}
            descriptor["summaryNodeId"] = "su_" + jcs_sha256(descriptor)[:32]
            context = {"catalogId": catalog["catalogId"], "expectedCatalogVersion": catalog["catalogVersion"],
                "corpusViewId": runtime.binding["corpusViewId"], "expectedCorpusVersion": runtime.binding["corpusVersion"],
                "projectionId": runtime.binding["projectionId"], "expectedProjectionVersion": runtime.binding["projectionVersion"],
                "projectionHash": catalog["projectionHash"], "summaryIdentity": summary_identity}
            registration = self.source._envelope(caller, self.owner.snapshot_ids[0], snapshot_ids=list(self.owner.snapshot_ids),
                operation="register", operationId="wu_" + uuid.uuid4().hex, registrationPhase="route",
                **context, registrations=[descriptor])
            response = await self.transport.post("workbench/chunks/commit", registration,
                actor_user_id=caller["actorUserId"], trace_id=caller["traceId"], response_audience="workbench-source-receipt")
            routes = response.body["unitRoutes"]
            if len(routes) != 1:
                raise NotReady("workbench_unit_route_not_provided")
            route = routes[0]
            self.transport.verify_signed_receipt("WBSQ1", route, "routeSignature")
            if (route["unitDefinitionHash"] != jcs_sha256(descriptor) or route["summaryNodeId"] != descriptor["summaryNodeId"]
                    or route["nodeTaskInputHash"] != definition["taskInputHash"]):
                raise NotReady("workbench_unit_route_definition_changed")
            task = json.loads(jcs_bytes(runtime.role["fixedTask"]))
            task["params"]["unitRoutes"] = [{"kind": "raw_fact", "sourceIndex": binding["sourceIndex"]} for binding in raw]
            tools = self._semantic_tools(runtime)
            ingredients = source_evidence.InputIngredients(task, self.captured.request.input.text,
                runtime.role["promptText"], runtime.role["skills"], "piece", "catalog_terminal", route["unitRouteHash"],
                definition["readScope"], [], [], runtime.role["modelSettings"], tools,
                runtime.role["toolSchemaHash"], runtime.role["modelSettingsHash"], runtime.role["semanticBudgetBinding"],
                runtime.role["actualOutputLimit"], facts[0].binding)
            unit = WorkbenchUnitRuntime(descriptor, jcs_bytes(route), ingredients, tuple(raw), facts, jcs_bytes(context), response)
            unit.registered_node_version(self.transport, caller)
            units.append(unit)
        if not units:
            if any(ref["kind"] == "corpus" for ref in definition["inputRefs"]):
                raise NotReady("workbench_required_source_material_not_provided")
            return (await self.prepare_parent_unit(runtime, definition),)
        return tuple(units)

    async def prepare_parent_unit(self, runtime: WorkbenchNodeRuntime, definition: dict[str, object]) -> WorkbenchUnitRuntime:
        caller = runtime.caller.caller_request
        node_units = self.units.get(definition["nodeId"], ())
        if any(unit.descriptor.get("exportsLogical") for unit in node_units):
            raise NotReady("workbench_duplicate_logical_summary")
        completed = getattr(self, "completed_summaries", {}).get(definition["nodeId"], {})
        if any(unit.descriptor["summaryNodeId"] not in completed for unit in node_units):
            raise NotReady("workbench_required_unit_not_complete")
        consumed_internal = {edge["producerSummaryNodeId"] for unit in node_units
            for edge in unit.descriptor["parentEdges"] if edge["edgeKind"] == "internal_unit"}
        consumed_logical = {edge["logicalInputRefIndex"] for unit in node_units
            for edge in unit.descriptor["parentEdges"] if edge["edgeKind"] == "logical_result"}
        unreduced_internal = [completed[unit.descriptor["summaryNodeId"]] for unit in node_units
            if unit.descriptor["summaryNodeId"] not in consumed_internal]
        logical = await self.store.require_workbench_parent_outputs(self.owner, runtime.caller, definition["parentIds"])
        unreduced_logical = []
        for parent in logical:
            indexes = [i for i, ref in enumerate(definition["inputRefs"])
                if ref["kind"] == "node_result" and ref["nodeId"] == parent.receipt["nodeId"]]
            if len(indexes) != 1:
                raise NotReady("workbench_parent_logical_input_not_owned")
            if indexes[0] not in consumed_logical:
                unreduced_logical.append((parent, indexes[0]))
        frontier = [(parent, None) for parent in unreduced_internal] + unreduced_logical
        if not frontier:
            raise NotReady("workbench_required_unit_not_complete")
        unit_ordinal = len(node_units)
        if unit_ordinal > 511:
            raise NotReady("workbench_summary_unit_capacity")
        exports_logical = len(frontier) <= 8
        unit_role = "logical_terminal" if exports_logical else "merge"
        batch = frontier if exports_logical else frontier[:8]
        bindings, semantics, edges = [], [], []
        coverage = {index for index, ref in enumerate(definition["inputRefs"]) if ref["kind"] == "user_task"}
        for parent, logical_index in batch:
            receipt = parent.receipt
            index = len(bindings)
            relation = "internal_unit" if logical_index is None else "logical_result"
            if relation == "internal_unit":
                coverage.update(receipt["logicalInputCoverage"])
            else:
                coverage.add(logical_index)
            bindings.append({"bindingIndex": index, "edgeKind": relation, "logicalInputRefIndex": logical_index,
                "producerNodeId": receipt["nodeId"], "producerSummaryNodeId": receipt["summaryNodeId"],
                "producerUnitRouteHash": receipt["unitRouteHash"], "resultRef": receipt["resultRef"], "receiptDigest": receipt["receiptDigest"]})
            semantics.append({key: receipt[key] for key in ("outputSchemaVersion", "semanticPayloadSha256", "stableSourceRefsHash")})
            edges.append({key: bindings[-1][key] for key in ("bindingIndex", "edgeKind", "logicalInputRefIndex",
                "producerNodeId", "producerSummaryNodeId", "producerUnitRouteHash")})
            edges[-1].update(producerInputHash=receipt["modelInputSemanticHash"], outputSchemaVersion=receipt["outputSchemaVersion"])
        if exports_logical and coverage != set(range(len(definition["inputRefs"]))):
            raise NotReady("workbench_required_logical_input_not_complete")
        projection_hash = runtime.binding.get("childSemanticScopeHash")
        if not isinstance(projection_hash, str) or len(projection_hash) != 64:
            raise NotReady("workbench_root_projection_not_provided")
        summary_identity = {"planHash": self.plan["planHash"], "nodeBindingsHash": self.roles.body["nodeBindingsHash"],
            "taskIdentity": {"userTaskSha256": hashlib.sha256(self.captured.request.input.text.encode()).hexdigest(),
                "request": self.captured.request.workbenchBootstrap.controlDefinition.taskRequest.model_dump(mode="json"),
                "configHash": self.captured.request.workbenchBootstrap.configHash}}
        descriptor = {"routeSchemaVersion": "wb-unit-route-v2", "logicalNodeId": definition["nodeId"],
            "unitKind": "root", "unitRole": unit_role, "catalogId": None,
            "unitOrdinal": unit_ordinal, "nodeTaskInputHash": definition["taskInputHash"],
            "nodeBindingsHash": self.roles.body["nodeBindingsHash"], "outputSchemaVersion": "wb-summary-1",
            "rawSourceBindings": [], "parentEdges": edges, "logicalInputCoverage": sorted(coverage),
            "exportsCatalog": False, "exportsLogical": exports_logical}
        descriptor["summaryNodeId"] = "su_" + jcs_sha256(descriptor)[:32]
        context = {"catalogId": None, "expectedCatalogVersion": None,
            "corpusViewId": runtime.binding["corpusViewId"], "expectedCorpusVersion": runtime.binding["corpusVersion"],
            "projectionId": runtime.binding["projectionId"], "expectedProjectionVersion": runtime.binding["projectionVersion"],
            "projectionHash": projection_hash, "summaryIdentity": summary_identity}
        response = await self.transport.post("workbench/chunks/commit",
            self.source._envelope(caller, self.owner.snapshot_ids[0], snapshot_ids=list(self.owner.snapshot_ids),
                operation="register", operationId="wu_" + uuid.uuid4().hex, registrationPhase="route", **context, registrations=[descriptor]),
            actor_user_id=caller["actorUserId"], trace_id=caller["traceId"], response_audience="workbench-source-receipt")
        routes = response.body["unitRoutes"]
        if len(routes) != 1:
            raise NotReady("workbench_unit_route_not_provided")
        route = routes[0]
        self.transport.verify_signed_receipt("WBSQ1", route, "routeSignature")
        if (route["unitDefinitionHash"] != jcs_sha256(descriptor) or route["summaryNodeId"] != descriptor["summaryNodeId"]
                or route["nodeTaskInputHash"] != definition["taskInputHash"]):
            raise NotReady("workbench_unit_route_definition_changed")
        task = json.loads(jcs_bytes(runtime.role["fixedTask"]))
        task["params"]["unitRoutes"] = [{"kind": "summary_parent", "bindingIndex": i,
            "outputSchemaVersion": semantic["outputSchemaVersion"]} for i, semantic in enumerate(semantics)]
        ingredients = source_evidence.InputIngredients(task, self.captured.request.input.text, runtime.role["promptText"],
            runtime.role["skills"], "root", unit_role, route["unitRouteHash"], definition["readScope"],
            bindings, semantics, runtime.role["modelSettings"], self._semantic_tools(runtime), runtime.role["toolSchemaHash"],
            runtime.role["modelSettingsHash"], runtime.role["semanticBudgetBinding"], runtime.role["actualOutputLimit"], None)
        unit = WorkbenchUnitRuntime(descriptor, jcs_bytes(route), ingredients, (), (), jcs_bytes(context), response)
        unit.registered_node_version(self.transport, caller)
        return unit

    async def lookup_cache_hit(self, runtime, unit, original):
        record = json.loads(original.record_json)
        input_receipt = record.get("receipt")
        cache_identity = record.get("cacheIdentity")
        if (not isinstance(input_receipt, dict) or input_receipt.get("cacheEligible") is not True
                or not isinstance(cache_identity, dict) or record.get("historyClosure") is None):
            return None
        async with self.store.saver.lock:
            await self.store._require_model_runtime(self.owner.runtime, live=True)
        lease = self.lease.body
        lease_request = json.loads(self.lease.request_raw)
        lease_id, holder_id, owner_token = lease.get("leaseId"), lease_request.get("holderId"), lease.get("ownerToken")
        if not all(isinstance(value, str) and value for value in (lease_id, holder_id, owner_token)):
            raise NotReady("workbench_execution_lease_binding_missing")
        caller = runtime.caller.caller_request
        request = self.source._envelope(caller, self.owner.snapshot_ids[0], snapshot_ids=list(self.owner.snapshot_ids),
            environmentId=cache_identity["environmentId"], cacheKey=input_receipt["cacheKey"],
            cacheIdentity=cache_identity, unitRouteHash=input_receipt["unitRouteHash"],
            inputSemanticProof=record["proof"], readerId=record["sourceNamespaces"]["readerId"],
            parentResultBindings=record["parentResultBindings"], leaseId=lease_id,
            ownerToken=owner_token, holderId=holder_id)
        response = await self.transport.post("workbench/summary-cache/lookup", request,
            actor_user_id=caller["actorUserId"], trace_id=caller["traceId"],
            response_audience="workbench-source-receipt")
        body = response.body
        if body.get("hit") is False:
            miss = body.get("missReceipt")
            if (not isinstance(miss, dict) or miss.get("receiptVersion") != 1
                    or miss.get("actorUserId") != caller["actorUserId"]
                    or miss.get("sessionId") != caller["sessionId"]
                    or miss.get("runId") != caller["runId"]
                    or miss.get("attemptId") != caller["attemptId"]
                    or miss.get("manifestId") != caller["manifestId"]
                    or miss.get("nodeId") != caller["nodeId"]
                    or miss.get("summaryNodeId") != unit.descriptor["summaryNodeId"]
                    or miss.get("unitRouteHash") != input_receipt.get("unitRouteHash")
                    or miss.get("inputVerificationId") != original.verification_id
                    or miss.get("environmentId") != cache_identity.get("environmentId")
                    or miss.get("cacheKey") != input_receipt.get("cacheKey")
                    or miss.get("reason") not in {"absent", "expired", "identity_mismatch"}):
                raise NotReady("workbench_cache_miss_receipt_invalid")
            await self.store.record_workbench_cache_miss(self.owner, original, miss)
            return None
        if (body.get("hit") is not True or not isinstance(body.get("payload"), dict)
                or not isinstance(body.get("receipt"), dict) or not isinstance(body.get("refHold"), dict)):
            raise NotReady("workbench_cache_hit_result_invalid")
        receipt, payload, ref_hold = body["receipt"], body["payload"], body["refHold"]
        lease_version, owner_token_hash = body.get("leaseVersion"), body.get("ownerTokenHash")
        if (type(lease_version) is not int or lease_version < 1
                or not isinstance(owner_token_hash, str) or len(owner_token_hash) != 64
                or any(char not in "0123456789abcdef" for char in owner_token_hash)
                or owner_token_hash != hashlib.sha256(owner_token.encode()).hexdigest()):
            raise NotReady("workbench_execution_lease_fence_mismatch")
        self.transport.verify_signed_receipt("WBCH1", receipt, "receiptSignature")
        now = int(datetime.now(timezone.utc).timestamp() * 1000)
        if (receipt.get("receiptVersion") != 2 or receipt.get("actorUserId") != caller["actorUserId"]
                or receipt.get("environmentId") != cache_identity.get("environmentId")
                or receipt.get("runId") != caller["runId"] or receipt.get("attemptId") != caller["attemptId"]
                or receipt.get("nodeId") != caller["nodeId"] or receipt.get("summaryNodeId") != unit.descriptor["summaryNodeId"]
                or receipt.get("unitRouteHash") != input_receipt.get("unitRouteHash")
                or receipt.get("unitParentBindingsHash") != input_receipt.get("unitParentBindingsHash")
                or receipt.get("modelInputSemanticHash") != input_receipt.get("modelInputSemanticHash")
                or receipt.get("inputVerificationId") != original.verification_id
                or receipt.get("cacheKey") != input_receipt.get("cacheKey")
                or receipt.get("cacheKey") != jcs_sha256(cache_identity)
                or receipt.get("outputSchemaVersion") != input_receipt.get("outputSchemaVersion")
                or receipt.get("stableSourceRefsHash") != input_receipt.get("stableSourceRefsHash")
                or receipt.get("cachePayloadSha256") != jcs_sha256(payload)
                or receipt.get("semanticPayloadSha256") != jcs_sha256(payload)
                or not isinstance(receipt.get("issuedAt"), int) or not isinstance(receipt.get("expiresAt"), int)
                or receipt["issuedAt"] > now or receipt["expiresAt"] <= now
                or receipt["expiresAt"] - receipt["issuedAt"] > 120000
                or ref_hold != receipt.get("refHold") or ref_hold.get("refKind") != "cache"
                or ref_hold.get("refId") != receipt.get("cacheKey")
                or not isinstance(ref_hold.get("refToken"), str) or not ref_hold["refToken"]
                or not isinstance(ref_hold.get("pinnedUntil"), int) or ref_hold["pinnedUntil"] <= now):
            raise NotReady("workbench_cache_hit_binding_mismatch")
        return WorkbenchCacheHit(jcs_bytes(payload), jcs_bytes(receipt), jcs_bytes(ref_hold),
            lease_id, holder_id, lease_version, owner_token_hash)

    async def model_context(self, state, node, scope, schemas):
        call_id = self.call_id(state["identity"], node["nodeId"], node["binding"], node["modelOrdinal"], "model")
        runtime = await self.node_runtime(node["nodeId"])
        system_input = self.inputs.get(node["nodeId"])
        restored = False
        if isinstance(system_input, WorkbenchSystemInput):
            self.active_caller = runtime.caller
            self.active_input = system_input
            self.active_input_route_raw = None
        else:
            if runtime.binding["permitKind"] != "data":
                raise NotReady("workbench_system_input_not_provided")
            restored = isinstance(self.active_input, WorkbenchModelInput) and self.active_call_id == call_id
            if not restored:
                self.active_caller = runtime.caller
                existing = await self.query(call_id)
                restored = isinstance(self.active_input, WorkbenchModelInput) and self.active_call_id == call_id
                if not restored and (existing["status"] != "unknown"
                        or existing.get("reason") != "workbench_graph_call_not_registered"):
                    raise NotReady(existing.get("reason", "workbench_model_reconciliation_required"))
            if restored:
                receipt = json.loads(self.active_input.record_json)["receipt"]
                units = self.units.get(node["nodeId"], ())
                unit = next((candidate for candidate in units
                    if candidate.descriptor["summaryNodeId"] == receipt["summaryNodeId"]), None)
                if unit is None or unit.route_raw != self.active_input_route_raw:
                    raise NotReady("workbench_summary_model_unit_binding_mismatch")
            else:
                units = self.units.get(node["nodeId"], ())
                if node["modelOrdinal"] == len(units):
                    definition = next(item for item in self.plan["nodes"] if item["nodeId"] == node["nodeId"])
                    units = (*units, await self.prepare_parent_unit(runtime, definition))
                    self.units[node["nodeId"]] = units
                if not 0 <= node["modelOrdinal"] < len(units):
                    raise NotReady("workbench_model_unit_ordinal_mismatch")
                unit = units[node["modelOrdinal"]]
                self.active_input_route_raw = unit.route_raw
                _, _, _, response = await self.source.verify_input(runtime.caller,
                    owner=WorkbenchInputOwner(unit.route_raw, self.roles, self.lease), ingredients=unit.ingredients,
                    raw_bindings=unit.raw_bindings, received_facts=unit.received,
                    snapshot_ids=list(self.owner.snapshot_ids),
                    history_closure=self.history_closures.get(node["nodeId"]) if (unit.raw_bindings or unit.descriptor.get("exportsLogical")) else None,
                    executor=runtime.executor, producer_unit=unit)
                if response.owned_input is None:
                    raise NotReady("workbench_model_input_not_provided")
                self.active_input = response.owned_input
        model_record = json.loads(self.active_input.record_json)
        if schemas != self.active_input.tools:
            raise NotReady("workbench_sealed_model_tools_changed")
        self.active_cache_summary = None
        if not restored and isinstance(self.active_input, WorkbenchModelInput):
            existing_summary, _ = await self.store.prepare_workbench_summary_finish(self.owner, self.active_input, None)
            if existing_summary is not None:
                provenance = json.loads(existing_summary.provenance_json)
                evidence = provenance.get("cacheHit", {})
                cached_receipt = evidence.get("receipt") if isinstance(evidence, dict) else None
                if not isinstance(cached_receipt, dict):
                    raise NotReady("workbench_cache_hit_replay_witness_missing")
                self.active_cache_summary = existing_summary
                return WorkbenchCacheHit(existing_summary.payload_json, jcs_bytes(cached_receipt),
                    jcs_bytes(cached_receipt["refHold"]), evidence["leaseId"], evidence["holderId"],
                    evidence["leaseVersion"], evidence["ownerTokenHash"])
            cache_hit = await self.lookup_cache_hit(runtime, unit, self.active_input)
            if cache_hit is not None:
                return cache_hit
        # This remains the original model-only allocation/claim path. A hit returns above.
        if isinstance(self.active_input, WorkbenchModelInput):
            await self.store.recheck_workbench_model_input(self.owner.runtime, self.active_input,
                list(self.owner.snapshot_ids))
        self.active_call_id = call_id
        await self.store.allocate_workbench_graph_call(self.owner, self.active_call_id, self.active_input)
        self.active_client = self.model_factory(self.roles, node["nodeId"], self.active_caller)
        temperature = model_record.get("temperature", model_record.get("frame", {}).get("modelSettings", {}).get("temperature"))
        output = model_record.get("actualOutputLimit", model_record.get("proof", {}).get("actualOutputLimit"))
        return {"messages": self.active_input.messages, "tools": self.active_input.tools,
            "temperature": temperature, "max_tokens": output, "timeout_sec": self.budget.remaining_seconds()}

    async def consume_cache_hit(self, state, node, prepared: WorkbenchCacheHit):
        original = self.active_input
        runtime = self.active_caller
        if not isinstance(original, WorkbenchModelInput) or runtime is None:
            raise NotReady("workbench_cache_hit_owned_input_not_provided")
        units = self.units.get(node["nodeId"], ())
        unit = next((candidate for candidate in units
            if candidate.descriptor["summaryNodeId"] == json.loads(original.record_json)["receipt"]["summaryNodeId"]), None)
        if unit is None or unit.route_raw != self.active_input_route_raw:
            raise NotReady("workbench_cache_hit_unit_binding_mismatch")
        if self.active_cache_summary is not None:
            summary = self.active_cache_summary
        else:
            caller = runtime.caller_request
            receipt = prepared.receipt
            completion = await self.source.verify_cache_hit_completion(runtime,
                owner=WorkbenchInputOwner(unit.route_raw, self.roles, self.lease), original=original,
                snapshot_ids=list(self.owner.snapshot_ids), hit=prepared)
            summary = await self.store.produce_workbench_cache_hit_summary(self.owner, original,
                unit.descriptor, completion, prepared)
        self.active_cache_summary = summary
        summary, commit = await self.store.prepare_workbench_summary_finish(self.owner, original, None)
        if summary is None:
            raise NotReady("workbench_cache_hit_summary_not_available")
        if commit is None:
            caller = runtime.caller_request
            unit.registered_node_version(self.transport, caller)
            registration = await self.transport.post("workbench/chunks/commit",
                self.source._envelope(caller, self.owner.snapshot_ids[0], snapshot_ids=list(self.owner.snapshot_ids),
                    **json.loads(unit.commit_context_json), operation="register", operationId="wu_" + uuid.uuid4().hex,
                    registrationPhase="route", registrations=[unit.descriptor]), actor_user_id=caller["actorUserId"],
                trace_id=caller["traceId"], response_audience="workbench-source-receipt")
            unit = replace(unit, registration_response=registration)
            node_version = unit.registered_node_version(self.transport, caller)
            self.units[node["nodeId"]] = tuple(unit if candidate.descriptor["summaryNodeId"] ==
                unit.descriptor["summaryNodeId"] else candidate for candidate in units)
            record = json.loads(original.record_json)
            request = self.source._envelope(caller, self.owner.snapshot_ids[0], snapshot_ids=list(self.owner.snapshot_ids),
                **json.loads(unit.commit_context_json), operation="finish",
                operationId="wf_" + jcs_sha256({"bindingId": original.binding_id, "resultRef": summary.receipt["resultRef"]})[:40],
                summaryNodeId=summary.receipt["summaryNodeId"], unitRouteHash=summary.receipt["unitRouteHash"],
                inputHash=summary.receipt["modelInputSemanticHash"],
                originalInputVerificationId=original.verification_id, expectedNodeVersion=node_version,
                resultRef=summary.receipt["resultRef"], state="complete",
                completionProofIds=record["sourceNamespaces"]["completionProofIds"])
            summary, commit = await self.store.prepare_workbench_summary_finish(self.owner, original, None, request)
        if summary is None or commit is None:
            raise NotReady("workbench_cache_hit_finish_request_not_sealed")
        if summary.finish_json is None:
            frozen_raw = jcs_bytes(commit)
            try:
                finished = await self.transport.post("workbench/chunks/commit", commit,
                    actor_user_id=commit["actorUserId"], trace_id=commit["traceId"],
                    response_audience="workbench-source-receipt")
            except (WorkbenchTransportError, TimeoutError, OSError):
                raise NotReady("workbench_cache_hit_finish_rpc_unknown") from None
            if finished.request_raw != frozen_raw:
                raise NotReady("workbench_cache_hit_finish_request_raw_changed")
            summary = await self.store.finish_workbench_summary(self.owner, summary, commit, finished)
        completed = getattr(self, "completed_summaries", {})
        completed.setdefault(node["nodeId"], {})[summary.receipt["summaryNodeId"]] = summary
        self.completed_summaries = completed
        return summary

    async def claim_model(self, call_id):
        await self.store.claim_workbench_graph_call(self.owner, call_id, self.active_input)

    async def model_end(self, call_id, usage, finish, response):
        summary, commit = None, None
        if isinstance(self.active_input, WorkbenchModelInput):
            original = self.active_input
            input_receipt = json.loads(original.record_json)["receipt"]
            units = self.units[input_receipt["nodeId"]]
            unit = next((candidate for candidate in units if candidate.descriptor["summaryNodeId"] == input_receipt["summaryNodeId"]), None)
            if unit is None or call_id != self.active_call_id or unit.route_raw != self.active_input_route_raw:
                raise NotReady("workbench_summary_model_unit_binding_mismatch")
            summary, commit = await self.store.prepare_workbench_summary_finish(self.owner, original, call_id)
            if summary is not None and summary.finish_json is not None:
                completed = getattr(self, "completed_summaries", {})
                completed.setdefault(input_receipt["nodeId"], {})[input_receipt["summaryNodeId"]] = summary
                self.completed_summaries = completed
                return
        if commit is None:
            record = await self.store.query_workbench_graph_call(self.owner, call_id, self.active_caller)
            if record["status"] != "committed":
                raise NotReady(record.get("reason", "workbench_model_reconciliation_required"))
            actual = record["response"]
            if (finish != "stop" or response.get("error") is not False or response.get("streamClosed") is not True
                    or response.get("text") != actual["text"] or response.get("calls") != actual["toolCalls"]
                    or response.get("finish") != actual["finishReason"] or actual["endKind"] != "eof"
                    or actual["errorCode"] is not None):
                raise NotReady("workbench_model_response_not_closed")
            if not isinstance(self.active_input, WorkbenchModelInput):
                return
            if summary is None:
                completion = await self.source.verify_completion(self.active_caller,
                    owner=WorkbenchInputOwner(unit.route_raw, self.roles, self.lease), original=original,
                    snapshot_ids=list(self.owner.snapshot_ids))
                summary = await self.store.produce_workbench_summary(self.owner, original, unit.descriptor,
                    completion, call_id, budget=self.budget.snapshot())
            receipt = summary.receipt
            caller = self.active_caller.caller_request
            if unit.registration_response is None:
                raise NotReady("workbench_unit_registration_witness_not_provided")
            unit.registered_node_version(self.transport, caller)
            registration = await self.transport.post("workbench/chunks/commit",
                self.source._envelope(caller, self.owner.snapshot_ids[0], snapshot_ids=list(self.owner.snapshot_ids),
                    **json.loads(unit.commit_context_json), operation="register", operationId="wu_" + uuid.uuid4().hex,
                    registrationPhase="route", registrations=[unit.descriptor]),
                actor_user_id=caller["actorUserId"], trace_id=caller["traceId"], response_audience="workbench-source-receipt")
            unit = replace(unit, registration_response=registration)
            node_version = unit.registered_node_version(self.transport, caller)
            self.units[input_receipt["nodeId"]] = tuple(unit if candidate.descriptor["summaryNodeId"] ==
                unit.descriptor["summaryNodeId"] else candidate for candidate in units)
            request = self.source._envelope(caller, self.owner.snapshot_ids[0], snapshot_ids=list(self.owner.snapshot_ids),
                **json.loads(unit.commit_context_json), operation="finish",
                operationId="wf_" + jcs_sha256({"bindingId": original.binding_id, "resultRef": receipt["resultRef"]})[:40],
                summaryNodeId=receipt["summaryNodeId"], unitRouteHash=receipt["unitRouteHash"],
                inputHash=receipt["modelInputSemanticHash"], originalInputVerificationId=original.verification_id,
                expectedNodeVersion=node_version, resultRef=receipt["resultRef"], state="complete",
                completionProofIds=list(json.loads(original.record_json)["sourceNamespaces"]["completionProofIds"]))
            summary, commit = await self.store.prepare_workbench_summary_finish(self.owner, original, call_id, request)
        if summary is None or commit is None:
            raise NotReady("workbench_summary_finish_request_not_sealed")
        if summary.finish_json is None:
            frozen_raw = jcs_bytes(commit)
            try:
                finished = await self.transport.post("workbench/chunks/commit", commit,
                    actor_user_id=commit["actorUserId"], trace_id=commit["traceId"],
                    response_audience="workbench-source-receipt")
            except (WorkbenchTransportError, TimeoutError, OSError):
                raise NotReady("workbench_summary_finish_rpc_unknown") from None
            if finished.request_raw != frozen_raw:
                raise NotReady("workbench_summary_finish_request_raw_changed")
            summary = await self.store.finish_workbench_summary(self.owner, summary, commit, finished)
        completed = getattr(self, "completed_summaries", {})
        completed.setdefault(input_receipt["nodeId"], {})[input_receipt["summaryNodeId"]] = summary
        self.completed_summaries = completed

    async def finish(self, state):
        if self.plan["planPhase"] == "system":
            completed = [node for node in state["nodes"].values() if node["status"] == "succeeded"]
            if len(completed) != len(self.plan["nodes"]):
                raise NotReady("workbench_system_model_not_closed")
            state["output"] = {"kind": "ModelResponse", "text": completed[-1]["text"], "finishReason": "stop"}
            await self.persist(state)
            return state
        required = [node for node in self.plan["nodes"] if node["required"] is True]
        if required:
            completed = getattr(self, "completed_summaries", {}).get(required[-1]["nodeId"], {})
            terminals = [summary for summary in completed.values()
                if json.loads(summary.finish_json)["response"]["logicalOutput"] is not None]
            if len(terminals) == 1:
                terminal = terminals[0]
                receipt = terminal.receipt
                if receipt["producerKind"] == "cache_hit":
                    state["output"] = {"kind": "WorkbenchCacheHit", "resultRef": receipt["resultRef"],
                        "receiptDigest": receipt["receiptDigest"], "cacheHitReceiptId": receipt["cacheHitReceiptId"],
                        "payload": terminal.payload}
                else:
                    # Preserve the real persisted ordinary ModelResponse as well as
                    # its separate typed summary reference. No extra model call.
                    state["output"] = json.loads(terminal.provenance_json)["closed"]["modelResult"]
        await self.persist(state)
        await self.store.save_workbench_job(self.owner, self.roles, state, self.budget.snapshot())
        if await self.cancellation():
            raise NotReady("workbench_job_cancelled_or_unconfirmed")
        final_node = required[-1]["nodeId"]
        caller = self.nodes[final_node].caller.caller_request
        reader, identity = self.seal_inputs[final_node]
        sealed = await self.transport.post("workbench/manifest/seal",
            self.source._envelope(caller, self.owner.snapshot_ids[0], snapshot_ids=list(self.owner.snapshot_ids),
                readerId=reader, summaryIdentityHash=identity),
            actor_user_id=caller["actorUserId"], trace_id=caller["traceId"],
            response_audience="workbench-source-receipt")
        if sealed.body["accepted"] is not True or sealed.body["coverage"]["complete"] is not True:
            raise NotReady("workbench_job_completion_not_provided")
        await self._commit_verified_caches()
        return state

    async def _commit_verified_caches(self) -> None:
        if self.plan["planPhase"] != "logical":
            return
        completed_by_node = getattr(self, "completed_summaries", {})
        for definition in self.plan["nodes"]:
            if definition.get("required") is not True:
                continue
            node_id = definition["nodeId"]
            completed = completed_by_node.get(node_id, {})
            if not completed:
                continue
            runtime = await self.node_runtime(node_id)
            caller = runtime.caller.caller_request
            for unit in self.units.get(node_id, ()):
                summary = completed.get(unit.descriptor["summaryNodeId"])
                if summary is None or summary.finish_json is None:
                    continue
                receipt = summary.receipt
                if receipt.get("producerKind") != "model_call" or receipt.get("resultState") != "complete":
                    continue
                provenance = json.loads(summary.provenance_json)
                descriptor = provenance.get("descriptor")
                input_record = provenance.get("input")
                input_receipt = input_record.get("receipt") if isinstance(input_record, dict) else None
                cache_identity = input_record.get("cacheIdentity") if isinstance(input_record, dict) else None
                history_closure = input_record.get("historyClosure") if isinstance(input_record, dict) else None
                if (not isinstance(descriptor, dict) or not isinstance(input_receipt, dict)
                        or input_receipt.get("cacheEligible") is not True
                        or not isinstance(cache_identity, dict) or not isinstance(history_closure, dict)
                        or not isinstance(input_receipt.get("cacheKey"), str)
                        or input_receipt["cacheKey"] != jcs_sha256(cache_identity)):
                    continue
                unit_kind = descriptor.get("unitKind")
                finish_body = json.loads(summary.finish_json).get("response", {})
                is_piece = unit_kind == "piece" and isinstance(descriptor.get("catalogId"), str)
                is_logical_root = (unit_kind == "root" and descriptor.get("unitRole") == "logical_terminal"
                    and descriptor.get("exportsLogical") is True and descriptor.get("catalogId") is None
                    and isinstance(finish_body.get("logicalOutput"), dict))
                if not is_piece and not is_logical_root:
                    continue
                payload_bytes = len(summary.payload_json)
                if not 1 <= payload_bytes <= 65536 or receipt["resultRef"]["ledgerOwnerId"] != self.owner.runtime.ledger_owner_id:
                    continue
                chats_by_id = {item["chatId"]: item for item in history_closure.get("chats", [])
                    if isinstance(item, dict) and type(item.get("chatId")) is int}
                if is_piece:
                    raw_chats = {binding["source"]["chatId"] for binding in descriptor.get("rawSourceBindings", [])}
                    if len(raw_chats) != 1:
                        continue
                    chat_entry = chats_by_id.get(next(iter(raw_chats)))
                    if chat_entry is None:
                        continue
                    source_version = {"appendVersion": chat_entry["appendVersion"], "mutationVersion": chat_entry["mutationVersion"]}
                else:
                    if not chats_by_id:
                        continue
                    source_version = {"chats": [{"chatId": chat_id, "appendVersion": chats_by_id[chat_id]["appendVersion"],
                        "mutationVersion": chats_by_id[chat_id]["mutationVersion"]} for chat_id in sorted(chats_by_id)]}
                owner_call_id = receipt["producerCallId"]
                fingerprint = receipt["callFingerprint"]
                ledger_owner_id = self.owner.runtime.ledger_owner_id
                op_seed = {"bindingId": summary.binding_id, "resultRef": receipt["resultRef"], "attemptId": caller["attemptId"]}
                lease_op_id = "wl_" + jcs_sha256(op_seed)[:40]
                common = {"environmentId": cache_identity["environmentId"], "cacheKey": input_receipt["cacheKey"],
                    "cacheIdentity": cache_identity, "unitRouteHash": receipt["unitRouteHash"],
                    "inputSemanticProof": input_record["proof"], "readerId": input_record["sourceNamespaces"]["readerId"],
                    "parentResultBindings": input_record["parentResultBindings"],
                    "ownerCallId": owner_call_id, "fingerprint": fingerprint, "ledgerOwnerId": ledger_owner_id}
                lease_request = self.source._envelope(caller, self.owner.snapshot_ids[0],
                    snapshot_ids=list(self.owner.snapshot_ids), **common, operationId=lease_op_id,
                    ttlSeconds=60, cacheWriteMaxBytes=payload_bytes)
                meta = {"summaryNodeId": descriptor["summaryNodeId"], "unitKind": unit_kind, "cacheKey": input_receipt["cacheKey"]}

                async def report_incomplete(reason: str) -> None:
                    await self.emit("stage", {"stage": "workbench_cache_writeback", "status": "incomplete",
                        "reason": reason, **meta})

                async def try_reconcile(lease_body: dict[str, object]) -> tuple[str, int | None]:
                    previous = lease_body.get("previous")
                    token = lease_body.get("reconcileToken")
                    proof = await self.store.workbench_cache_reconcile_proof(self.owner, previous, token)
                    if proof is None:
                        return "reconcile_evidence_unavailable", None
                    reconcile_op_id = "wr_" + jcs_sha256({**op_seed, "previousFence": previous["fencingToken"]})[:40]
                    reconcile_request = self.source._envelope(caller, self.owner.snapshot_ids[0],
                        snapshot_ids=list(self.owner.snapshot_ids), **common, operationId=reconcile_op_id,
                        reconcileToken=token, ledgerProof=proof)
                    try:
                        reconcile_response = await self.transport.post("workbench/summary-cache/reconcile",
                            reconcile_request, actor_user_id=caller["actorUserId"], trace_id=caller["traceId"],
                            response_audience="workbench-source-receipt")
                    except (WorkbenchTransportError, TimeoutError, OSError) as err:
                        return getattr(err, "reason", "cache_reconcile_failed"), None
                    body = reconcile_response.body
                    if body.get("state") == "cache_present":
                        return "cache_present", None
                    new_fence = body.get("fencingToken")
                    if body.get("acquired") is True and type(new_fence) is int and new_fence >= 1:
                        return "acquired", new_fence
                    return str(body.get("state") or "cache_reconcile_rejected"), None

                async def release_owned(fence: int) -> None:
                    try:
                        await self.transport.post("workbench/summary-cache/release", {
                            "actorUserId": caller["actorUserId"], "traceId": caller["traceId"],
                            "sessionId": caller["sessionId"], "runId": caller["runId"],
                            "attemptId": caller["attemptId"], "manifestId": caller["manifestId"],
                            "environmentId": cache_identity["environmentId"], "cacheKey": input_receipt["cacheKey"],
                            "ownerCallId": owner_call_id, "fingerprint": fingerprint,
                            "ledgerOwnerId": ledger_owner_id, "fencingToken": fence},
                            actor_user_id=caller["actorUserId"], trace_id=caller["traceId"],
                            response_audience="workbench-source-receipt")
                    except (WorkbenchTransportError, TimeoutError, OSError):
                        pass

                def build_commit(fence: int) -> dict[str, object]:
                    return self.source._envelope(caller, self.owner.snapshot_ids[0],
                        snapshot_ids=list(self.owner.snapshot_ids), **common,
                        operationId="wc_" + jcs_sha256({**op_seed, "fencingToken": fence})[:40],
                        fencingToken=fence, payload=summary.payload,
                        payloadSha256=receipt["semanticPayloadSha256"], sourceRefs=summary.sources,
                        sourceVersion=source_version,
                        completionProofIds=list(input_record["sourceNamespaces"]["completionProofIds"]),
                        originalInputVerificationId=receipt["inputVerificationId"],
                        summaryResultRef=receipt["resultRef"], summaryReceiptDigest=receipt["receiptDigest"])

                try:
                    lease_body = (await self.transport.post("workbench/summary-cache/lease", lease_request,
                        actor_user_id=caller["actorUserId"], trace_id=caller["traceId"],
                        response_audience="workbench-source-receipt")).body
                except (WorkbenchTransportError, TimeoutError, OSError) as err:
                    await report_incomplete(getattr(err, "reason", "cache_lease_failed"))
                    continue
                if lease_body.get("state") == "cache_present":
                    continue
                if lease_body.get("state") == "reconcile_required":
                    outcome, fencing_token = await try_reconcile(lease_body)
                    if outcome == "cache_present":
                        continue
                    if outcome != "acquired" or fencing_token is None:
                        await report_incomplete(outcome)
                        continue
                else:
                    token = lease_body.get("fencingToken")
                    if lease_body.get("acquired") is not True or type(token) is not int or token < 1:
                        await report_incomplete(str(lease_body.get("state") or "cache_lease_not_acquired"))
                        continue
                    fencing_token = token
                commit_request = build_commit(fencing_token)
                try:
                    commit_body = (await self.transport.post("workbench/summary-cache/commit", commit_request,
                        actor_user_id=caller["actorUserId"], trace_id=caller["traceId"],
                        response_audience="workbench-source-receipt")).body
                    if commit_body.get("cached") is False:
                        await report_incomplete(str(commit_body.get("status") or "not_cached"))
                    continue
                except (WorkbenchTransportError, TimeoutError, OSError) as err:
                    reason = getattr(err, "reason", "cache_commit_unknown")
                    definitive_4xx = isinstance(err, WorkbenchTransportError) and reason.startswith("workbench_http_4")
                if definitive_4xx:
                    await release_owned(fencing_token)
                    await report_incomplete(reason)
                    continue
                # Unknown commit outcome: first replay exact idempotent commit operation once.
                try:
                    replay_body = (await self.transport.post("workbench/summary-cache/commit", commit_request,
                        actor_user_id=caller["actorUserId"], trace_id=caller["traceId"],
                        response_audience="workbench-source-receipt")).body
                    if replay_body.get("cached") is False:
                        await report_incomplete(str(replay_body.get("status") or "not_cached"))
                    continue
                except (WorkbenchTransportError, TimeoutError, OSError):
                    pass
                # Probe authoritative Java state via read-safe idempotent lease check.
                try:
                    probe_body = (await self.transport.post("workbench/summary-cache/lease", lease_request,
                        actor_user_id=caller["actorUserId"], trace_id=caller["traceId"],
                        response_audience="workbench-source-receipt")).body
                except (WorkbenchTransportError, TimeoutError, OSError) as err:
                    await report_incomplete(getattr(err, "reason", "cache_commit_state_unknown"))
                    continue
                if probe_body.get("state") == "cache_present":
                    continue
                if probe_body.get("state") == "reconcile_required":
                    outcome, recovered_fence = await try_reconcile(probe_body)
                    if outcome == "cache_present":
                        continue
                    if outcome == "acquired" and recovered_fence is not None:
                        try:
                            recovered_body = (await self.transport.post("workbench/summary-cache/commit",
                                build_commit(recovered_fence), actor_user_id=caller["actorUserId"],
                                trace_id=caller["traceId"], response_audience="workbench-source-receipt")).body
                            if recovered_body.get("cached") is False:
                                await report_incomplete(str(recovered_body.get("status") or "not_cached"))
                            continue
                        except (WorkbenchTransportError, TimeoutError, OSError) as err:
                            rec_reason = getattr(err, "reason", "cache_commit_unknown")
                            if isinstance(err, WorkbenchTransportError) and rec_reason.startswith("workbench_http_4"):
                                await release_owned(recovered_fence)
                            await report_incomplete(rec_reason)
                            continue
                    await report_incomplete(outcome)
                    continue
                await report_incomplete(reason)


class CommittedResults:
    """Only the real T1 durable-result API; deliberately NOT a full T1 port.

    A cache miss proves no durable result, NOT absent/unattempted. It cannot be
    used as query/claim or as T4B CallJournal.begin/finish/reject.
    """
    def __init__(self, store, thread_id):
        self.store, self.thread_id = store, thread_id

    async def get(self, kind, call_id, fingerprint):
        return await self.store.committed(self.thread_id, kind, call_id, fingerprint)

    async def put(self, kind, call_id, fingerprint, result):
        await self.store.commit(self.thread_id, kind, call_id, fingerprint, result)
        winner = await self.get(kind, call_id, fingerprint)
        if winner is None:
            raise NotReady('Commit identity/fingerprint conflict')
        return winner  # first durable wins, never the losing local result

    async def query(self, call_id):
        raise NotReady('T1 authoritative pending/absent reconciliation unavailable')


class EfficiencyAdapter:
    """One RunBudget + one SharedFactReader, injected for the entire run.

    resolve_bundle must restore live authorized FactPages, not format raw private
    checkpoint content. owner factory constructs reader with await_guard=budget.guard
    and restored message_watermarks. No new() here, including on resume.
    """
    def __init__(self, budget, reader, facts_module, queries, save_manifest,
                 resolve_bundle, assemble_messages, view_tokens, parse_scope):
        self.budget, self.reader, self.facts_module = budget, reader, facts_module
        self.queries, self.save_manifest, self.resolve_bundle = queries, save_manifest, resolve_bundle
        self.assemble_messages, self.view_tokens, self.parse_scope = assemble_messages, view_tokens, parse_scope

    async def prepare(self, state, node, scope):
        if self.save_manifest is None:
            raise NotReady('T1 durable fact reference snapshot hook unavailable')
        pages = []
        for query in self.queries(state, node, scope):
            pages.append(await self.reader.read_page(query, scope=self.parse_scope(scope)))
        bundle = self.facts_module.FactBundle(tuple(pages))
        return await self.save_manifest(state, bundle)

    async def select(self, manifest, state, node, scope):
        if self.resolve_bundle is None:
            raise NotReady('T1/T3 authorized fact reference hydration unavailable')
        bundle = await self.resolve_bundle(state, manifest, self.parse_scope(scope))
        view = await self.reader.view(bundle, self.view_tokens, scope=self.parse_scope(scope))
        # coverage is the actual owner structure serialized in view.text, not new read/usage counts.
        rendered = json.loads(view.text)
        coverage = rendered['coverage']
        return dict(factIds=[f"{m['chatId']}:{m['messageId']}" for m in rendered['messages']],
                    sourceIds=list(view.source_call_ids), content=view.text,
                    partial=view.partial, coverage=coverage)

    async def model_context(self, state, node, scope, schemas):
        selected = await self.select(state['facts'], state, node, scope)
        return await self.assemble_messages(state, node, scope, schemas, selected)
        # stream_model performs the real ContextBudget.fit on this complete frame.


class ExecutorAdapter:
    """Owner supplies a separately bound executor for every node/child/new grant.

    factory(identity, role, node_id, scope) must use actual ToolExecutor/McpContext
    or GuardedExecutor/ExecutionContext + RunSnapshot. Never return a bound parent
    executor for a child. No connection cache/manager is implemented here.
    authorize is the current T2 ∩ T4B cache/dispatch/release permission hook.
    result_mapper consumes actual envelope + latency + trusted journal receipt;
    it MUST NOT infer SUCCESS/executed from merely returning a dict.
    """
    def __init__(self, factory, authorize, close_nodes, result_mapper,
                 message_query=None, reader=None, parse_scope=None):
        self.factory, self.authorizer, self.close_nodes = factory, authorize, close_nodes
        self.result_mapper = result_mapper
        self.message_query, self.reader, self.parse_scope = message_query, reader, parse_scope

    async def schemas(self, identity, role, scope):
        # T5 currently has one node per role; no inferred ID for multi-node roles.
        executor = await self.factory(identity, role, role, scope)
        if callable(getattr(executor, 'public_schemas', None)):
            return await executor.public_schemas()  # T4B, not its ToolIdentity tuple
        return await executor.schemas()  # T4A/ToolExecutor function schemas

    async def authorize(self, identity, role, scope, call):
        return await self.authorizer(identity, role, scope, call)

    async def execute(self, identity, scope, call_id, call):
        role, node_id = call['role'], call['nodeId']
        actual = dict(identity, agentId=call['agentId'], nodeId=node_id)
        if not await self.authorizer(actual, role, scope, call):
            raise PermissionError('Tool authorization denied')
        # Trusted catalog resolver must identify internal message tools, including
        # namespaced names. Missing resolver fails closed for ALL tools.
        if self.message_query is None:
            raise NotReady('T4 trusted message-tool routing hook unavailable')
        query = self.message_query(call, scope)
        if query is not None:
            if self.reader is None or self.parse_scope is None:
                raise NotReady('SharedFactReader message route unavailable')
            page = await self.reader.read_page(query, scope=self.parse_scope(scope))
            return await self.result_mapper(actual, scope, call, page)
        executor = await self.factory(actual, role, node_id, scope)
        execute = getattr(executor, 'execute_named', None)  # T4B
        if not callable(execute):
            execute = getattr(executor, 'execute', None)  # T4A/ToolExecutor
        if not callable(execute) or self.result_mapper is None:
            raise NotReady('Actual executor/result receipt adapter unavailable')
        # T4B's guarded executor takes the call id by position; the run's own
        # ToolExecutor (T1 / T4A) takes it by keyword. Either way it is always sent.
        for extra in ((call_id,), None):
            args, kwargs = (call['name'], call['arguments'], *(extra or ())), ({} if extra else {'call_id': call_id})
            try:
                inspect.signature(execute).bind(*args, **kwargs)
            except (TypeError, ValueError):
                continue
            value = await execute(*args, **kwargs)
            break
        else:
            raise NotReady('ToolExecutor stable call_id signature unavailable')
        return await self.result_mapper(actual, scope, call, value)

    async def close(self, identity, node_ids):
        await self.close_nodes(identity, node_ids)  # actual owner lifecycle, no new sessions


async def run_owned(ports, invoke):
    """Wrap owner-provided compiled-subgraph invocation, not a new orchestrator."""
    async with ports.budget.run_scope():
        return await invoke()
