package com.nexus.chat.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.nexus.chat.model.Contact;
import com.nexus.chat.model.User;
import com.nexus.chat.model.UserPrivacySettings;
import com.nexus.chat.repository.*;
import com.nexus.chat.service.ContactService;
import com.nexus.chat.service.PresenceService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class SyncContactPrivacyTest {
    @AfterEach void clearAuthentication() { SecurityContextHolder.clearContext(); }

    @Test void deltaUsesOrdinaryContactPrivacyForHiddenVisibleAndMissingSettings() throws Exception {
        ContactRepository contacts = mock(ContactRepository.class);
        UserRepository users = mock(UserRepository.class);
        UserPrivacySettingsRepository privacy = mock(UserPrivacySettingsRepository.class);
        ContactService service = mock(ContactService.class, CALLS_REAL_METHODS);
        ReflectionTestUtils.setField(service, "contactRepository", contacts);
        ReflectionTestUtils.setField(service, "userRepository", users);
        ReflectionTestUtils.setField(service, "privacySettingsRepository", privacy);
        ReflectionTestUtils.setField(service, "presenceService", mock(PresenceService.class));
        Contact relation = new Contact();
        relation.setId(10L);
        relation.setUserId(1L);
        relation.setContactUserId(2L);
        User target = new User();
        target.setId(2L);
        target.setUsername("contact");
        target.setEmail("hidden@example.invalid");
        target.setPhone("synthetic-phone");
        when(contacts.findByUserId(1L)).thenReturn(List.of(relation));
        when(users.findAllByIdIn(List.of(2L))).thenReturn(List.of(target));
        SyncController controller = mock(SyncController.class, CALLS_REAL_METHODS);
        ReflectionTestUtils.setField(controller, "chatMemberRepository", mock(ChatMemberRepository.class));
        ReflectionTestUtils.setField(controller, "contactService", service);
        var messages = mock(com.nexus.chat.service.MessageService.class);
        when(messages.getBoundedDelta(1L, 0, 0, null, 100)).thenReturn(
                new com.nexus.chat.service.MessageService.BoundedDelta(0, 0, 0, false, List.of(), List.of()));
        ReflectionTestUtils.setField(controller, "messageService", messages);
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken("1", null, List.of()));
        UserPrivacySettings settings = new UserPrivacySettings();
        settings.setUserId(2L);
        ObjectMapper json = new ObjectMapper().findAndRegisterModules();
        for (boolean visible : List.of(false, true)) {
            settings.setShowEmail(visible);
            settings.setShowPhone(visible);
            when(privacy.findByUserIdIn(List.of(2L))).thenReturn(List.of(settings));
            var dto = controller.getDelta(null, "contacts").getBody().getContacts().get(0);
            assertEquals(visible ? target.getEmail() : null, dto.getEmail());
            assertEquals(visible ? target.getPhone() : null, dto.getPhone());
            String payload = json.writeValueAsString(dto);
            assertEquals(visible, payload.contains(target.getEmail()));
            assertEquals(visible, payload.contains(target.getPhone()));
        }
        when(privacy.findByUserIdIn(List.of(2L))).thenReturn(List.of());
        var dto = controller.getDelta(null, "contacts").getBody().getContacts().get(0);
        assertNull(dto.getEmail());
        assertNull(dto.getPhone());
        verify(contacts, times(3)).findByUserId(1L);
    }
}
