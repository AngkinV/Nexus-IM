package com.nexus.chat.service;

import com.nexus.chat.repository.UserSessionRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;

/** A single source for REST and already-open socket session validity. */
@Component
@RequiredArgsConstructor
public class AuthSessionValidator {
    private final UserSessionRepository sessions;
    private final PublicAuthPolicy policy;

    @org.springframework.transaction.annotation.Transactional(
            propagation = org.springframework.transaction.annotation.Propagation.REQUIRES_NEW, readOnly = true)
    public boolean active(Long userId, String token) {
        return userId != null && token != null && !token.isBlank()
                && sessions.isActiveSession(userId, token, LocalDateTime.now(), policy.singleSession());
    }

    /** SID ownership, expiry and revocation are mandatory in every environment. */
    public boolean enforced() { return true; }

    /** Only public single-session mode requires the fresh-SID JWT policy version. */
    public boolean requiresCurrentSessionPolicy() { return policy.singleSession(); }
}
