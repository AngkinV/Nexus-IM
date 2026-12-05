package com.nexus.chat.service;

import org.junit.jupiter.api.Test;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.test.util.ReflectionTestUtils;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

class AuditMailBoundaryTest {
    @Test
    void auditCodeRequestCannotPersistOrClaimEmailSent() {
        var codes = mock(com.nexus.chat.repository.EmailVerificationCodeRepository.class);
        var users = mock(com.nexus.chat.repository.UserRepository.class);
        var email = mock(EmailService.class);
        var service = new VerificationCodeService(codes, users, email);
        ReflectionTestUtils.setField(service, "auditMailDisabled", true);
        assertThrows(com.nexus.chat.exception.BusinessException.class,
                () -> service.sendVerificationCode("synthetic@example.invalid",
                        com.nexus.chat.model.EmailVerificationCode.CodeType.REGISTER));
        verifyNoInteractions(codes, users, email);
    }

    @Test
    void auditUnconfiguredMailMakesZeroSenderCalls() {
        JavaMailSender sender = mock(JavaMailSender.class);
        EmailService service = new EmailService(sender);
        ReflectionTestUtils.setField(service, "auditMailDisabled", true);
        assertThrows(IllegalStateException.class,
                () -> service.sendVerificationCode("synthetic@example.invalid", "000000"));
        verifyNoInteractions(sender);
    }
}
