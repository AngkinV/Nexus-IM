"""Pydantic schemas matching the Java <-> Python contract.

See `agent开发文档/Java 网关与 Python Agent 接口契约.md` §6.
"""
from __future__ import annotations

from typing import Annotated, Any, Literal
from pydantic import BaseModel, ConfigDict, Field, StrictInt, StrictStr, field_validator, model_serializer, model_validator
from .efficiency.jcs import jcs_sha256
from .scope import AuthorizedScope, epoch


class Actor(BaseModel):
    userId: int
    username: str = "unknown"


class PresetSnapshot(BaseModel):
    """Creation-time Java-owned persona, not a role lookup or a resource capability.

    All six keys (including nullable content) match AgentSessionDtos.PresetSnapshot.
    No credentials, chat/KB/MCP grants, or mutable role references are accepted.
    """
    model_config = ConfigDict(extra="forbid", frozen=True, revalidate_instances="always")
    presetId: StrictInt = Field(ge=1, le=9223372036854775807)
    presetVersion: StrictInt = Field(ge=0, le=9223372036854775807)
    name: StrictStr = Field(min_length=1, max_length=50)
    traits: StrictStr | None = Field(max_length=4096)
    tone: StrictStr | None = Field(max_length=4096)
    background: StrictStr | None = Field(max_length=4096)

    @field_validator("name")
    @classmethod
    def non_blank_name(cls, value: str) -> str:
        if not value.strip():
            raise ValueError("Preset name must not be blank")
        return value  # Preserve original content, never normalize history on read.

    @field_validator("name", "traits", "tone", "background")
    @classmethod
    def unicode_text(cls, value: str | None) -> str | None:
        if value is not None and any(0xD800 <= ord(ch) <= 0xDFFF for ch in value):
            raise ValueError("Preset text must be valid Unicode")
        return value

    @model_validator(mode="after")
    def storage_limit(self):
        if len(self.model_dump_json().encode("utf-8")) > 60_000:
            raise ValueError("Preset snapshot exceeds storage limit")
        return self


class Session(BaseModel):
    sessionId: str
    operationType: str  # ASSISTANT_CHAT | CHAT_SUMMARY | TODO_EXTRACT | REPLY_SUGGEST
    # Only Java may supply this, after reading the authenticated actor's persistent session.
    # Omit null on serialization too, so legacy checkpoint/request shapes are unchanged.
    presetSnapshot: PresetSnapshot | None = Field(default=None, exclude_if=lambda value: value is None)
    # Module B: optional knowledge base bound to this turn. When set, the
    # orchestrator runs the user's input through knowledge_rag.retrieve()
    # and injects a kb_context block into the system prompt.
    linkedKbId: str | None = None

    @model_validator(mode="before")
    @classmethod
    def reject_mutable_preset_binding(cls, value):
        if isinstance(value, dict) and {"presetId", "presetVersion", "expectedPresetVersion", "presetSnapshotJson"}.intersection(value):
            raise ValueError("Session presets require the closed creation-time snapshot")
        return value


class AttachmentRef(BaseModel):
    """One uploaded file, resolved by Java. Content is text Java extracted or the raw text."""
    id: str = Field(min_length=1, max_length=64)
    fileName: str = Field(min_length=1, max_length=200)
    content: str = ""
    sha256: str | None = None


class ContextMessage(BaseModel):
    role: Literal["user", "assistant"]
    content: str = Field(max_length=6000)


class ContextMemory(BaseModel):
    scopeKey: str = Field(pattern=r"^[a-f0-9]{64}$")
    sessionGeneration: int = Field(ge=1)
    messages: list[ContextMessage] = Field(default_factory=list, max_length=40)
    summary: str = Field(default="", max_length=3200)
    summaryThrough: int = Field(default=0, ge=0)
    source: Literal["mysql"]
    recalled: list[str] = Field(default_factory=list,max_length=8)
    memoryIds: list[int] = Field(default_factory=list,max_length=8)
    memoryStatus: Literal["unconfigured","configured","ready","failed","rebuilding"] = "unconfigured"
    memoryIndexed: int = Field(default=0,ge=0)
    memoryError: str = Field(default="",max_length=160)


