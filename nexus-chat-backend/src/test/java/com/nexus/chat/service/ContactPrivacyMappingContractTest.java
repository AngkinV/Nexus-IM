package com.nexus.chat.service;

import com.nexus.chat.dto.ContactDTO;
import com.nexus.chat.model.Contact;
import com.nexus.chat.model.User;
import com.nexus.chat.model.UserPrivacySettings;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import static org.junit.jupiter.api.Assertions.*;

class ContactPrivacyMappingContractTest {
    @Test void missingSettingsHideAndExplicitFlagsIndependentlyReveal() {
        ContactService service = new ContactService(null, null, null, null, null, null, null, null, null);
        Contact contact = new Contact(); contact.setUserId(10L); contact.setContactUserId(20L);
        User user = new User(); user.setId(20L); user.setEmail("synthetic@example.invalid"); user.setPhone("synthetic-phone");
        PresenceService.VisiblePresence presence = new PresenceService.VisiblePresence(true, null);
        ContactDTO hidden = ReflectionTestUtils.invokeMethod(service, "mapToContactDTOWithPrivacy", contact, user, null, presence);
        assertNull(hidden.getEmail()); assertNull(hidden.getPhone()); assertNull(hidden.getIsOnline());
        UserPrivacySettings settings = new UserPrivacySettings();
        settings.setShowEmail(true); settings.setShowPhone(false); settings.setShowOnlineStatus(false);
        ContactDTO visible = ReflectionTestUtils.invokeMethod(service, "mapToContactDTOWithPrivacy", contact, user, settings, presence);
        assertEquals("synthetic@example.invalid", visible.getEmail());
        assertNull(visible.getPhone()); assertNull(visible.getIsOnline());
        assertEquals(20L, visible.getUserId());
    }
}
