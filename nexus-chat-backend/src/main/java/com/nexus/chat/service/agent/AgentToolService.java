package com.nexus.chat.service.agent;

import com.nexus.chat.exception.agent.AgentErrorCode;
import com.nexus.chat.exception.agent.AgentException;
import com.nexus.chat.model.Chat;
import com.nexus.chat.model.ChatMember;
import com.nexus.chat.model.Message;
import com.nexus.chat.model.User;
import com.nexus.chat.repository.ChatMemberRepository;
import com.nexus.chat.repository.ChatRepository;
import com.nexus.chat.repository.MessageRepository;
import com.nexus.chat.repository.UserRepository;
import com.nexus.chat.service.agent.tool.Actor;
import com.nexus.chat.service.agent.tool.AgentTool;
import com.nexus.chat.service.agent.tool.AgentToolException;
import com.nexus.chat.service.agent.tool.AgentToolProvider;
import com.nexus.chat.service.agent.tool.ToolParam;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Read-only tools the Python agent can call over MCP. To add a tool, add one
 * {@link AgentTool} method here (or on another {@link AgentToolProvider} bean).
 *
 * Every tool re-authorizes against the {@link Actor}: the actor comes from the
 * request header, never from model-supplied arguments.
 */
@Service
@RequiredArgsConstructor
public class AgentToolService implements AgentToolProvider {

    private final ChatMemberRepository chatMemberRepository;
    private final MessageRepository messageRepository;
    private final ChatRepository chatRepository;
    private final UserRepository userRepository;
    // Optional so contexts without the scope authority still start; every
    // business read fails closed through scope() when it is absent.
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    @lombok.Setter
    private com.nexus.chat.service.agent.scope.AgentScopeService scopeService;

    @org.springframework.beans.factory.annotation.Value("${agent.data-time-zone:Asia/Shanghai}")
    private String dataTimeZone = "Asia/Shanghai";

    @org.springframework.beans.factory.annotation.Autowired(required=false)
    private com.nexus.chat.service.agent.workbench.WorkbenchMessageReader workbenchReader;

    private com.nexus.chat.service.agent.workbench.WorkbenchMessageReader wbReader() {
        if(workbenchReader==null)throw com.nexus.chat.service.agent.workbench.WorkbenchException.fail("reader_config_invalid");
        return workbenchReader;
    }
    @AgentTool(name="get_chat_history_page",description="Read a fixed authorized WB snapshot page; long bodies are received through issued/acked UTF-8 parts, never a preview.")
    public Map<String,Object> getChatHistoryPage(@Actor Long actor,
            @ToolParam(name="chat_id") Long chat,@ToolParam(name="snapshot_id") String snapshot,
            @ToolParam(name="reader_id") String reader,@ToolParam(name="page_request_id") String page,
            @ToolParam(name="cursor",required=false) String cursor,@ToolParam(name="limit",required=false) Integer limit,
            @ToolParam(name="max_result_bytes",required=false) Integer bytes) {
        var ctx=com.nexus.chat.service.agent.workbench.WorkbenchMcpInvocation.require();
        if(!actor.equals(ctx.caller().actorUserId()))throw com.nexus.chat.service.agent.workbench.WorkbenchException.fail("caller_identity_mismatch");
        var out=wbReader().page(ctx,chat,snapshot,reader,page,cursor,limit==null?80:limit,bytes==null?65536:bytes);
        return new com.fasterxml.jackson.databind.ObjectMapper().convertValue(out,Map.class);
    }
    @AgentTool(name="get_chat_message_part",description="Read only the next issued UTF-8 range of a pending WB body; EOF alone is not a receive proof.")
    public Map<String,Object> getChatMessagePart(@Actor Long actor,
            @ToolParam(name="message_id") Long message,@ToolParam(name="snapshot_id") String snapshot,
            @ToolParam(name="reader_id") String reader,@ToolParam(name="page_request_id") String page,
            @ToolParam(name="body_sha256") String hash,@ToolParam(name="part_cursor",required=false) String cursor,
            @ToolParam(name="max_bytes",required=false) Integer bytes) {
        var ctx=com.nexus.chat.service.agent.workbench.WorkbenchMcpInvocation.require();
        if(!actor.equals(ctx.caller().actorUserId()))throw com.nexus.chat.service.agent.workbench.WorkbenchException.fail("caller_identity_mismatch");
        return new com.fasterxml.jackson.databind.ObjectMapper().convertValue(wbReader().part(ctx,message,snapshot,reader,page,hash,cursor,bytes==null?4096:bytes),Map.class);
    }
    @AgentTool(name="get_chat_coverage",description="Independently scan fixed snapshot metadata; recalled/media/unreadable rows are exclusive, and processed text requires Java receive proofs.")
    public Map<String,Object> getChatCoverage(@Actor Long actor,@ToolParam(name="chat_id") Long chat,
            @ToolParam(name="snapshot_id") String snapshot,@ToolParam(name="reader_id") String reader,
            @ToolParam(name="scan_cursor",required=false) String cursor,@ToolParam(name="limit",required=false) Integer limit) {
        var ctx=com.nexus.chat.service.agent.workbench.WorkbenchMcpInvocation.require();
        if(!actor.equals(ctx.caller().actorUserId()))throw com.nexus.chat.service.agent.workbench.WorkbenchException.fail("caller_identity_mismatch");
        return new com.fasterxml.jackson.databind.ObjectMapper().convertValue(wbReader().coverage(ctx,chat,snapshot,reader,cursor,limit==null?200:limit),Map.class);
    }