class KnowledgeResult(BaseModel):
    status: Literal["disabled", "unconfigured", "failed", "ready-empty", "ready-hits"]
    chunks: list[dict[str, Any]] = Field(default_factory=list)


class InputPayload(BaseModel):
    knowledgeResult: KnowledgeResult | None = None
    contextMemory: ContextMemory | None = None
    text: str
    chatId: int | None = None
    # Java validates these source/reply rows under the current Scope before the persistent run starts.
    # They cause real scoped tool reads before the first model call, not write authorization.
    requiredMessageIds: list[int] = Field(default_factory=list, max_length=2)

    @field_validator("requiredMessageIds", mode="before")
    @classmethod
    def canonical_message_references(cls, values):
        if not isinstance(values, list) or any(type(value) is not int or value < 1 or value > 9223372036854775807 for value in values):
            raise ValueError("canonical positive message references required")
        if len(values) != len(set(values)):
            raise ValueError("duplicate message references")
        return values

    # Resolved by Java; the model sees the text, and the source list cites it as A1, A2…
    attachments: list[AttachmentRef] = Field(default_factory=list, max_length=4)

    # Mode B specific extras (forwarded as-is from Java; tolerated as optional)
    summaryRangeType: str | None = None
    rangeValue: int | None = None
    outputStyle: str | None = None
    targetMessageId: int | None = None
    targetMessageContent: str | None = None
    tone: str | None = None
    length: str | None = None


class Options(BaseModel):
    maxIterations: int = Field(default=6, ge=1, le=32, strict=True)
    maxOutputTokens: int | None = Field(default=None, ge=1, le=2147483647, strict=True)
    # Compatibility input only. Absence never opts into thinking or a vendor budget.
    thinking: bool | None = Field(default=None, strict=True, exclude=True)
    reasoningEffort: Literal["none", "minimal", "low", "medium", "high", "xhigh", "max"] | None = None

    @field_validator('reasoningEffort')
    @classmethod
    def compatible_reasoning(cls, value, info):
        thinking = info.data.get('thinking')
        if value is not None and ((thinking is False and value != 'none')
                                  or (thinking is True and value == 'none')):
            raise ValueError('reasoningEffort conflicts with thinking')
        return value

    @field_validator('maxOutputTokens', mode='before')
    @classmethod
    def automatic_output(cls, value):
        return None if value == 'auto' else value
    temperature: float = Field(default=0.2, ge=0, le=2, strict=True, allow_inf_nan=False)
    # Both are opt-in: an ordinary turn runs one assistant and no search.
    collaborationEnabled: bool = Field(default=False, strict=True)
    webSearchEnabled: bool = Field(default=False, strict=True)


RUN_ID_PATTERN = r"^[A-Za-z0-9_-]{8,64}$"


WorkbenchId = Annotated[int, Field(strict=True, ge=1, le=9223372036854775807)]
WorkbenchHash = Annotated[str, Field(strict=True, pattern=r"^[a-f0-9]{64}$")]


class WorkbenchPayload(BaseModel):
    model_config = ConfigDict(strict=True, extra="forbid", frozen=True)


class WorkbenchRequest(WorkbenchPayload):
    version: int = Field(ge=2, le=2)
    executionMode: Literal["auto", "single", "manual"]
    goals: list[Literal["summary", "todo", "reply", "review"]] = Field(max_length=4)
    historyMode: Literal["day1", "day7", "all", "custom"]
    mediaPolicy: Literal["metadata_only"]
    roleProfileIds: list[WorkbenchId] = Field(max_length=8)

    @model_validator(mode="after")
    def complete_selection(self):
        if (len(set(self.goals)) != len(self.goals)
                or len(set(self.roleProfileIds)) != len(self.roleProfileIds)
                or (self.executionMode != "auto" and not self.goals)
                or (self.executionMode == "manual" and not self.roleProfileIds)):
            raise ValueError("workbench_selection_invalid")
        return self


