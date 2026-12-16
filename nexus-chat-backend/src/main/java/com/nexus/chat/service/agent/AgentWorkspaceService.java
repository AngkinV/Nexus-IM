package com.nexus.chat.service.agent;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.nexus.chat.exception.agent.AgentErrorCode;
import com.nexus.chat.exception.agent.AgentException;
import com.nexus.chat.model.agent.AgentWorkspace;
import com.nexus.chat.repository.agent.AgentSessionRepository;
import com.nexus.chat.repository.agent.AgentWorkspaceRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The files and tasks that belong to one agent session.
 *
 * A file is uploaded once, then referenced by ID: the model only ever sees the
 * text Python extracted, and a patch applied to it creates a new version rather
 * than changing the original. Source identities (A1, A2…) are never reused, so
 * a citation in an old answer still points at the file it was written about.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AgentWorkspaceService {

    static final long MAX_UPLOAD_BYTES = 5L * 1024 * 1024;
    /** Characters of extracted text the model is given per file. */
    static final int TEXT_BUDGET = 32_000;
    static final int MAX_SELECTED = 4;
    static final int MAX_TASK_BATCH = 200;
    static final int MAX_SOURCE_KEY_LENGTH = 128;
    static final int MAX_TASK_TITLE_LENGTH = 240;
    static final int MAX_TASK_DETAIL_LENGTH = 1000;
    static final int MAX_TASK_OWNER_LENGTH = 120;
    static final int MAX_TASK_DUE_AT_LENGTH = 64;
    private static final Set<String> TASK_STATUSES = Set.of("pending", "done");
    private static final Set<String> TEXT_SUFFIXES = Set.of(
            "txt", "md", "markdown", "py", "js", "mjs", "ts", "tsx", "jsx", "json", "patch", "diff",
            "xml", "csv", "html", "css", "yaml", "yml", "toml", "ini", "cfg", "sh", "sql", "java",
            "kt", "go", "rs", "rb", "php", "c", "h", "cpp", "hpp", "log");
    private static final Set<String> DOCUMENT_SUFFIXES = Set.of("pdf", "docx");

    private final ObjectMapper mapper;
    private final AgentWorkspaceRepository workspaces;
    private final AgentSessionRepository sessions;
    private final AgentRunService runs;
    private final AgentGatewayService python;
    @org.springframework.beans.factory.annotation.Autowired
    private WorkspaceQuotaLifecycle quota;

    public Map<String, Object> upload(Long userId, String sessionId, MultipartFile file) {
        return upload(userId, sessionId, file, null);
    }
    public Map<String, Object> upload(Long userId, String sessionId, MultipartFile file, String sourceKey) {
        return quota.locked(userId, sessionId, () -> uploadLocked(userId, sessionId, file, sourceKey));
    }
    public void deleteAttachment(Long userId, String sessionId, String attachmentId) {
        quota.locked(userId, sessionId, () -> { deleteAttachmentLocked(userId, sessionId, attachmentId); return null; });
    }
    public Map<String, Object> applyPatch(Long userId, String sessionId, String artifactId, String baseAttachmentId,
            String baseHash, String patchHash, boolean confirmed) {
        return quota.locked(userId, sessionId, () -> applyPatchLocked(userId, sessionId, artifactId, baseAttachmentId, baseHash, patchHash, confirmed));
    }
    public Map<String, Object> saveArtifact(Long userId, String sessionId, String artifactId) {
        return quota.locked(userId, sessionId, () -> saveArtifactLocked(userId, sessionId, artifactId));
    }
    public List<Map<String, Object>> createTasks(Long userId, String sessionId, String artifactId) {
        return quota.locked(userId, sessionId, () -> createTasksLocked(userId, sessionId, artifactId));
    }
    public List<Map<String, Object>> createTasksFromItems(Long userId, String sessionId, String sourceKey,
                                                          List<Map<String, Object>> items) {
        return quota.locked(userId, sessionId, () -> createTasksFromItemsLocked(userId, sessionId, sourceKey, items));
    }
    public Map<String, Object> updateTask(Long userId, String sessionId, String taskId, String status) {
        if (status == null) {
            throw new AgentException(AgentErrorCode.AGENT_PARAM_40001, "A task status is required");
        }
        return updateTask(userId, sessionId, taskId, Map.of("status", status));
    }
    public Map<String, Object> updateTask(Long userId, String sessionId, String taskId, Map<String, Object> patch) {
        return quota.locked(userId, sessionId, () -> updateTaskLocked(userId, sessionId, taskId, patch));
    }
    public void deleteSession(Long userId, String sessionId) {
        quota.locked(userId, sessionId, () -> {
            requireSession(userId, sessionId);
            String operation = quota.begin(userId, sessionId, "workspace", 0, 0, true);
            workspaces.deleteByUserIdAndSessionId(userId, sessionId);
            quota.deleted(userId, sessionId, "workspace", operation);
            return null;
        });
    }

    // ----- attachments -----

    public List<Map<String, Object>> listAttachments(Long userId, String sessionId) {
        return attachments(workspace(userId, sessionId, false));
    }

    /**
     * Find an existing owned session whose workspace already holds an attachment or task for {@code sourceKey}.
     * Scoped strictly to {@code userId} and verified against live {@code AgentSession} ownership.
     */
    public Optional<String> findSessionBySourceKey(Long userId, String sourceKey) {
        String normalized = normalizeStrictSourceKey(sourceKey);
        if (normalized == null) return Optional.empty();
        List<AgentWorkspace> owned = workspaces.findByUserId(userId);
        if (owned == null || owned.isEmpty()) return Optional.empty();
        for (AgentWorkspace ws : owned) {
            if (ws == null || ws.getSessionId() == null) continue;
            boolean hasAttachment = attachments(ws).stream().anyMatch(a -> normalized.equals(a.get("sourceKey")));
            boolean hasTask = !hasAttachment && tasks(ws).stream().anyMatch(t -> normalized.equals(t.get("sourceKey")));
            if ((hasAttachment || hasTask) && sessions.findBySessionIdAndUserId(ws.getSessionId(), userId).isPresent()) {
                return Optional.of(ws.getSessionId());
            }
        }
        return Optional.empty();
    }

    public Optional<Map<String, Object>> findAttachmentBySourceKey(Long userId, String sessionId, String sourceKey) {
        String normalized = normalizeStrictSourceKey(sourceKey);
        if (normalized == null) return Optional.empty();
        return attachments(workspace(userId, sessionId, false)).stream()
                .filter(a -> normalized.equals(a.get("sourceKey")))
                .findFirst()
                .map(LinkedHashMap::new);
    }

    private Map<String, Object> uploadLocked(Long userId, String sessionId, MultipartFile file, String sourceKey) {
        AgentWorkspace workspace = workspace(userId, sessionId, true);
        String normalizedSourceKey = normalizeStrictSourceKey(sourceKey);
        if (normalizedSourceKey != null) {
            Optional<Map<String, Object>> existingBySource = attachments(workspace).stream()
                    .filter(item -> normalizedSourceKey.equals(item.get("sourceKey")))
                    .findFirst();
            if (existingBySource.isPresent()) {
                return new LinkedHashMap<>(existingBySource.get());
            }
        }
        String name = file == null ? null : file.getOriginalFilename();
        String suffix = checkUpload(file, name);
        byte[] bytes = read(file);
        if (bytes.length == 0 || bytes.length > MAX_UPLOAD_BYTES || bytes.length != file.getSize()) {
            throw new AgentException(AgentErrorCode.AGENT_PARAM_40001, "The upload size does not match the file");
        }

        Map<String, Object> extracted;
        try {
            extracted = python.extractAttachment(userId, name, bytes);
        } catch (AgentException ex) {
            throw ex;
        } catch (RuntimeException ex) {
            throw new AgentException(AgentErrorCode.AGENT_PARAM_40001, "The file could not be read");
        }
        String content = extracted == null ? null : (String) extracted.get("content");
        Object reported = extracted == null ? null : extracted.get("sizeBytes");
        if (content == null || !(reported instanceof Number number) || number.longValue() != bytes.length) {
            // Python reports the size it actually read; a different number means the
            // answer is not about these bytes.
            throw new AgentException(AgentErrorCode.AGENT_PARAM_40001, "The extracted text does not match the upload");
        }

        // The model reads at most this much per file; the upload itself is kept whole,
        // so a later patch applies to the original bytes rather than to the excerpt.
        String visible = capCodePoints(content, TEXT_BUDGET);
        boolean capped = Boolean.TRUE.equals(extracted.get("truncated")) || visible.length() < content.length();

        String id = "att_" + UUID.randomUUID().toString().replace("-", "");
        Map<String, Object> attachment = new LinkedHashMap<>();
        attachment.put("id", id);
        attachment.put("fileName", name);
        attachment.put("content", visible);
        attachment.put("sha256", sha256(visible));
        attachment.put("sizeBytes", bytes.length);
        attachment.put("truncated", capped);
        attachment.put("sourceId", "A" + workspace.getNextSourceNumber());
        attachment.put("version", 1);
        if (normalizedSourceKey != null) attachment.put("sourceKey", normalizedSourceKey);
        attachment.put("createdAt", Instant.now().toString());

        List<Map<String, Object>> existing = attachments(workspace);
        existing.add(attachment);
        workspace.setNextSourceNumber(workspace.getNextSourceNumber() + 1);
        workspace.getUploadBytes().put(id, bytes);
        save(workspace, existing, tasks(workspace), id, bytes.length, false);
        return new LinkedHashMap<>(attachment);
    }

    private void deleteAttachmentLocked(Long userId, String sessionId, String attachmentId) {
        AgentWorkspace workspace = workspace(userId, sessionId, false);
        List<Map<String, Object>> existing = attachments(workspace);
        if (existing.stream().noneMatch(item -> attachmentId.equals(item.get("id")))
                && !quota.known(userId, sessionId, attachmentId)) {
            throw new AgentException(AgentErrorCode.AGENT_PARAM_40001, "Attachment not found");
        }
        existing.removeIf(item -> attachmentId.equals(item.get("id")));
        workspace.getUploadBytes().remove(attachmentId);
        save(workspace, existing, tasks(workspace), attachmentId, 0, true);
    }

    /**
     * The attachments a turn will use, in the order they were chosen. Only an ID and
     * the text are passed on; a client cannot supply a path or extra fields.
     */
    public List<Map<String, Object>> resolveAttachments(Long userId, String sessionId, List<String> ids) {
        AgentWorkspace workspace = workspace(userId, sessionId, false);
        if (ids == null || ids.isEmpty()) return List.of();
        if (ids.size() > MAX_SELECTED) {
            throw new AgentException(AgentErrorCode.AGENT_PARAM_40001, "Select at most four attachments");
        }
        if (ids.stream().distinct().count() != ids.size()) {
            throw new AgentException(AgentErrorCode.AGENT_PARAM_40001, "The same attachment was chosen twice");
        }
        Map<String, Map<String, Object>> byId = new LinkedHashMap<>();
        attachments(workspace).forEach(item -> byId.put((String) item.get("id"), item));
        List<Map<String, Object>> resolved = new ArrayList<>();
        for (String id : ids) {
            Map<String, Object> item = byId.get(id);
            if (item == null) {
                throw new AgentException(AgentErrorCode.AGENT_PARAM_40001, "Attachment not found");
            }
            Map<String, Object> ref = new LinkedHashMap<>();
            ref.put("id", item.get("id"));
            ref.put("fileName", item.get("fileName"));
            ref.put("content", item.get("content"));
            ref.put("sha256", item.get("sha256"));
            resolved.add(ref);
        }
        return resolved;
    }

    // ----- artifacts -----

    public Map<String, Object> previewPatch(Long userId, String sessionId, String artifactId, String baseAttachmentId) {
        AgentWorkspace workspace = workspace(userId, sessionId, false);
        Map<String, Object> artifact = patchArtifact(userId, sessionId, artifactId);
        Map<String, Object> base = attachment(workspace, baseAttachmentId);
        String original = (String) base.get("content");
        String patch = (String) artifact.get("content");
        Map<String, Object> applied = python.previewArtifactPatch(userId, (String) base.get("fileName"), original, patch);
        String after = applied == null ? null : (String) applied.get("content");
        String baseHash = sha256(original);
        String patchHash = sha256(patch);
        // Python reports what it read; a different digest means it applied something else.
        if (after == null || !baseHash.equals(applied.get("baseHash")) || !patchHash.equals(applied.get("patchHash"))) {
            throw new AgentException(AgentErrorCode.AGENT_PARAM_40001, "The patch does not apply to this file");
        }
        Map<String, Object> preview = new LinkedHashMap<>();
        preview.put("baseAttachmentId", baseAttachmentId);
        preview.put("before", original);
        preview.put("after", after);
        preview.put("diff", patch);
        preview.put("baseHash", baseHash);
        preview.put("patchHash", patchHash);
        return preview;
    }

    private Map<String, Object> applyPatchLocked(Long userId, String sessionId, String artifactId, String baseAttachmentId,
                                          String baseHash, String patchHash, boolean confirmed) {
        if (!confirmed) {
            throw new AgentException(AgentErrorCode.AGENT_PARAM_40001, "The patch must be confirmed");
        }
        AgentWorkspace workspace = workspace(userId, sessionId, false);
        Map<String, Object> base = attachment(workspace, baseAttachmentId);
        if (!sha256((String) base.get("content")).equals(baseHash)) {
            throw new AgentException(AgentErrorCode.AGENT_PARAM_40001, "The file changed since the preview");
        }
        Map<String, Object> artifact = patchArtifact(userId, sessionId, artifactId);
        if (!sha256((String) artifact.get("content")).equals(patchHash)) {
            throw new AgentException(AgentErrorCode.AGENT_PARAM_40001, "The patch changed since the preview");
        }
        Map<String, Object> applied = python.previewArtifactPatch(
                userId, (String) base.get("fileName"), (String) base.get("content"), (String) artifact.get("content"));
        String after = applied == null ? null : (String) applied.get("content");
        if (after == null || !baseHash.equals(applied.get("baseHash")) || !patchHash.equals(applied.get("patchHash"))) {
            throw new AgentException(AgentErrorCode.AGENT_PARAM_40001, "The patch does not apply to this file");
        }

        Map<String, Object> version = new LinkedHashMap<>();
        version.put("id", "att_" + UUID.randomUUID().toString().replace("-", ""));
        version.put("fileName", base.get("fileName"));
        version.put("content", after);
        version.put("sha256", sha256(after));
        version.put("sizeBytes", after.getBytes(StandardCharsets.UTF_8).length);
        version.put("truncated", false);
        version.put("sourceId", "A" + workspace.getNextSourceNumber());
        version.put("baseAttachmentId", baseAttachmentId);
        version.put("version", ((Number) base.getOrDefault("version", 1)).intValue() + 1);
        version.put("createdAt", Instant.now().toString());

        List<Map<String, Object>> existing = attachments(workspace);
        existing.add(version);  // the original stays exactly as uploaded
        workspace.setNextSourceNumber(workspace.getNextSourceNumber() + 1);
        workspace.getUploadBytes().put((String) version.get("id"), after.getBytes(StandardCharsets.UTF_8));
        save(workspace, existing, tasks(workspace), (String) version.get("id"), 0, false);
        return new LinkedHashMap<>(version);
    }

    private Map<String, Object> saveArtifactLocked(Long userId, String sessionId, String artifactId) {
        AgentWorkspace workspace = workspace(userId, sessionId, false);
        Map<String, Object> artifact = runs.findArtifact(userId, sessionId, artifactId);
        String content = (String) artifact.get("content");
        if (content == null) {
            throw new AgentException(AgentErrorCode.AGENT_PARAM_40001, "The artifact has no content");
        }
        Map<String, Object> saved = new LinkedHashMap<>();
        saved.put("id", "att_" + UUID.randomUUID().toString().replace("-", ""));
        saved.put("fileName", artifact.getOrDefault("name", artifactId + ".txt"));
        saved.put("content", content);
        saved.put("sha256", sha256(content));
        saved.put("sizeBytes", content.getBytes(StandardCharsets.UTF_8).length);
        saved.put("truncated", false);
        saved.put("sourceId", "A" + workspace.getNextSourceNumber());
        saved.put("sourceArtifactId", artifactId);
        saved.put("version", 1);
        saved.put("createdAt", Instant.now().toString());
        List<Map<String, Object>> existing = attachments(workspace);
        existing.add(saved);
        workspace.setNextSourceNumber(workspace.getNextSourceNumber() + 1);
        workspace.getUploadBytes().put((String) saved.get("id"), content.getBytes(StandardCharsets.UTF_8));
        save(workspace, existing, tasks(workspace), (String) saved.get("id"), 0, false);
        return new LinkedHashMap<>(saved);
    }

    // ----- tasks -----

    public List<Map<String, Object>> listTasks(Long userId, String sessionId) {
        return tasks(workspace(userId, sessionId, false));
    }

    /** Create this artifact's tasks once. Repeating the request keeps the existing ones. */
    private List<Map<String, Object>> createTasksLocked(Long userId, String sessionId, String artifactId) {
        AgentWorkspace workspace = workspace(userId, sessionId, false);
        Map<String, Object> artifact = runs.findArtifact(userId, sessionId, artifactId);
        List<Map<String, Object>> current = tasks(workspace);
        List<Map<String, Object>> created = current.stream()
                .filter(task -> artifactId.equals(task.get("sourceArtifactId"))).toList();
        if (!created.isEmpty()) {
            List<Map<String, Object>> copy = new ArrayList<>();
            for (Map<String, Object> item : created) copy.add(new LinkedHashMap<>(item));
            return copy;
        }
        List<String> titles = taskTitles((String) artifact.get("content"));
        String now = Instant.now().toString();
        List<Map<String, Object>> added = new ArrayList<>();
        for (String title : titles) {
            Map<String, Object> task = new LinkedHashMap<>();
            task.put("id", "task_" + UUID.randomUUID().toString().replace("-", ""));
            task.put("title", title);
            task.put("status", "pending");
            task.put("sourceArtifactId", artifactId);
            task.put("createdAt", now);
            added.add(task);
        }
        List<Map<String, Object>> merged = new ArrayList<>(current);
        merged.addAll(added);
        save(workspace, attachments(workspace), merged);
        List<Map<String, Object>> copy = new ArrayList<>();
        for (Map<String, Object> item : added) copy.add(new LinkedHashMap<>(item));
        return copy;
    }

    /**
     * Create session tasks directly from structured items (e.g. synced chat todos).
     * When sourceKey is supplied, repeats for the same owner + session return the existing tasks idempotently.
     */
    private List<Map<String, Object>> createTasksFromItemsLocked(Long userId, String sessionId, String sourceKey,
                                                                 List<Map<String, Object>> items) {
        AgentWorkspace workspace = workspace(userId, sessionId, true);
        String normalizedSourceKey = normalizeOptionalText(sourceKey, MAX_SOURCE_KEY_LENGTH, "sourceKey");
        if (items == null) {
            throw new AgentException(AgentErrorCode.AGENT_PARAM_40001, "Task items are required");
        }
        if (items.size() > MAX_TASK_BATCH) {
            throw new AgentException(AgentErrorCode.AGENT_PARAM_40001, "Too many tasks in one request");
        }
        List<Map<String, Object>> current = tasks(workspace);
        if (normalizedSourceKey != null) {
            List<Map<String, Object>> existing = current.stream()
                    .filter(task -> normalizedSourceKey.equals(task.get("sourceKey"))).toList();
            if (!existing.isEmpty()) {
                return copyTaskList(existing);
            }
        }
        if (items.isEmpty()) {
            return List.of();
        }
        String now = Instant.now().toString();
        List<Map<String, Object>> added = new ArrayList<>(items.size());
        for (Map<String, Object> item : items) {
            if (item == null) {
                throw new AgentException(AgentErrorCode.AGENT_PARAM_40001, "Every task item must be an object");
            }
            String title = requireTrimmedText(item.get("title"), MAX_TASK_TITLE_LENGTH, "title");
            String detail = normalizeOptionalText(item.get("detail"), MAX_TASK_DETAIL_LENGTH, "detail");
            String owner = normalizeOptionalText(item.get("owner"), MAX_TASK_OWNER_LENGTH, "owner");
            String dueAt = normalizeOptionalText(item.get("dueAt"), MAX_TASK_DUE_AT_LENGTH, "dueAt");
            String status = "pending";
            if (item.containsKey("status") && item.get("status") != null) {
                if (!(item.get("status") instanceof String statusText) || !TASK_STATUSES.contains(statusText)) {
                    throw new AgentException(AgentErrorCode.AGENT_PARAM_40001, "Task status must be pending or done");
                }
                status = statusText;
            }
            boolean scheduleConfirmed = false;
            if (item.containsKey("scheduleConfirmed") && item.get("scheduleConfirmed") != null) {
                if (!(item.get("scheduleConfirmed") instanceof Boolean confirmed)) {
                    throw new AgentException(AgentErrorCode.AGENT_PARAM_40001, "scheduleConfirmed must be a boolean");
                }
                scheduleConfirmed = confirmed;
            }
            if (scheduleConfirmed && (dueAt == null || !isValidAbsoluteIsoDateTime(dueAt))) {
                throw new AgentException(AgentErrorCode.AGENT_PARAM_40001, "Confirmed schedule requires a valid ISO-8601 date/time with timezone");
            }

            Map<String, Object> task = new LinkedHashMap<>();
            task.put("id", "task_" + UUID.randomUUID().toString().replace("-", ""));
            task.put("title", title);
            task.put("status", status);
            if (detail != null) task.put("detail", detail);
            if (owner != null) task.put("owner", owner);
            if (dueAt != null) task.put("dueAt", dueAt);
            task.put("scheduleConfirmed", scheduleConfirmed);
            if (scheduleConfirmed) task.put("scheduleConfirmedAt", now);
            if (normalizedSourceKey != null) task.put("sourceKey", normalizedSourceKey);
            task.put("createdAt", now);
            added.add(task);
        }
        List<Map<String, Object>> merged = new ArrayList<>(current);
        merged.addAll(added);
        save(workspace, attachments(workspace), merged);
        return copyTaskList(added);
    }

    private Map<String, Object> updateTaskLocked(Long userId, String sessionId, String taskId, Map<String, Object> patch) {
        AgentWorkspace workspace = workspace(userId, sessionId, false);
        if (patch == null || patch.isEmpty()) {
            throw new AgentException(AgentErrorCode.AGENT_PARAM_40001, "A task update payload is required");
        }
        boolean hasStatus = patch.containsKey("status");
        boolean hasDueAt = patch.containsKey("dueAt");
        boolean hasScheduleConfirmed = patch.containsKey("scheduleConfirmed");
        if (!hasStatus && !hasDueAt && !hasScheduleConfirmed) {
            throw new AgentException(AgentErrorCode.AGENT_PARAM_40001, "No supported task fields provided");
        }
        String nextStatus = null;
        if (hasStatus) {
            Object rawStatus = patch.get("status");
            if (!(rawStatus instanceof String text) || !TASK_STATUSES.contains(text)) {
                throw new AgentException(AgentErrorCode.AGENT_PARAM_40001, "Task status must be pending or done");
            }
            nextStatus = text;
        }
        String nextDueAt = null;
        if (hasDueAt) {
            nextDueAt = normalizeOptionalText(patch.get("dueAt"), MAX_TASK_DUE_AT_LENGTH, "dueAt");
            if (nextDueAt != null && !isValidAbsoluteIsoDateTime(nextDueAt)) {
                throw new AgentException(AgentErrorCode.AGENT_PARAM_40001, "dueAt must be a valid ISO-8601 date/time with timezone");
            }
        }
        Boolean nextConfirmed = null;
        if (hasScheduleConfirmed) {
            Object rawConfirmed = patch.get("scheduleConfirmed");
            if (!(rawConfirmed instanceof Boolean flag)) {
                throw new AgentException(AgentErrorCode.AGENT_PARAM_40001, "scheduleConfirmed must be a boolean");
            }
            nextConfirmed = flag;
        }

        List<Map<String, Object>> current = tasks(workspace);
        Map<String, Object> found = current.stream().filter(task -> taskId.equals(task.get("id"))).findFirst()
                .orElseThrow(() -> new AgentException(AgentErrorCode.AGENT_PARAM_40001, "Task not found"));

        String effectiveDueAt = hasDueAt
                ? nextDueAt
                : (found.get("dueAt") instanceof String existingDue && !existingDue.isBlank() ? existingDue.trim() : null);
        if (Boolean.TRUE.equals(nextConfirmed) && (effectiveDueAt == null || !isValidAbsoluteIsoDateTime(effectiveDueAt))) {
            throw new AgentException(AgentErrorCode.AGENT_PARAM_40001, "Confirmed schedule requires a valid ISO-8601 date/time with timezone");
        }

        String now = Instant.now().toString();
        if (hasStatus) {
            found.put("status", nextStatus);
        }
        if (hasDueAt) {
            if (nextDueAt == null) {
                found.remove("dueAt");
                found.put("scheduleConfirmed", false);
                found.remove("scheduleConfirmedAt");
            } else {
                found.put("dueAt", nextDueAt);
                if (!hasScheduleConfirmed) {
                    found.put("scheduleConfirmed", false);
                    found.remove("scheduleConfirmedAt");
                }
            }
        }
        if (hasScheduleConfirmed) {
            found.put("scheduleConfirmed", nextConfirmed);
            if (Boolean.TRUE.equals(nextConfirmed)) {
                found.put("scheduleConfirmedAt", now);
            } else {
                found.remove("scheduleConfirmedAt");
            }
        }
        found.put("updatedAt", now);
        save(workspace, attachments(workspace), current);
        return new LinkedHashMap<>(found);
    }

    private static List<Map<String, Object>> copyTaskList(List<Map<String, Object>> source) {
        List<Map<String, Object>> copy = new ArrayList<>(source.size());
        for (Map<String, Object> item : source) copy.add(new LinkedHashMap<>(item));
        return copy;
    }

    private static String requireTrimmedText(Object value, int maxLength, String field) {
        if (!(value instanceof String text) || text.isBlank()) {
            throw new AgentException(AgentErrorCode.AGENT_PARAM_40001, field + " is required");
        }
        String trimmed = text.trim();
        if (trimmed.length() > maxLength) {
            throw new AgentException(AgentErrorCode.AGENT_PARAM_40001, field + " exceeds max length " + maxLength);
        }
        return trimmed;
    }

    private static String normalizeOptionalText(Object value, int maxLength, String field) {
        if (value == null) return null;
        if (!(value instanceof String text)) {
            throw new AgentException(AgentErrorCode.AGENT_PARAM_40001, field + " must be a string");
        }
        String trimmed = text.trim();
        if (trimmed.isEmpty()) return null;
        if (trimmed.length() > maxLength) {
            throw new AgentException(AgentErrorCode.AGENT_PARAM_40001, field + " exceeds max length " + maxLength);
        }
        return trimmed;
    }

    private static final Pattern STRICT_SOURCE_KEY = Pattern.compile("^[A-Za-z0-9_.:-]{1,128}$");

    public static String normalizeStrictSourceKey(String sourceKey) {
        if (sourceKey == null) return null;
        String trimmed = sourceKey.trim();
        if (trimmed.isEmpty()) return null;
        if (trimmed.length() > MAX_SOURCE_KEY_LENGTH || !STRICT_SOURCE_KEY.matcher(trimmed).matches()) {
            throw new AgentException(AgentErrorCode.AGENT_PARAM_40001, "sourceKey must be 1-128 chars of A-Z a-z 0-9 _ . : -");
        }
        return trimmed;
    }

    private static final Pattern ABSOLUTE_ISO_DATETIME = Pattern.compile(
            "^(\\d{4})-(\\d{2})-(\\d{2})T(\\d{2}):(\\d{2})(?::(\\d{2})(?:\\.\\d{1,9})?)?(Z|[+-]\\d{2}:\\d{2})$"
    );

    static boolean isValidAbsoluteIsoDateTime(String value) {
        if (value == null || value.isBlank() || value.length() > MAX_TASK_DUE_AT_LENGTH) return false;
        Matcher m = ABSOLUTE_ISO_DATETIME.matcher(value);
        if (!m.matches()) return false;
        int year = Integer.parseInt(m.group(1));
        int month = Integer.parseInt(m.group(2));
        int day = Integer.parseInt(m.group(3));
        int hour = Integer.parseInt(m.group(4));
        int minute = Integer.parseInt(m.group(5));
        int second = m.group(6) == null ? 0 : Integer.parseInt(m.group(6));
        try {
            OffsetDateTime parsed = OffsetDateTime.parse(value);
            return parsed.getYear() == year
                    && parsed.getMonthValue() == month
                    && parsed.getDayOfMonth() == day
                    && parsed.getHour() == hour
                    && parsed.getMinute() == minute
                    && parsed.getSecond() == second;
        } catch (DateTimeParseException ignored) {
            return false;
        }
    }


    // ----- storage -----

    private AgentWorkspace workspace(Long userId, String sessionId, boolean create) {
        requireSession(userId, sessionId);
        return workspaces.findByUserIdAndSessionId(userId, sessionId).orElseGet(() -> {
            if (!create) {
                AgentWorkspace empty = new AgentWorkspace();
                empty.setUserId(userId);
                empty.setSessionId(sessionId);
                empty.setAttachmentsJson("[]");
                empty.setTasksJson("[]");
                return empty;
            }
            AgentWorkspace fresh = new AgentWorkspace();
            fresh.setUserId(userId);
            fresh.setSessionId(sessionId);
            fresh.setRevision(0L);
            fresh.setNextSourceNumber(1);
            fresh.setAttachmentsJson("[]");
            fresh.setTasksJson("[]");
            return fresh;
        });
    }

    private void requireSession(Long userId, String sessionId) {
        sessions.findBySessionIdAndUserId(sessionId, userId)
                .orElseThrow(() -> new AgentException(AgentErrorCode.AGENT_AUTHZ_40301, "No permission for this session"));
    }

    private void save(AgentWorkspace workspace, List<Map<String, Object>> attachments, List<Map<String, Object>> tasks) {
        save(workspace, attachments, tasks, "metadata", 0, false);
    }

    private void save(AgentWorkspace workspace, List<Map<String, Object>> attachments, List<Map<String, Object>> tasks,
                      String attachment, long incoming, boolean deleting) {
        String attachmentJson = write(attachments);
        String taskJson = write(tasks);
        long snapshot = Math.addExact(attachmentJson.getBytes(StandardCharsets.UTF_8).length,
                taskJson.getBytes(StandardCharsets.UTF_8).length);
        for (byte[] payload : workspace.getUploadBytes().values()) snapshot = Math.addExact(snapshot, payload.length);
        // Reserve the entire replacement snapshot while the old BLOB + JSON snapshot
        // still exists. begin commits independently before the repository write.
        String operation = quota.begin(workspace.getUserId(), workspace.getSessionId(), attachment, snapshot, incoming, deleting);
        workspace.setAttachmentsJson(attachmentJson);
        workspace.setTasksJson(taskJson);
        workspace.setRevision(workspace.getRevision() == null ? 1 : workspace.getRevision() + 1);
        workspaces.saveAndFlush(workspace);
        if (deleting) quota.deleted(workspace.getUserId(), workspace.getSessionId(), attachment, operation);
        else quota.receipt(workspace.getUserId(), workspace.getSessionId(), operation, snapshot);
    }

    private List<Map<String, Object>> attachments(AgentWorkspace workspace) {
        return read(workspace.getAttachmentsJson());
    }

    private List<Map<String, Object>> tasks(AgentWorkspace workspace) {
        return read(workspace.getTasksJson());
    }

    private Map<String, Object> attachment(AgentWorkspace workspace, String id) {
        return attachments(workspace).stream().filter(item -> id.equals(item.get("id"))).findFirst()
                .orElseThrow(() -> new AgentException(AgentErrorCode.AGENT_PARAM_40001, "Attachment not found"));
    }

    private Map<String, Object> patchArtifact(Long userId, String sessionId, String artifactId) {
        Map<String, Object> artifact = runs.findArtifact(userId, sessionId, artifactId);
        if (!"patch".equals(artifact.get("kind"))) {
            throw new AgentException(AgentErrorCode.AGENT_PARAM_40001, "This artifact is not a patch");
        }
        return artifact;
    }

    private static List<String> taskTitles(String content) {
        Object parsed;
        try {
            parsed = new ObjectMapper().readValue(content, Object.class);
        } catch (Exception ex) {
            throw new AgentException(AgentErrorCode.AGENT_PARAM_40001, "The artifact is not valid JSON");
        }
        List<?> items = null;
        if (parsed instanceof Map<?, ?> map) {
            if (map.get("todos") instanceof List<?> todos) items = todos;
            else if (map.get("items") instanceof List<?> list) items = list;
        }
        if (items == null || items.isEmpty()) {
            throw new AgentException(AgentErrorCode.AGENT_PARAM_40001, "The artifact carries no tasks");
        }
        List<String> titles = new ArrayList<>();
        for (Object item : items) {
            String title = item instanceof String text ? text : null;
            if (item instanceof Map<?, ?> map) {
                // `task` is this project's own todo field; `title` is what a plain list uses.
                for (String key : new String[]{"title", "task"}) {
                    if (map.get(key) instanceof String value && !value.isBlank()) {
                        title = value;
                        break;
                    }
                }
            }
            if (title == null || title.isBlank()) {
                throw new AgentException(AgentErrorCode.AGENT_PARAM_40001, "Every task needs a title");
            }
            titles.add(title.trim());
        }
        return titles;
    }

    private static String checkUpload(MultipartFile file, String name) {
        if (file == null || name == null || name.isBlank()) {
            throw new AgentException(AgentErrorCode.AGENT_PARAM_40001, "A file is required");
        }
        if (name.length() > 200 || name.startsWith(".") || name.contains("/") || name.contains("\\")
                || name.contains("://") || name.matches("^[A-Za-z]:.*")) {
            throw new AgentException(AgentErrorCode.AGENT_PARAM_40001, "The file name must be a plain name, not a path");
        }
        String suffix = name.contains(".") ? name.substring(name.lastIndexOf('.') + 1).toLowerCase() : "";
        if (!TEXT_SUFFIXES.contains(suffix) && !DOCUMENT_SUFFIXES.contains(suffix)) {
            throw new AgentException(AgentErrorCode.AGENT_PARAM_40001, "This file type is not supported");
        }
        if (file.getSize() <= 0) {
            throw new AgentException(AgentErrorCode.AGENT_PARAM_40001, "The file is empty");
        }
        if (file.getSize() > MAX_UPLOAD_BYTES) {
            throw new AgentException(AgentErrorCode.AGENT_PARAM_40001, "The file exceeds the 5 MB limit");
        }
        return suffix;
    }

    private static byte[] read(MultipartFile file) {
        try {
            return file.getBytes();
        } catch (Exception ex) {
            throw new AgentException(AgentErrorCode.AGENT_PARAM_40001, "The upload could not be read");
        }
    }

    /** The first `budget` characters, never splitting a surrogate pair. */
    static String capCodePoints(String text, int budget) {
        if (text == null) return "";
        int count = text.codePointCount(0, text.length());
        if (count <= budget) return text;
        return text.substring(0, text.offsetByCodePoints(0, budget));
    }

    static String sha256(String text) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception ex) {
            throw new IllegalStateException("SHA-256 is unavailable", ex);
        }
    }

    private List<Map<String, Object>> read(String json) {
        if (json == null || json.isBlank()) return new ArrayList<>();
        try {
            return mapper.readValue(json, new TypeReference<ArrayList<Map<String, Object>>>() { });
        } catch (Exception ex) {
            throw new IllegalStateException("Stored workspace is unreadable", ex);
        }
    }

    private String write(List<Map<String, Object>> items) {
        try {
            return mapper.writeValueAsString(items);
        } catch (Exception ex) {
            throw new IllegalStateException("Could not store the workspace", ex);
        }
    }
}