    private java.time.ZoneId storageZone() { return java.time.ZoneId.of(dataTimeZone); }

    private com.nexus.chat.service.agent.scope.ScopeDtos.AuthorizedScope scope(Long actor, Long chat) {
        if (scopeService == null) throw new AgentException(AgentErrorCode.AGENT_AUTHZ_40301, "Scope unavailable");
        return scopeService.requireChat(actor, chat);
    }

    @AgentTool(name = "get_recent_messages",
            description = "Fetch the most recent messages of the given chat. Use this to ground summaries / todos / replies in real chat content.")
    public Map<String, Object> getRecentMessages(
            @Actor Long actorUserId,
            @ToolParam(name = "chat_id", description = "Chat ID to read") Long chatId,
            @ToolParam(name = "limit", description = "How many messages, max 200. Default 80.", required = false) Integer limit
    ) {
        if (limit != null && limit < 1) {
            throw AgentToolException.badArg("limit must be at least 1");
        }
        var authorized = scope(actorUserId, chatId);
        ensureMember(actorUserId, chatId);
        List<Map<String, Object>> messages = messageRepository
                .findScopedMessages(chatId, authorized.timeRange().fromLocal(storageZone()), authorized.timeRange().toLocal(storageZone()), PageRequest.of(0, limit == null ? 80 : Math.min(limit, 200)))
                .getContent()
                .stream()
                .map(m -> {
                    Map<String, Object> item = new LinkedHashMap<>();
                    item.put("messageId", m.getId());
                    item.put("senderId", m.getSenderId());
                    item.put("senderName", senderName(m.getSenderId()));
                    item.put("content", m.getContent());
                    item.put("createdAt", m.getCreatedAt() == null ? null : m.getCreatedAt().toString());
                    return item;
                })
                .toList();

        // Bodies are in hand now: the grant must still be live when they are released.
        scope(actorUserId, chatId);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("chatId", chatId);
        body.put("messages", messages);
        return body;
    }

    public static final int MAX_ANCHORED_SUMMARY_MESSAGES = 200;

    /** Only actual owned-chat rows become source references; neither caller text nor dates are accepted. */
    public static Message readSummaryReference(MessageRepository repository, Long id, Long chat,
            com.nexus.chat.service.agent.scope.ScopeDtos.AuthorizedScope authorized, java.time.ZoneId zone) {
        if (id == null || id < 1 || chat == null || authorized == null || !authorized.chatIds().equals(List.of(chat))) {
            throw AgentToolException.badArg("A single current-chat summary scope and positive anchor are required");
        }
        var attribution = repository.findScopeAttribution(id).orElseThrow(() -> AgentToolException.notFound("summary anchor not found"));
        var from = authorized.timeRange().fromLocal(zone); var to = authorized.timeRange().toLocal(zone);
        var at = attribution.getCreatedAt();
        if (!chat.equals(attribution.getChatId()) || at == null || (from != null && at.isBefore(from))
                || (to != null && !at.isBefore(to))) throw new AgentException(AgentErrorCode.AGENT_AUTHZ_40301, "Summary anchor outside current chat/scope");
        var row = repository.findById(id).orElseThrow(() -> AgentToolException.notFound("summary anchor not found"));
        summaryReference(row, chat, authorized, zone);
        if (!id.equals(row.getId())) throw AgentToolException.badArg("Summary reference changed");
        return row;
    }