class WorkbenchCapability(WorkbenchPayload):
    profileId: WorkbenchId
    profileVersion: int = Field(ge=0, le=9223372036854775807)
    role: str = Field(min_length=1, max_length=256)


class WorkbenchConfig(WorkbenchPayload):
    configSchemaVersion: Literal["wb-safe-config-v1"]
    taskSchemaVersion: Literal["wb-task-2"]
    promptVersion: Literal["wb-prompt-1"]
    pieceInstructionVersion: Literal["wb-piece-render-v2"]
    outputSchemaVersion: Literal["wb-summary-1"]
    outputLanguage: Literal["auto"]
    visibilityPolicyVersion: Literal["wb-visible-text-v1"]
    outputLimitPolicyVersion: Literal["wb-output-limit-v1"]
    configHash: WorkbenchHash

    @model_validator(mode="after")
    def content_hash(self):
        if self.configHash != jcs_sha256(self.model_dump(exclude={"configHash"})):
            raise ValueError("workbench_config_invalid")
        return self


class WorkbenchSemanticScope(WorkbenchPayload):
    chatIds: list[WorkbenchId]
    contactUserIds: list[WorkbenchId]
    fromInclusiveMs: StrictInt | None
    toExclusiveMs: StrictInt | None
    timeZone: str = Field(min_length=1, max_length=256)
    visibilityPolicyVersion: Literal["wb-visible-text-v1"]


class WorkbenchTaskOptions(WorkbenchPayload):
    reasoningEffort: Literal["none", "minimal", "low", "medium", "high", "xhigh", "max"] | None = Field(default=None, exclude_if=lambda value: value is None)
    visibility: str = Field(min_length=1, max_length=64)
    maxOutputTokens: int | None = Field(ge=1, le=2147483647)
    temperature: float = Field(ge=0, le=2, allow_inf_nan=False)
    maxIterations: int = Field(ge=1, le=32)
    collaborationEnabled: bool
    webSearchEnabled: bool


class WorkbenchTask(WorkbenchPayload):
    requestSchemaVersion: Literal["wb-task-request-v1"]
    operationType: str = Field(min_length=1, max_length=64)
    goals: list[Literal["summary", "todo", "reply", "review"]] = Field(max_length=4)
    historyMode: Literal["day1", "day7", "all", "custom"]
    mediaPolicy: Literal["metadata_only"]
    options: WorkbenchTaskOptions


class WorkbenchControl(WorkbenchPayload):
    definitionVersion: int = Field(ge=1, le=1)
    controlDefinitionId: str = Field(min_length=1, max_length=256)
    actorUserId: WorkbenchId
    sessionId: str = Field(min_length=1, max_length=256)
    runId: str = Field(pattern=RUN_ID_PATTERN)
    controlNodeId: Literal["coordinator-0"]
    controlAgentId: Literal["coordinator"]
    nodePolicyKind: Literal["control"]
    policyVersion: Literal["wb-control-1"]
    authorizationScope: WorkbenchSemanticScope
    dataReadScope: None
    rawRead: bool
    modelDispatch: bool
    allowedAccessKinds: list[Literal[
        "caller.control-confirm", "manifest.open-existing", "manifest.validate",
        "manifest.coverage", "manifest.account", "role.system-resolve", "role.logical-resolve",
        "leases.acquire", "leases.renew", "refs.pin", "refs.renew",
    ]] = Field(min_length=11, max_length=11)
    manifestId: str = Field(min_length=1, max_length=256)
    configHash: WorkbenchHash
    catalogVersion: Literal["wb-role-catalog-v1"]
    safeConfig: WorkbenchConfig
    taskRequest: WorkbenchTask
    createdAt: StrictInt
    expiresAt: StrictInt
    policyHash: WorkbenchHash

    @model_validator(mode="after")
    def control_integrity(self):
        if (self.rawRead or self.modelDispatch or self.expiresAt <= self.createdAt
                or len(set(self.allowedAccessKinds)) != len(self.allowedAccessKinds)
                or self.configHash != self.safeConfig.configHash
                or self.policyHash != jcs_sha256(dict(allowedAccessKinds=self.allowedAccessKinds,
                                                     rawRead=False, modelDispatch=False))):
            raise ValueError("workbench_control_invalid")
        return self


