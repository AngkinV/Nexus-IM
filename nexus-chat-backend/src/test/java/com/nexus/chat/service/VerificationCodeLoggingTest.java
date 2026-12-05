package com.nexus.chat.service;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.nexus.chat.model.EmailVerificationCode.CodeType;
import com.nexus.chat.repository.EmailVerificationCodeRepository;
import com.nexus.chat.repository.UserRepository;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class VerificationCodeLoggingTest {
    @Test
    void invalidProofRemainsRejectedWithoutLoggingItsValue() {
        var codes = mock(EmailVerificationCodeRepository.class);
        var service = new VerificationCodeService(codes, mock(UserRepository.class), mock(EmailService.class));
        String email = "audit-proof@example.test";
        String proof = "498621"; // Synthetic invalid input, not an operational credential.
        when(codes.findByEmailAndCodeAndTypeAndUsedFalse(email, proof, CodeType.RESET_PASSWORD))
                .thenReturn(Optional.empty());
        var logger = (Logger) LoggerFactory.getLogger(VerificationCodeService.class);
        var appender = new ListAppender<ILoggingEvent>();
        appender.start();
        logger.addAppender(appender);
        try {
            assertFalse(service.verifyCode(email, proof, CodeType.RESET_PASSWORD));
            verify(codes).findByEmailAndCodeAndTypeAndUsedFalse(email, proof, CodeType.RESET_PASSWORD);
            assertTrue(appender.list.stream().anyMatch(event -> event.getLevel() == Level.WARN));
            for (var event : appender.list) {
                assertFalse(event.getFormattedMessage().contains(proof));
                if (event.getArgumentArray() != null) {
                    for (Object argument : event.getArgumentArray()) assertNotEquals(proof, argument);
                }
            }
            verify(codes, never()).save(any());
        } finally {
            logger.detachAppender(appender);
            appender.stop();
        }
    }
}
