package com.nexus.chat.service;

import com.nexus.chat.config.ChatParticipantSchema;
import com.nexus.chat.model.ActorRef;
import com.nexus.chat.model.AgentActor;
import com.nexus.chat.model.Message;
import com.nexus.chat.model.MessageAuthorMetadata;
import com.nexus.chat.model.MessageSource;
import com.nexus.chat.repository.JdbcAgentParticipantRepository;
import com.nexus.chat.repository.JdbcMessageAuthorMetadataRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Resolves only the author/provenance facts needed by chat-list last-message previews.
 * It deliberately does not call MessageService.mapToDTO: preview construction must stay
 * bounded by one metadata query plus one actor-participant batch query when M3 is on.
 */
@Service
@RequiredArgsConstructor
public class MessageAuthorPreviewResolver {
    private final ChatParticipantSchema schema;

    @Autowired(required = false)
    private JdbcMessageAuthorMetadataRepository metadata;

    @Autowired(required = false)
    private JdbcAgentParticipantRepository participants;

    public Map<Long, AuthorPreview> resolve(Collection<Message> messages) {
        List<Message> rows = messages == null ? List.of() : messages.stream()
                .filter(Objects::nonNull)
                .filter(message -> message.getId() != null)
                .toList();
        if (rows.isEmpty()) return Map.of();

        Map<Long, MessageAuthorMetadata> stored = schema.enabled()
                ? loadMetadata(rows)
                : Map.of();
        validateStoredAuthors(rows, stored);
        Map<JdbcAgentParticipantRepository.ParticipantKey, AgentActor> agents = schema.enabled()
                ? loadAgents(rows, stored)
                : Map.of();

        Map<Long, AuthorPreview> result = new LinkedHashMap<>();
        for (Message message : rows) {
            MessageAuthorMetadata authorMetadata = stored.get(message.getId());
            result.put(message.getId(), resolveOne(message, authorMetadata, agents));
        }
        return result;
    }

    private Map<Long, MessageAuthorMetadata> loadMetadata(List<Message> messages) {
        if (metadata == null) {
            throw new IllegalStateException("M3 metadata repository unavailable while enabled");
        }
        return metadata.findByMessageIds(messages.stream().map(Message::getId).toList());
    }

    private void validateStoredAuthors(List<Message> messages, Map<Long, MessageAuthorMetadata> stored) {
        for (Message message : messages) {
            MessageAuthorMetadata metadata = stored.get(message.getId());
            if (metadata == null) continue;
            ActorRef author = metadata.author();
            if (author.type() == ActorRef.Type.USER && !author.isUser(message.getSenderId())) {
                throw new IllegalStateException("Stored USER author does not match messages.sender_id");
            }
            if (author.type() == ActorRef.Type.AGENT
                    && (message.getSenderId() != null || message.getChatId() == null)) {
                throw new IllegalStateException("Stored AGENT author cannot be backed by this message row");
            }
        }
    }

    private Map<JdbcAgentParticipantRepository.ParticipantKey, AgentActor> loadAgents(
            List<Message> messages, Map<Long, MessageAuthorMetadata> stored) {
        Set<String> agentIds = stored.values().stream()
                .map(MessageAuthorMetadata::author)
                .filter(Objects::nonNull)
                .filter(author -> author.type() == ActorRef.Type.AGENT)
                .map(ActorRef::id)
                .collect(Collectors.toSet());
        if (agentIds.isEmpty()) return Map.of();
        if (participants == null) {
            throw new IllegalStateException("M3 agent participant repository unavailable while enabled");
        }
        List<Long> agentChatIds = messages.stream()
                .filter(message -> stored.containsKey(message.getId()))
                .filter(message -> stored.get(message.getId()).author().type() == ActorRef.Type.AGENT)
                .map(Message::getChatId)
                .distinct()
                .toList();
        return participants.findActiveForChatsAndAgents(agentChatIds, agentIds);
    }

    private AuthorPreview resolveOne(Message message, MessageAuthorMetadata stored,
                                     Map<JdbcAgentParticipantRepository.ParticipantKey, AgentActor> agents) {
        if (stored == null) {
            // A legacy row with no metadata is a USER only when its legacy sender exists.
            // Nullable sender rows stay authorless until a trusted typed record is present.
            ActorRef legacyAuthor = message.getSenderId() == null ? null : ActorRef.user(message.getSenderId());
            return new AuthorPreview(legacyAuthor, message.getSenderId(), null, null);
        }

        ActorRef author = stored.author();
        if (author.type() == ActorRef.Type.USER) {
            if (!author.isUser(message.getSenderId())) {
                throw new IllegalStateException("Stored USER author does not match messages.sender_id");
            }
            return new AuthorPreview(author, stored.invokingUserId(), stored.source(), null);
        }

        // An AGENT author is valid only with a nullable sender and an explicit relation
        // to this target chat. Never reinterpret a malformed row as USER(sender_id).
        if (message.getSenderId() != null) {
            throw new IllegalStateException("Stored AGENT author cannot be backed by a USER sender_id");
        }
        AgentActor agent = agents.get(new JdbcAgentParticipantRepository.ParticipantKey(
                message.getChatId(), author.id()));
        if (agent == null) {
            throw new IllegalStateException("Stored AGENT author is not a participant in its target chat");
        }
        return new AuthorPreview(author, stored.invokingUserId(), stored.source(), agent);
    }

    public record AuthorPreview(ActorRef author, Long invokingUserId, MessageSource source, AgentActor agent) {}
}
