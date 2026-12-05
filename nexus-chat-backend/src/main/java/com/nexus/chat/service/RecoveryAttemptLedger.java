package com.nexus.chat.service;

import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import com.nexus.chat.exception.BusinessException;

/** Recovery limits remain enabled locally and survive failed/reset transactions and restarts. */
@Service
@RequiredArgsConstructor
public class RecoveryAttemptLedger {
    private final JdbcTemplate jdbc;

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void charge(String email, String purpose, int cap) {
        long window = System.currentTimeMillis() / 900_000L;
        jdbc.update("INSERT IGNORE INTO recovery_attempt_ledger (email,purpose,window_id,attempts) VALUES (?,?,?,0)",email,purpose,window);
        int count = jdbc.queryForObject("SELECT attempts FROM recovery_attempt_ledger WHERE email=? AND purpose=? AND window_id=? FOR UPDATE",Integer.class,email,purpose,window);
        if (count >= cap) throw new BusinessException("Recovery attempts exceeded; try later");
        jdbc.update("UPDATE recovery_attempt_ledger SET attempts=attempts+1 WHERE email=? AND purpose=? AND window_id=?",email,purpose,window);
    }
}
