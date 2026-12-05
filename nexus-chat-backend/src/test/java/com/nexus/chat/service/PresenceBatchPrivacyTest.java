package com.nexus.chat.service;

import com.nexus.chat.model.UserPrivacySettings;
import com.nexus.chat.repository.UserPrivacySettingsRepository;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationEventPublisher;

import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class PresenceBatchPrivacyTest {
    @Test void batchRetainsIndependentVisibilityAndMissingSettingsDefaults() {
        RedisCacheService cache = mock(RedisCacheService.class);
        UserPrivacySettingsRepository privacy = mock(UserPrivacySettingsRepository.class);
        PresenceService service = new PresenceService(cache, privacy, mock(ApplicationEventPublisher.class));
        UserPrivacySettings hiddenOnline = setting(1L, false, true);
        UserPrivacySettings hiddenSeen = setting(2L, true, false);
        when(privacy.findByUserIdIn(anyCollection())).thenReturn(List.of(hiddenOnline, hiddenSeen));
        LocalDateTime seen = LocalDateTime.of(2026, 11, 29, 0, 0);
        when(cache.hasPresenceLease(anyLong(), anyLong())).thenReturn(true);
        when(cache.getPresenceLastSeen(anyLong())).thenReturn(seen);
        var result = service.getVisiblePresence(List.of(1L, 2L, 3L, 1L));
        assertEquals(3, result.size());
        assertNull(result.get(1L).online());
        assertEquals(seen, result.get(1L).lastSeen());
        assertTrue(result.get(2L).online());
        assertNull(result.get(2L).lastSeen());
        assertTrue(result.get(3L).online());
        assertEquals(seen, result.get(3L).lastSeen());
        verify(privacy).findByUserIdIn(anyCollection());
        verify(privacy, never()).findByUserId(anyLong());
        verify(cache, never()).hasPresenceLease(eq(1L), anyLong());
        verify(cache, never()).getPresenceLastSeen(2L);
    }

    @Test void failedPrivacyLookupFailsClosedWithoutConsultingLeases() {
        RedisCacheService cache = mock(RedisCacheService.class);
        UserPrivacySettingsRepository privacy = mock(UserPrivacySettingsRepository.class);
        PresenceService service = new PresenceService(cache, privacy, mock(ApplicationEventPublisher.class));
        when(privacy.findByUserIdIn(anyCollection())).thenThrow(new IllegalStateException("synthetic unavailable"));
        var result = service.getVisiblePresence(List.of(1L, 2L));
        assertNull(result.get(1L).online());
        assertNull(result.get(1L).lastSeen());
        assertNull(result.get(2L).online());
        verifyNoInteractions(cache);
    }

    @Test void unavailableLeaseIsUnknownNotOfflineAndDoesNotHideAvailableLastSeen() {
        RedisCacheService cache = mock(RedisCacheService.class);
        UserPrivacySettingsRepository privacy = mock(UserPrivacySettingsRepository.class);
        PresenceService service = new PresenceService(cache, privacy, mock(ApplicationEventPublisher.class));
        when(privacy.findByUserIdIn(anyCollection())).thenReturn(List.of());
        when(cache.hasPresenceLease(anyLong(), anyLong())).thenThrow(new IllegalStateException("synthetic unavailable"));
        LocalDateTime seen = LocalDateTime.of(2026, 11, 29, 0, 0);
        when(cache.getPresenceLastSeen(1L)).thenReturn(seen);
        var result = service.getVisiblePresence(List.of(1L));
        assertNull(result.get(1L).online());
        assertEquals(seen, result.get(1L).lastSeen());
    }

    @Test void emptyBatchDoesNotQueryAnything() {
        RedisCacheService cache = mock(RedisCacheService.class);
        UserPrivacySettingsRepository privacy = mock(UserPrivacySettingsRepository.class);
        PresenceService service = new PresenceService(cache, privacy, mock(ApplicationEventPublisher.class));
        assertTrue(service.getVisiblePresence(List.of()).isEmpty());
        verifyNoInteractions(cache, privacy);
    }

    private static UserPrivacySettings setting(Long id, boolean online, boolean seen) {
        UserPrivacySettings setting = new UserPrivacySettings();
        setting.setUserId(id);
        setting.setShowOnlineStatus(online);
        setting.setShowLastSeen(seen);
        return setting;
    }
}
