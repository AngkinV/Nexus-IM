package com.nexus.chat.service;

import com.nexus.chat.config.ChatParticipantSchema;
import com.nexus.chat.exception.BusinessException;
import com.nexus.chat.model.AgentActor;
import com.nexus.chat.repository.ChatMemberRepository;
import com.nexus.chat.repository.JdbcAgentParticipantRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

/** Resolves a system actor only through its stable catalog and target-chat relation. */
@Service
@RequiredArgsConstructor
public class AgentParticipantService {
    private final ChatMemberRepository userMembers;
    private final ChatParticipantSchema schema;
    @Autowired(required = false)
    private JdbcAgentParticipantRepository participants;

    @Transactional(readOnly = true)
    public AgentActor requireParticipant(Long chatId, String agentId) {
        schema.requireEnabled();
        if (participants == null || !participants.isParticipant(chatId, agentId)) {
            throw new BusinessException("error.message.agent.not.participant");
        }
        return participants.findActiveActor(agentId)
                .orElseThrow(() -> new BusinessException("error.message.agent.unknown"));
    }

    @Transactional(readOnly = true)
    public List<AgentActor> listForUser(Long chatId, Long userId) {
        if (!userMembers.existsByChatIdAndUserId(chatId, userId)) throw new BusinessException("error.chat.not.member");
        schema.requireEnabled();
        if (participants == null) throw new BusinessException("error.message.agent.participant.disabled");
        return participants.findActiveForChat(chatId);
    }

    public List<com.nexus.chat.dto.AgentParticipantDTO> listParticipantDtos(Long chatId, Long userId) {
        return listForUser(chatId, userId).stream()
                .map(com.nexus.chat.dto.AgentParticipantDTO::from).toList();
    }

    /** Explicit relationship write primitive; stage B deliberately exposes no REST/client writer. */
    @Transactional
    public void addForMember(Long chatId, Long userId, String agentId) {
        if (!userMembers.existsByChatIdAndUserId(chatId, userId)) throw new BusinessException("error.chat.not.member");
        schema.requireEnabled();
        if (participants == null || participants.findActiveActor(agentId).isEmpty()) {
            throw new BusinessException("error.message.agent.unknown");
        }
        participants.addParticipant(chatId, agentId);
    }

    /** Explicit relationship write primitive; stage B deliberately exposes no REST/client writer. */
    @Transactional
    public void removeForMember(Long chatId, Long userId, String agentId) {
        if (!userMembers.existsByChatIdAndUserId(chatId, userId)) throw new BusinessException("error.chat.not.member");
        schema.requireEnabled();
        if (participants == null) throw new BusinessException("error.message.agent.participant.disabled");
        participants.removeParticipant(chatId, agentId);
    }
}