class WorkbenchBootstrap(WorkbenchPayload):
    version: int = Field(ge=2, le=2)
    catalogVersion: Literal["wb-role-catalog-v1"]
    defaultProviderId: WorkbenchId | None
    capabilities: list[WorkbenchCapability] = Field(max_length=8)
    configHash: WorkbenchHash
    manifestId: str = Field(min_length=1, max_length=256)
    controlDefinition: WorkbenchControl

    @model_validator(mode="after")
    def bootstrap_integrity(self):
        if (self.configHash != self.controlDefinition.configHash
                or self.manifestId != self.controlDefinition.manifestId):
            raise ValueError("workbench_bootstrap_invalid")
        return self


class InvokeRequest(BaseModel):
    @model_validator(mode="before")
    @classmethod
    def reject_misplaced_preset_snapshot(cls, value):
        if isinstance(value, dict):
            if ({"workbench", "workbenchBootstrap"}.intersection(value)
                    and (value.get("workbench") is None or value.get("workbenchBootstrap") is None)):
                raise ValueError("workbench_pair_required")
            for block in (value, value.get("input"), value.get("options")):
                if isinstance(block, dict) and {"presetSnapshot", "presetSnapshotJson", "sessionPresetSnapshot", "presetId", "expectedPresetVersion"}.intersection(block):
                    raise ValueError("Preset snapshot is only accepted in the signed session contract")
        return value

    scope: AuthorizedScope | None = None
    traceId: str
    actor: Actor
    session: Session
    input: InputPayload
    options: Options = Field(default_factory=Options)
    # Identifies this turn for checkpoint resume; generated here when Java omits it.
    runId: str | None = Field(default=None, pattern=RUN_ID_PATTERN)
    # Set on a retry: the run whose answer this one supersedes.
    retryOfRunId: str | None = Field(default=None, pattern=RUN_ID_PATTERN)
    workbench: WorkbenchRequest | None = Field(default=None, exclude_if=lambda value: value is None)
    workbenchBootstrap: WorkbenchBootstrap | None = Field(default=None, exclude_if=lambda value: value is None)

    @model_validator(mode="after")
    def bind_workbench(self):
        if self.workbench is None:
            return self
        if self.scope is None or self.runId is None:
            raise ValueError("workbench_owned_scope_required")
        control = self.workbenchBootstrap.controlDefinition
        if ((control.actorUserId, control.sessionId, control.runId)
                != (self.actor.userId, self.session.sessionId, self.runId)
                or (self.scope.actorUserId, self.scope.sessionId, self.scope.runId)
                != (self.actor.userId, self.session.sessionId, self.runId)
                or control.authorizationScope.model_dump() != dict(
                    chatIds=self.scope.chatIds, contactUserIds=self.scope.contactUserIds,
                    fromInclusiveMs=epoch(self.scope.timeRange.fromInclusive),
                    toExclusiveMs=epoch(self.scope.timeRange.toExclusive),
                    timeZone=self.scope.timeRange.timeZone, visibilityPolicyVersion="wb-visible-text-v1")
                or [capability.profileId for capability in self.workbenchBootstrap.capabilities] != self.workbench.roleProfileIds
                or control.taskRequest.operationType != self.session.operationType
                or control.taskRequest.goals != self.workbench.goals
                or control.taskRequest.historyMode != self.workbench.historyMode
                or control.taskRequest.mediaPolicy != self.workbench.mediaPolicy
                or control.taskRequest.options.model_dump(exclude={"visibility"}, exclude_none=True) != self.options.model_dump(exclude_none=True)
                or (self.workbench.historyMode == "custom"
                    and (self.scope.timeRange.fromInclusive is None or self.scope.timeRange.toExclusive is None))):
            raise ValueError("workbench_binding_invalid")
        return self