    public static Map<String, Object> summaryReference(Message row, Long chat,
            com.nexus.chat.service.agent.scope.ScopeDtos.AuthorizedScope authorized, java.time.ZoneId zone) {
        if (row == null || !chat.equals(row.getChatId()) || row.getId() == null || row.getId() < 1
                || row.getSequenceNumber() == null || row.getSequenceNumber() < 1
                || row.getRevision() == null || row.getRevision() < 0 || row.getCreatedAt() == null) {
            throw AgentToolException.badArg("Legacy/malformed message has no provable summary sequence; no watermark is advanced");
        }
        var at = row.getCreatedAt(); var from = authorized.timeRange().fromLocal(zone); var to = authorized.timeRange().toLocal(zone);
        if ((from != null && at.isBefore(from)) || (to != null && !at.isBefore(to))) {
            throw new AgentException(AgentErrorCode.AGENT_AUTHZ_40301, "Summary reference outside scope time range");
        }
        return Map.of("messageId", row.getId(), "sequenceNumber", row.getSequenceNumber(),
                "revision", row.getRevision(), "createdAt", at.toString());
    }

    @AgentTool(name = "get_messages_from_anchor",
            description = "Read an inclusive, sequence-ordered current-chat range from the server-selected anchor through its bounded end. Never marks messages read or publishes.")
    public Map<String, Object> getMessagesFromAnchor(@Actor Long actorUserId,
            @ToolParam(name = "chat_id") Long chatId,
            @ToolParam(name = "anchor_message_id") Long anchorMessageId,
            @ToolParam(name = "through_message_id") Long throughMessageId) {
        var authorized = scope(actorUserId, chatId);
        ensureMember(actorUserId, chatId);
        var anchor = readSummaryReference(messageRepository, anchorMessageId, chatId, authorized, storageZone());
        var through = readSummaryReference(messageRepository, throughMessageId, chatId, authorized, storageZone());
        if (Boolean.TRUE.equals(anchor.getIsRecalled())) throw AgentToolException.badArg("Recalled message cannot be a summary anchor");
        var anchorRef = summaryReference(anchor, chatId, authorized, storageZone());
        var throughRef = summaryReference(through, chatId, authorized, storageZone());
        if (through.getSequenceNumber() < anchor.getSequenceNumber()
                || (through.getSequenceNumber().equals(anchor.getSequenceNumber()) && through.getId() < anchor.getId())) {
            throw AgentToolException.badArg("Summary end precedes its inclusive anchor");
        }
        var from = authorized.timeRange().fromLocal(storageZone()); var to = authorized.timeRange().toLocal(storageZone());
        if (messageRepository.unorderedSummaryRows(chatId, anchor.getCreatedAt(), from, to) != 0) {
            throw AgentToolException.badArg("Unsequenced legacy rows make this summary range unprovable; no watermark is advanced");
        }
        var rows = messageRepository.summaryRange(chatId, anchor.getSequenceNumber(), anchor.getId(),
                through.getSequenceNumber(), through.getId(), from, to, PageRequest.of(0, MAX_ANCHORED_SUMMARY_MESSAGES + 1));
        if (rows.isEmpty() || rows.size() > MAX_ANCHORED_SUMMARY_MESSAGES
                || !anchorMessageId.equals(rows.get(0).getId()) || !throughMessageId.equals(rows.get(rows.size() - 1).getId())) {
            throw AgentToolException.badArg("Summary range is incomplete or exceeds 200 messages; choose a later anchor, never truncate silently");
        }
        long sequence = anchor.getSequenceNumber(), id = anchor.getId();
        List<Map<String, Object>> items = new java.util.ArrayList<>();
        for (Message row : rows) {
            var reference = summaryReference(row, chatId, authorized, storageZone());
            if (row.getSequenceNumber() < sequence || (row.getSequenceNumber() == sequence && row.getId() < id)
                    || row.getSequenceNumber() > through.getSequenceNumber()
                    || (row.getSequenceNumber().equals(through.getSequenceNumber()) && row.getId() > through.getId())
                    || items.stream().anyMatch(item -> row.getId().equals(item.get("messageId")))) {
                throw AgentToolException.badArg("Summary query returned an unordered/out-of-bound row");
            }
            sequence = row.getSequenceNumber(); id = row.getId();
            Map<String, Object> item = new LinkedHashMap<>(reference);
            item.put("chatId", chatId); item.put("senderId", row.getSenderId());
            item.put("senderName", row.getSenderId() == null ? null : senderName(row.getSenderId()));
            item.put("content", Boolean.TRUE.equals(row.getIsRecalled()) || row.getContent() == null ? "" : row.getContent());
            item.put("isRecalled", Boolean.TRUE.equals(row.getIsRecalled()));
            item.put("messageType", row.getMessageType().name());
            items.add(item);
        }
        // Re-read identity, membership and both references after the body query, before any data is released.
        if (!authorized.equals(scope(actorUserId, chatId))) throw new AgentException(AgentErrorCode.AGENT_AUTHZ_40301, "Summary scope changed");
        ensureMember(actorUserId, chatId);
        if (!anchorRef.equals(summaryReference(readSummaryReference(messageRepository, anchorMessageId, chatId, authorized, storageZone()), chatId, authorized, storageZone()))
                || !throughRef.equals(summaryReference(readSummaryReference(messageRepository, throughMessageId, chatId, authorized, storageZone()), chatId, authorized, storageZone()))) {
            throw AgentToolException.badArg("Summary anchor/end changed while reading");
        }
        // Permission is checked again after the final reference reads, before releasing the body.
        ensureMember(actorUserId, chatId);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("schemaVersion", 1); body.put("chatId", chatId); body.put("scopeKey", authorized.scopeKey());
        body.put("anchor", anchorRef); body.put("through", throughRef); body.put("messages", items);
        List<Map<String, Object>> references = items.stream().map(item -> Map.of(
                "messageId", item.get("messageId"), "sequenceNumber", item.get("sequenceNumber"),
                "revision", item.get("revision"), "createdAt", item.get("createdAt"))).toList();
        body.put("references", references);
        body.put("messageCount", items.size()); body.put("complete", true); // Query completeness only, never write authority.
        return body;
    }

