package com.nexus.chat.service;

import com.nexus.chat.model.User;
import com.nexus.chat.repository.UserRepository;
import com.nexus.chat.repository.InviteCodeRepository;
import com.nexus.chat.security.JwtTokenProvider;
import org.junit.jupiter.api.Test;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.util.ReflectionTestUtils;
import java.util.Optional;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Password recovery production orchestration with isolated mocks only. NOT RUN. */
class PasswordRecoveryHardeningTest {
    private final UserRepository users = mock(UserRepository.class);
    private final PasswordEncoder passwords = mock(PasswordEncoder.class);
    private final VerificationCodeService codes = mock(VerificationCodeService.class);
    private final SecurityService security = mock(SecurityService.class);
    private final RecoveryAttemptLedger attempts = mock(RecoveryAttemptLedger.class);

    private AuthService service(boolean emailEnabled, boolean publicSingle) {
        AuthService service = new AuthService(users,passwords,mock(JwtTokenProvider.class),codes,security,
                mock(FileAccessService.class),new RegistrationPolicy(mock(InviteCodeRepository.class),false,emailEnabled),
                new LoginThrottle(0,15),new PublicAuthPolicy(publicSingle,publicSingle));
        ReflectionTestUtils.setField(service,"recoveryAttempts",attempts); return service;
    }
    private void proof() {
        User user = new User(); user.setId(7L); user.setEmail("synthetic@example.invalid"); user.setPasswordHash("old-hash");
        when(users.findIdForLogin("synthetic@example.invalid")).thenReturn(Optional.of(7L));
        when(users.findForSecurityUpdate(7L)).thenReturn(Optional.of(user));
        when(codes.consumeRecoveryCode("synthetic@example.invalid","123456")).thenReturn(true);
        when(passwords.encode("new-password-123")).thenReturn("new-hash");
    }
    @Test void publicRecoveryIsDisabledBeforeLookingUpAccountsOrProofs() {
        AuthService service = service(false,true);
        assertEquals(false,service.recoveryPolicy().get("enabled"));
        assertThrows(RuntimeException.class, () -> service.resetPassword("synthetic@example.invalid","123456","new-password-123",null));
        verifyNoInteractions(users,codes,attempts);
    }
    @Test void localEmailProofAndSecondFactorPrecedePasswordWriteAndAllSessionRevoke() {
        proof(); AuthService service = service(true,false);
        service.resetPassword("synthetic@example.invalid","123456","new-password-123","synthetic-proof");
        var order = inOrder(attempts,users,codes,security,passwords);
        order.verify(attempts).charge("synthetic@example.invalid","reset",5);
        order.verify(users).findIdForLogin("synthetic@example.invalid");
        order.verify(users).findForSecurityUpdate(7L);
        order.verify(codes).consumeRecoveryCode("synthetic@example.invalid","123456");
        order.verify(security).requireRecoverySecondFactor(7L,"synthetic-proof");
        order.verify(passwords).matches("new-password-123","old-hash");
        order.verify(passwords).encode("new-password-123");
        order.verify(users).save(org.mockito.ArgumentMatchers.any(User.class));
        order.verify(security).recordPasswordChange(7L,"new-password-123");
        order.verify(security).revokeAllSessionsForRecovery(7L);
    }
    @Test void invalidSecondFactorCannotWritePasswordOrRevokeSessions() {
        proof(); AuthService service = service(true,false);
        doThrow(new com.nexus.chat.exception.BusinessException("factor required")).when(security).requireRecoverySecondFactor(7L,null);
        assertThrows(RuntimeException.class, () -> service.resetPassword("synthetic@example.invalid","123456","new-password-123",null));
        verify(users,never()).save(org.mockito.ArgumentMatchers.any());
        verify(security,never()).revokeAllSessionsForRecovery(org.mockito.ArgumentMatchers.anyLong());
    }
    @Test void unknownEmailSendReturnsWithoutCreatingProofButStillChargesAttempt() {
        service(true,false).sendRecoveryCode("synthetic@example.invalid");
        verify(attempts).charge("synthetic@example.invalid","send",3); verifyNoInteractions(codes);
    }
}