class WorkbenchModelBinding(WorkbenchPayload):
    provider: str
    baseUrl: str | None
    model: str


class WorkbenchRunSnapshot(WorkbenchPayload):
    protocol: Literal["workbench-v2"]
    request: InvokeRequest
    model: WorkbenchModelBinding | None
    producerAttemptId: str = Field(pattern=RUN_ID_PATTERN)

    @model_validator(mode="after")
    def workbench_only(self):
        if self.request.workbench is None:
            raise ValueError("workbench_snapshot_invalid")
        return self


class ResumeRequest(BaseModel):
    @model_validator(mode="before")
    @classmethod
    def reject_client_preset_snapshot(cls, value):
        if (isinstance(value, dict) and {"workbench", "workbenchBootstrap"}.intersection(value)
                and (value.get("workbench") is None or value.get("workbenchBootstrap") is None)):
            raise ValueError("workbench_pair_required")
        if isinstance(value, dict) and {"presetSnapshot", "presetSnapshotJson"}.intersection(value):
            raise ValueError("Resume uses the immutable server checkpoint preset, never a client snapshot")
        return value

    scope: AuthorizedScope | None = None
    traceId: str
    actor: Actor
    sessionId: str
    # Java reads this full immutable snapshot from the owned session, not the public ResumeRequest.
    sessionPresetSnapshot: PresetSnapshot | None = Field(default=None, exclude_if=lambda value: value is None)
    runId: str = Field(pattern=RUN_ID_PATTERN)
    workbench: WorkbenchRequest | None = Field(default=None, exclude_if=lambda value: value is None)
    workbenchBootstrap: WorkbenchBootstrap | None = Field(default=None, exclude_if=lambda value: value is None)


class RunQuery(BaseModel):
    actor: Actor
    sessionId: str


class ToolCallSummary(BaseModel):
    toolName: str
    status: str  # SUCCESS | FAILED | TIMEOUT
    latencyMs: int
    error: str | None = None
    callId: str | None = None


class TokenUsage(BaseModel):
    inputTokens: int | None = 0
    outputTokens: int | None = 0
    totalTokens: int | None = 0


class TodoItem(BaseModel):
    owner: str | None = None
    task: str = Field(min_length=1)
    dueAt: str | None = None
    confidence: float | None = Field(default=None, ge=0, le=1)


class TodoExtractOutput(BaseModel):
    todos: list[TodoItem]


class ReplySuggestOutput(BaseModel):
    draft: str = Field(min_length=1)
    alternatives: list[str] = Field(default_factory=list)

    @field_validator("draft")
    @classmethod
    def _non_blank_draft(cls, value: str) -> str:
        trimmed = value.strip()
        if not trimmed:
            raise ValueError("draft must not be blank")
        return trimmed


class ModeBReadEvidence(BaseModel):
    """Engine-produced reading evidence, never model/user declared content.

    None at InvokeResult means unknown. A valid evidence object with no message
    IDs and a successful call means a real empty read, not missing evidence.
    """
    model_config = ConfigDict(strict=True, extra="forbid")
    operationType: Literal["CHAT_SUMMARY", "TODO_EXTRACT", "REPLY_SUGGEST"]
    actorUserId: int = Field(gt=0)
    chatId: int = Field(gt=0)
    sessionId: str = Field(min_length=1, max_length=128)
    runId: str = Field(pattern=RUN_ID_PATTERN)
    scopeKey: str = Field(pattern=r"^[a-f0-9]{64}$")
    sessionGeneration: int = Field(gt=0)
    targetMessageId: int | None = Field(default=None, gt=0)
    messageIds: list[Annotated[int, Field(strict=True, gt=0)]] = Field(max_length=200)
    successfulCallIds: list[Annotated[str, Field(strict=True, pattern=r"^[A-Za-z0-9_.:-]{1,128}$")]] = Field(min_length=1, max_length=32)

    @field_validator("messageIds", "successfulCallIds")
    @classmethod
    def distinct_ids(cls, values):
        return list(dict.fromkeys(values))

    @model_validator(mode="after")
    def check_target(self):
        if self.operationType == "REPLY_SUGGEST":
            if self.targetMessageId is None or self.messageIds != [self.targetMessageId]:
                raise ValueError("Reply evidence must read exactly the requested target")
        elif self.targetMessageId is not None:
            raise ValueError("Only reply evidence has a target message")
        return self