    @AgentTool(name = "get_chat_profile",
            description = "Fetch chat metadata: name, type (direct/group), member ids.")
    public Map<String, Object> getChatProfile(
            @Actor Long actorUserId,
            @ToolParam(name = "chat_id") Long chatId
    ) {
        ensureMember(actorUserId, chatId);
        Chat chat = chatRepository.findById(chatId).orElseThrow(() -> AgentToolException.notFound("chat not found"));
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("chatId", chatId);
        body.put("chatType", chat.getType().name().toLowerCase());
        body.put("chatName", chat.getName() == null ? "" : chat.getName());
        body.put("memberIds", chatMemberRepository.findByChatId(chatId).stream().map(ChatMember::getUserId).toList());
        return body;
    }

    @AgentTool(name = "get_user_profile",
            description = "Fetch a user's display profile. Useful for mentioning correct nicknames.")
    public Map<String, Object> getUserProfile(
            @Actor Long actorUserId,
            @ToolParam(name = "user_id") Long userId
    ) {
        ensureActorExists(actorUserId);
        if (scopeService == null) throw new AgentException(AgentErrorCode.AGENT_AUTHZ_40301, "Scope unavailable");
        scopeService.requireUser(actorUserId, userId);
        return profile(userRepository.findById(userId).orElseThrow(() -> AgentToolException.notFound("user not found")));
    }

