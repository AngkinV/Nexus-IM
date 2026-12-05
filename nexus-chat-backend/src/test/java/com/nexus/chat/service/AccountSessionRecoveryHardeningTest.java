package com.nexus.chat.service;

import com.nexus.chat.model.User;
import com.nexus.chat.model.UserSession;
import com.nexus.chat.model.UserSecuritySettings;
import com.nexus.chat.repository.*;
import org.junit.jupiter.api.Test;
import org.springframework.security.crypto.password.PasswordEncoder;
import java.time.LocalDateTime;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

/** Source-only regression; synthetic accounts, no Spring context/Redis/DB/model. NOT RUN. */
class AccountSessionRecoveryHardeningTest {
    private final UserSessionRepository sessions = mock(UserSessionRepository.class);
    private final UserRepository users = mock(UserRepository.class);
    private final UserSecuritySettingsRepository settings = mock(UserSecuritySettingsRepository.class);
    private final PasswordEncoder passwords = mock(PasswordEncoder.class);
    private final RedisMessageRelay relay = mock(RedisMessageRelay.class);
    private final SecurityService service = new SecurityService(sessions, mock(LoginHistoryRepository.class), settings, users, passwords, relay);

    private UserSession session(long id, String token, boolean flag) {
        UserSession s = new UserSession(); s.setId(id); s.setUserId(7L); s.setSessionToken(token); s.setIsCurrent(flag);
        s.setExpiresAt(LocalDateTime.now().plusDays(1)); return s;
    }
    private void authorized(String token) {
        when(users.findForSecurityUpdate(7L)).thenReturn(Optional.of(new User()));
        when(sessions.isActiveSession(eq(7L), eq(token), any(), eq(false))).thenReturn(true);
    }
    @Test void alternatingListsAreRequestLocalAndNeverPersistFlags() {
        authorized("a"); authorized("b");
        when(sessions.findByUserIdOrderByLastActiveDesc(7L)).thenReturn(List.of(session(1,"a",false), session(2,"b",true)));
        assertTrue(service.listSessions(7L,"a").get(0).getIsCurrent());
        assertFalse(service.listSessions(7L,"b").get(0).getIsCurrent());
        assertTrue(service.listSessions(7L,"a").get(0).getIsCurrent());
        verify(sessions,never()).save(any()); verify(sessions,never()).saveAll(any());
    }
    @Test void revokeOthersKeepsRequestSidDespiteOtherDevicesFlag() {
        authorized("a"); UserSession a = session(1,"a",false), b = session(2,"b",true);
        when(sessions.findByUserIdOrderByLastActiveDesc(7L)).thenReturn(List.of(a,b));
        service.revokeOtherSessions(7L,"a");
        verify(sessions).deleteAll(List.of(b)); verify(relay).revokeSessions(7L,List.of("b"),"session_revoked");
    }
    @Test void noTokenCannotSelectAGlobalCurrentSession() {
        when(users.findForSecurityUpdate(7L)).thenReturn(Optional.of(new User()));
        assertThrows(RuntimeException.class, () -> service.revokeOtherSessions(7L));
        verify(sessions,never()).deleteAll(any());
    }
    @Test void sharedSidIsOneSessionNotTwoDevices() {
        authorized("shared");
        when(sessions.findByUserIdOrderByLastActiveDesc(7L)).thenReturn(List.of(session(1,"shared",false)));
        service.revokeOtherSessions(7L,"shared"); verify(sessions,never()).deleteAll(any());
    }
    @Test void enabledLocalTwoFactorIsMandatoryForRecovery() {
        authorized("a"); UserSecuritySettings s = new UserSecuritySettings();
        s.setTwoFactorEnabled(true); s.setTwoFactorSecret("synthetic-not-a-totp-secret");
        when(settings.findByUserId(7L)).thenReturn(Optional.of(s));
        assertThrows(RuntimeException.class, () -> service.requireRecoverySecondFactor(7L,null));
        verify(settings,never()).save(any());
    }
    @Test void recoveryBackupProofIsConsumedOnce() {
        authorized("a"); UserSecuritySettings s = new UserSecuritySettings();
        s.setTwoFactorEnabled(true); s.setTwoFactorSecret("synthetic-not-a-totp-secret"); s.setBackupCodes("synthetic-hash");
        when(settings.findByUserId(7L)).thenReturn(Optional.of(s));
        when(passwords.matches("ABCD-EFGH","synthetic-hash")).thenReturn(true);
        service.requireRecoverySecondFactor(7L,"ABCD-EFGH"); assertEquals("",s.getBackupCodes());
        assertThrows(RuntimeException.class, () -> service.requireRecoverySecondFactor(7L,"ABCD-EFGH"));
    }
    @Test void localValidatorChecksOwnerExpiryAndRevocation() {
        AuthSessionValidator validator = new AuthSessionValidator(sessions,new PublicAuthPolicy(false,false));
        assertTrue(validator.enforced()); assertFalse(validator.active(7L,null));
        authorized("a"); assertTrue(validator.active(7L,"a")); assertFalse(validator.active(8L,"a"));
        when(sessions.isActiveSession(eq(7L),eq("a"),any(),eq(false))).thenReturn(false);
        assertFalse(validator.active(7L,"a"));
    }
}