class InvokeResult(BaseModel):
    scope: AuthorizedScope | None = None
    answer: str
    toolCalls: list[ToolCallSummary] = Field(default_factory=list)
    usage: TokenUsage = Field(default_factory=TokenUsage)
    finishReason: str = "stop"
    modelCalls: int = 0
    usageReported: bool = False
    usageComplete: bool = False
    toolCallCount: int = 0
    reusedToolCallCount: int = 0
    producerAttemptId: str | None = None
    # Mode B reading evidence is optional and absent for ordinary turns.
    readEvidence: ModeBReadEvidence | None = None
    # Mode B structured outputs
    todos: list[dict[str, Any]] | None = None
    draft: str | None = None
    alternatives: list[str] | None = None
    runId: str | None = None
    # True when the turn stopped early and its checkpoint can be resumed.
    resumable: bool = False
    # Set when finishReason is "invalid_output".
    outputError: str | None = None

    @model_serializer(mode="wrap")
    def serialize_result(self, handler):
        data = handler(self)
        if self.readEvidence is None:
            data.pop("readEvidence", None)
        return data


class InvokeResponse(BaseModel):
    traceId: str
    result: InvokeResult


# ---------- Module B: knowledge base ----------
#
# Contracts mirror RAG扩展实施方案.md §4.2.
# Java is the only caller; HMAC headers are validated by the existing
# `verify_internal_signature` dependency, so these schemas are bare bodies.


class AttachmentExtractRequest(BaseModel):
    """Bytes Java uploaded. The name is a display name only; the type comes from it."""
    fileName: str = Field(min_length=1, max_length=200)
    contentBase64: str


class AttachmentExtractResponse(BaseModel):
    fileName: str
    content: str
    truncated: bool
    sizeBytes: int


class PatchPreviewRequest(BaseModel):
    fileName: str = Field(min_length=1, max_length=200)
    original: str
    patch: str


class PatchPreviewResponse(BaseModel):
    content: str
    baseHash: str
    patchHash: str


class KnowledgeIngestRequest(BaseModel):
    kbId: str
    docId: str
    filePath: str
    fileType: str
    fileName: str | None = None
    userId: int | None = None
    chunkSize: int = 512
    chunkOverlap: int = 64
    embeddingModel: str | None = None


class KnowledgeIngestResponse(BaseModel):
    kbId: str
    docId: str
    chunkCount: int
    status: str  # READY | FAILED
    # Vector dim observed during this ingestion. Java pins it on the KB row
    # the first time it sees a non-null value so the UI can disable embedding
    # configuration changes from then on.
    embeddingDimension: int | None = None


class KnowledgeDeleteRequest(BaseModel):
    kbId: str
    # When None, the whole KB is wiped from the vector store.
    docId: str | None = None


class KnowledgeDeleteResponse(BaseModel):
    kbId: str
    docId: str | None = None
    deletedCount: int


class KnowledgeChunk(BaseModel):
    chunkId: str
    text: str
    score: float | None = None
    metadata: dict[str, Any] = Field(default_factory=dict)


class KnowledgeQueryRequest(BaseModel):
    activeDocIds: list[str] | None = None
    kbId: str
    query: str
    topK: int = 4
    # Optional second-line guardrail: when supplied, retrieval also filters
    # by userId so a forged kbId from another user cannot leak chunks.
    userId: int | None = None
    embeddingModel: str | None = None


class KnowledgeQueryResponse(BaseModel):
    status: Literal["disabled", "unconfigured", "failed", "ready-empty", "ready-hits"]
    kbId: str
    query: str
    chunks: list[KnowledgeChunk] = Field(default_factory=list)
