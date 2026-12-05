package com.nexus.chat.service;

import com.nexus.chat.exception.BusinessException;
import com.nexus.chat.repository.BlockedUserRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/** Pairwise contact policy, never a policy over all members of a shared group. */
@Service
@RequiredArgsConstructor
public class ContactInteractionPolicy {
    private final BlockedUserRepository blocks;

    public void requireAllowed(Long actor, Long target) {
        if (actor == null || target == null || blocks.existsByUserIdAndBlockedUserId(actor, target)
                || blocks.existsByUserIdAndBlockedUserId(target, actor))
            throw new BusinessException("Contact interaction unavailable");
    }
}