    @AgentTool(name = "get_message_by_id",
            description = "Fetch a single message by id (used for reply suggestion to inspect target message).")
    public Map<String, Object> getMessageById(
            @Actor Long actorUserId,
            @ToolParam(name = "message_id") Long messageId
    ) {
        var attribution = messageRepository.findScopeAttribution(messageId)
                .orElseThrow(() -> AgentToolException.notFound("message not found"));
        var authorized = scope(actorUserId, attribution.getChatId());
        var at = attribution.getCreatedAt();
        if (at == null || (authorized.timeRange().fromLocal(storageZone()) != null && at.isBefore(authorized.timeRange().fromLocal(storageZone())))
                || (authorized.timeRange().toLocal(storageZone()) != null && !at.isBefore(authorized.timeRange().toLocal(storageZone()))))
            throw new AgentException(AgentErrorCode.AGENT_AUTHZ_40301, "Message outside scope window");
        ensureMember(actorUserId, attribution.getChatId());
        Message message = messageRepository.findById(messageId)
                .orElseThrow(() -> AgentToolException.notFound("message not found"));
        // The loaded row, not the earlier projection, is what gets released.
        if (!attribution.getChatId().equals(message.getChatId()))
            throw new AgentException(AgentErrorCode.AGENT_AUTHZ_40301, "Message outside scope");
        var currentScope = scope(actorUserId, message.getChatId());
        var currentTime = message.getCreatedAt();
        if (currentTime == null
                || (currentScope.timeRange().fromLocal(storageZone()) != null
                    && currentTime.isBefore(currentScope.timeRange().fromLocal(storageZone())))
                || (currentScope.timeRange().toLocal(storageZone()) != null
                    && !currentTime.isBefore(currentScope.timeRange().toLocal(storageZone())))) {
            throw new AgentException(AgentErrorCode.AGENT_AUTHZ_40301, "Message outside scope window");
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("messageId", message.getId());
        body.put("chatId", message.getChatId());
        body.put("senderId", message.getSenderId());
        body.put("senderName", message.getSenderId() == null ? null : senderName(message.getSenderId()));
        body.put("content", Boolean.TRUE.equals(message.getIsRecalled()) ? "" : message.getContent());
        body.put("createdAt", currentTime.toString());
        body.put("revision", message.getRevision());
        body.put("sequenceNumber", message.getSequenceNumber());
        return body;
    }

    @AgentTool(name = "find_user_by_username",
            description = "Resolve a user's profile from their @username handle. "
                    + "Use this WHENEVER the user mentions someone by an @handle (e.g. '@test00001', "
                    + "'帮我看一下 @bob 的资料'). The returned payload includes the numeric userId, "
                    + "which can then be passed to other tools like get_user_profile or used in answers.")
    public Map<String, Object> findUserByUsername(
            @Actor Long actorUserId,
            @ToolParam(name = "username",
                    description = "The username handle, with or without a leading '@'. e.g. 'test00001' or '@test00001'.")
            String username
    ) {
        ensureActorExists(actorUserId);
        // Same profile shape as get_user_profile: callers may compare the two.
        var candidate = candidateByHandle(actorUserId, username);
        return profile(userRepository.findById(candidate.getId())
                .orElseThrow(() -> AgentToolException.notFound("user not found")));
    }

    @AgentTool(name = "list_my_chats",
            description = "List the actor's own chats (1-on-1 and group), most-recent first. "
                    + "Use this when the user refers to a chat by name — e.g. '总结一下「项目A推进群」' "
                    + "or '我和谁在聊' — and you don't yet know the numeric chatId. The optional "
                    + "`query` does case-insensitive substring matching on the chat name (for direct "
                    + "chats the name is the other person's @handle).")
    public Map<String, Object> listMyChats(
            @Actor Long actorUserId,
            @ToolParam(name = "query", description = "Optional fuzzy match on chat name. Empty = list all.", required = false)
            String query,
            @ToolParam(name = "type", description = "Optional filter; omit to include both.", required = false,
                    enumValues = {"direct", "group"})
            String type,
            @ToolParam(name = "limit", description = "Max rows to return, 1..50. Default 20.", required = false)
            Integer limit
    ) {
        ensureActorExists(actorUserId);
        String q = query == null ? "" : query.trim().toLowerCase();

        List<Map<String, Object>> rows = chatRepository.findByUserIdOrderByLastMessageAtDesc(actorUserId).stream()
                .filter(c -> type == null || c.getType().name().equals(type))
                .map(c -> {
                    Map<String, Object> row = new LinkedHashMap<>();
                    row.put("chatId", c.getId());
                    row.put("type", c.getType().name().toLowerCase());
                    String groupName = c.getName() == null ? "" : c.getName();
                    // Direct chats are shown under the other member's handle.
                    row.put("name", c.getType() != Chat.ChatType.direct ? groupName
                            : chatMemberRepository.findByChatId(c.getId()).stream()
                                    .filter(cm -> !actorUserId.equals(cm.getUserId()))
                                    .findFirst()
                                    .flatMap(cm -> userRepository.findById(cm.getUserId()))
                                    .map(u -> "@" + u.getUsername())
                                    .orElse(groupName));
                    // A candidate is an id and a label. When a chat was last active is chat
                    // data, and this listing also covers chats outside the run's scope.
                    return row;
                })
                .filter(row -> q.isEmpty() || ((String) row.get("name")).toLowerCase().contains(q))
                .limit(limit == null ? 20 : Math.max(1, Math.min(limit, 50)))
                .toList();

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("chats", rows);
        return body;
    }

    @AgentTool(name = "find_direct_chat_with_user",
            description = "Find the 1-on-1 (direct) chat between the actor and a named user. "
                    + "Use this when the user says things like '我和 @test00001 的聊天', '总结我和 bob 的对话'. "
                    + "Returns the chatId, then call get_recent_messages with that chatId. "
                    + "If no direct chat exists, this returns an error — tell the user there isn't one.")
    public Map<String, Object> findDirectChatWithUser(
            @Actor Long actorUserId,
            @ToolParam(name = "username", description = "Other party's @handle, with or without leading '@'.")
            String username
    ) {
        ensureActorExists(actorUserId);
        var other = candidateByHandle(actorUserId, username);
        // The query is scoped to the actor, so only the actor's own direct chat can match.
        Chat chat = chatRepository.findDirectChatBetweenUsers(actorUserId, other.getId())
                .orElseThrow(() -> AgentToolException.notFound("no direct chat with @" + other.getUsername()));
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("chatId", chat.getId());
        body.put("type", chat.getType().name().toLowerCase());
        body.put("otherUserId", other.getId());
        body.put("otherUsername", other.getUsername());
        return body;
    }

    private void ensureMember(Long userId, Long chatId) {
        scope(userId, chatId);
        if (!chatMemberRepository.existsByChatIdAndUserId(chatId, userId)) {
            throw new AgentException(AgentErrorCode.AGENT_AUTHZ_40301, "No permission for this chat", Map.of("chatId", chatId));
        }
    }

    private void ensureActorExists(Long actorUserId) {
        if (!userRepository.existsById(actorUserId)) {
            throw new AgentException(AgentErrorCode.AGENT_AUTHZ_40301, "Actor user not found");
        }
    }

    private UserRepository.AgentCandidate candidateByHandle(Long actor, String username) {
        if(username == null || username.isBlank()) throw AgentToolException.badArg("username is blank");
        String handle = username.trim().replaceFirst("^@", "").trim();
        if (handle.isBlank()) throw AgentToolException.badArg("username is blank");
        var candidates = userRepository.findAgentCandidates(actor,handle);
        if(candidates.size() != 1) throw AgentToolException.notFound("No unique owned candidate");
        return candidates.get(0);
    }

    private User userByHandle(String username) {
        String trimmed = username.trim();
        String handle = trimmed.startsWith("@") ? trimmed.substring(1) : trimmed;
        if (handle.isBlank()) {
            throw AgentToolException.badArg("username is blank");
        }
        return userRepository.findByUsername(handle)
                .orElseThrow(() -> AgentToolException.notFound("user not found: @" + handle));
    }

    private String senderName(Long senderId) {
        return senderId == null ? null : userRepository.findById(senderId).map(User::getUsername).orElse("unknown");
    }

    private static Map<String, Object> profile(User user) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("userId", user.getId());
        body.put("username", user.getUsername());
        body.put("nickname", user.getUsername());
        body.put("timezone", "Asia/Shanghai");
        return body;
    }
}
