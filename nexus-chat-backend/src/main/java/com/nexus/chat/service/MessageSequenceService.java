package com.nexus.chat.service;

import com.nexus.chat.repository.MessageRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/** DB-authoritative allocation, valid only inside the transaction that saves the message.
 * The pipeline clock lock is held until that transaction commits or rolls back.
 */
@Service
@RequiredArgsConstructor
public class MessageSequenceService {
    private final MessageRepository messages;
    private final MessageRevisionService revisions;

    public long nextSequenceNumber(Long chatId) {
        revisions.lock();
        return messages.maxSequence(chatId) + 1;
    }
}
