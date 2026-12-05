package com.nexus.chat.config;

import jakarta.servlet.DispatcherType;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

class PublicQuotaInterceptorTest {
    static final long MINUTE = 60_000L;
    final AtomicLong clock = new AtomicLong(java.time.Instant.parse("2026-06-01T00:00:00Z").toEpochMilli());
    final com.nexus.chat.service.PublicQuotaLedger ledger = org.mockito.Mockito.mock(com.nexus.chat.service.PublicQuotaLedger.class);
    final java.util.Map<String, Long> dailyUploads = new java.util.HashMap<>();
    final java.util.Map<String, Integer> dailyModels = new java.util.HashMap<>();
    final java.util.Map<String, Long> reservations = new java.util.LinkedHashMap<>();
    final java.util.Map<String, String> resources = new java.util.HashMap<>();
    final java.util.Map<String, String> states = new java.util.HashMap<>();
    long occupied = -1;
    int sequence;
    @TempDir Path storage;

    String dayKey(long user) {
        return user + ":" + java.time.Instant.ofEpochMilli(clock.get()).atZone(java.time.ZoneOffset.UTC).toLocalDate();
    }

    @org.junit.jupiter.api.BeforeEach void installSyntheticPersistentLedger() {
        org.mockito.Mockito.when(ledger.reserveUpload(org.mockito.ArgumentMatchers.anyLong(), org.mockito.ArgumentMatchers.anyLong(),
                org.mockito.ArgumentMatchers.anyLong(), org.mockito.ArgumentMatchers.anyLong(), org.mockito.ArgumentMatchers.anyLong()))
                .thenAnswer(call -> admit(call.getArgument(0), call.getArgument(1), call.getArgument(2), call.getArgument(3), call.getArgument(4), 2));
        org.mockito.Mockito.when(ledger.reserveAvatar(org.mockito.ArgumentMatchers.anyLong(), org.mockito.ArgumentMatchers.anyLong(),
                org.mockito.ArgumentMatchers.anyLong(), org.mockito.ArgumentMatchers.anyLong(), org.mockito.ArgumentMatchers.anyLong()))
                .thenAnswer(call -> admit(call.getArgument(0), call.getArgument(1), call.getArgument(2), call.getArgument(3), call.getArgument(4), 1));
        org.mockito.Mockito.when(ledger.reserveKnowledgeSource(org.mockito.ArgumentMatchers.anyLong(), org.mockito.ArgumentMatchers.anyLong(),
                org.mockito.ArgumentMatchers.anyLong(), org.mockito.ArgumentMatchers.anyLong(), org.mockito.ArgumentMatchers.anyLong()))
                .thenAnswer(call -> admit(call.getArgument(0), call.getArgument(1), call.getArgument(2), call.getArgument(3), call.getArgument(4), 1));
        org.mockito.Mockito.doAnswer(call -> {
            String key = dayKey(call.getArgument(0));
            int count = dailyModels.getOrDefault(key, 0);
            if (count >= (int) call.getArgument(1)) throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.TOO_MANY_REQUESTS);
            dailyModels.put(key, count + 1);
            return null;
        }).when(ledger).chargeModel(org.mockito.ArgumentMatchers.anyLong(), org.mockito.ArgumentMatchers.anyInt());
        org.mockito.Mockito.doAnswer(call -> {
            String id = call.getArgument(0), resource = call.getArgument(1);
            if (!reservations.containsKey(id) || resource == null || resource.isBlank())
                throw new IllegalStateException("Reservation binding rejected");
            if ("admitted".equals(states.get(id)) && !resources.containsKey(id)) {
                resources.put(id, resource);
                states.put(id, "pending");
            } else if (!"pending".equals(states.get(id)) || !resource.equals(resources.get(id))) {
                throw new IllegalStateException("Reservation binding rejected");
            }
            return null;
        }).when(ledger).bindResource(org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyString());
        org.mockito.Mockito.doAnswer(call -> {
            String id = call.getArgument(0);
            if ("admitted".equals(states.get(id)) && !resources.containsKey(id)) release(id);
            else if ("pending".equals(states.get(id))) states.put(id, "uncertain");
            return null;
        }).when(ledger).markOutcome(org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyBoolean());
        org.mockito.Mockito.doAnswer(call -> {
            String id = call.getArgument(0), resource = call.getArgument(2);
            long bytes = call.getArgument(1);
            if ("admitted".equals(states.get(id)) && !resources.containsKey(id)) { release(id); return null; }
            if (!"pending".equals(states.get(id))) return null;
            long reserved = reservations.get(id);
            if (bytes < 0 || bytes > reserved) throw new IllegalStateException("Write exceeded reservation");
            occupied -= reserved - bytes;
            reservations.put(id, bytes); states.put(id, bytes == 0 ? "released" : "retained");
            resources.put(id, resource);
            return null;
        }).when(ledger).settleVerifiedWrite(org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyLong(), org.mockito.ArgumentMatchers.nullable(String.class));
        org.mockito.Mockito.doAnswer(call -> {
            String id = call.getArgument(0), resource = call.getArgument(2);
            long bytes = call.getArgument(1);
            var matching = reservations.keySet().stream().filter(key -> java.util.Objects.equals(resource, resources.get(key))
                    && java.util.Set.of("pending", "uncertain", "retained").contains(states.get(key))).toList();
            long total = 0;
            for (String key : matching) total = Math.addExact(total, reservations.get(key));
            if (!matching.contains(id) || bytes < 0 || bytes > total) throw new IllegalStateException("Invalid merge receipt");
            for (String key : matching) release(key);
            reservations.put(id, bytes); resources.put(id, resource); states.put(id, "retained"); occupied += bytes;
            return null;
        }).when(ledger).settleVerifiedMerge(org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyLong(), org.mockito.ArgumentMatchers.anyString());
        org.mockito.Mockito.doAnswer(call -> { release(call.getArgument(0)); return null; })
                .when(ledger).releaseConfirmedAbsent(org.mockito.ArgumentMatchers.anyString());
    }

    String admit(long user, long incoming, long baseline, long storageCap, long dailyCap, int multiplier) {
        if (occupied < 0) occupied = baseline;
        long physical = incoming * multiplier;
        if (occupied > storageCap - physical) throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.INSUFFICIENT_STORAGE);
        String key = dayKey(user);
        long charged = dailyUploads.getOrDefault(key, 0L);
        if (charged > dailyCap - incoming) throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.TOO_MANY_REQUESTS);
        dailyUploads.put(key, charged + incoming);
        occupied += physical;
        String id = "admission-" + ++sequence;
        reservations.put(id, physical);
        states.put(id, "admitted");
        return id;
    }

    void release(String id) {
        Long bytes = reservations.remove(id);
        if (bytes != null) {
            occupied -= bytes;
            states.put(id, "released");
            resources.remove(id);
        }
    }

    PublicQuotaInterceptor wired(PublicQuotaInterceptor quota) {
        org.springframework.test.util.ReflectionTestUtils.setField(quota, "ledger", ledger);
        org.springframework.test.util.ReflectionTestUtils.setField(quota, "storageBaseline",
                new com.nexus.chat.service.PublicStorageBaseline(List.of(storage, storage.resolve("missing"))));
        return quota;
    }

    PublicQuotaInterceptor quota(boolean enabled) {
        return wired(new PublicQuotaInterceptor(enabled, 1000, 5000, 3, 2, 400, true, List.of(storage, storage.resolve("missing")), clock::get));
    }

    @AfterEach void signOut() { SecurityContextHolder.clearContext(); }

    void signIn(long userId) {
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(userId, null, Collections.emptyList()));
    }

    MockHttpServletRequest request(String method, String path) { return new MockHttpServletRequest(method, path); }

    MockHttpServletRequest upload(String path, int bytes) {
        MockHttpServletRequest request = request("POST", path);
        request.setContentType("multipart/form-data; boundary=x");
        if (bytes >= 0) request.setContent(new byte[bytes]);
        return request;
    }

    int status(PublicQuotaInterceptor quota, MockHttpServletRequest request) throws Exception {
        MockHttpServletResponse response = new MockHttpServletResponse();
        boolean proceed;
        try {
            proceed = quota.preHandle(request, response, new Object());
        } catch (org.springframework.web.server.ResponseStatusException refused) {
            // Ledger refusals are rendered by the MVC exception boundary, not the interceptor.
            return refused.getStatusCode().value();
        }
        assertEquals(proceed, response.getStatus() == 200);
        if (!proceed) assertTrue(response.getContentAsString().startsWith("{\"message\":\""));
        return response.getStatus();
    }

    @Test void uploadAdmissionUsesInjectedSharedMeasurementNotConstructorRoots() throws Exception {
        PublicQuotaInterceptor quota = quota(true);
        var baseline = org.mockito.Mockito.mock(com.nexus.chat.service.PublicStorageBaseline.class);
        org.mockito.Mockito.when(baseline.measure()).thenReturn(73L);
        org.springframework.test.util.ReflectionTestUtils.setField(quota, "storageBaseline", baseline);
        signIn(7);
        assertEquals(200, status(quota, upload("/api/files/upload", 10)));
        org.mockito.Mockito.verify(baseline).measure();
        org.mockito.Mockito.verify(ledger).reserveUpload(7L, 10L, 73L, 5000L, 1000L);
        assertEquals(93L, occupied);
    }

    @Test void userAssetUploadUsesServiceAdmissionNotMultipartOrUnwiredReservation() throws Exception {
        PublicQuotaInterceptor quota = quota(true);
        var ledger = org.mockito.Mockito.mock(com.nexus.chat.service.PublicQuotaLedger.class);
        org.springframework.test.util.ReflectionTestUtils.setField(quota, "ledger", ledger);
        signIn(7);
        MockHttpServletRequest request = upload("/api/companion/user-assets/motion", -1);
        MockHttpServletResponse response = new MockHttpServletResponse();
        assertTrue(quota.preHandle(request, response, new Object()));
        quota.afterCompletion(request, response, new Object(), null);
        org.mockito.Mockito.verifyNoInteractions(ledger);
        assertNull(request.getAttribute(com.nexus.chat.service.UploadQuotaReceipt.RESOURCE_ATTRIBUTE));
    }

    @Test void workspaceMultipartUsesItsSqlLifecycleWithoutAnUnwiredReservation() throws Exception {
        PublicQuotaInterceptor quota = quota(true);
        signIn(7);
        MockHttpServletRequest request = upload("/api/agent/sessions/as_test/attachments", -1);
        MockHttpServletResponse response = new MockHttpServletResponse();
        assertTrue(quota.preHandle(request, response, new Object()));
        quota.afterCompletion(request, response, new Object(), null);
        org.mockito.Mockito.verifyNoInteractions(ledger);
        assertNull(request.getAttribute(com.nexus.chat.service.UploadQuotaReceipt.RESOURCE_ATTRIBUTE));
    }

    @Test void whenOffNothingIsCountedOrRefused() throws Exception {
        PublicQuotaInterceptor off = quota(false);
        signIn(7);
        Files.write(storage.resolve("full"), new byte[6000]);
        for (int i = 0; i < 20; i++) {
            assertEquals(200, status(off, upload("/api/files/upload", 900)));
            assertEquals(200, status(off, request("POST", "/api/agent/sessions/as_1/chat/stream")));
        }
        assertEquals(200, status(off, upload("/api/companion/assets/model", 10)));
    }

    @Test void anAccountsUploadsAreCappedPerDayAndOtherAccountsAreUnaffected() throws Exception {
        PublicQuotaInterceptor quota = quota(true);
        signIn(7);
        assertEquals(200, status(quota, upload("/api/files/upload", 600)));
        assertEquals(200, status(quota, upload("/api/users/7/avatar", 400)));
        // Avatar and KB are admitted at their service write boundary, not from the envelope.
        ledger.reserveAvatar(7, 400, 0, 5000, 1000);
        assertEquals(429, status(quota, upload("/api/files/upload/chunk", 1)));
        signIn(8);
        assertEquals(200, status(quota, upload("/api/agent/knowledge/3/documents", 1000)));
        ledger.reserveKnowledgeSource(8, 1000, 0, 5000, 1000);
        signIn(7);
        clock.addAndGet(24 * 60 * MINUTE - 1);
        assertEquals(429, status(quota, upload("/api/files/upload", 1)));
        clock.addAndGet(1);
        assertEquals(200, status(quota, upload("/api/files/upload", 1000)));
    }

    @Test void anUploadThatHidesItsSizeIsRejectedWithoutCharging() throws Exception {
        PublicQuotaInterceptor quota = quota(true);
        signIn(7);
        assertEquals(411, status(quota, upload("/api/files/upload", -1)));
        assertEquals(411, status(quota, upload("/api/files/upload", -1)));
        assertEquals(411, status(quota, upload("/api/files/upload", -1)));
        org.mockito.Mockito.verifyNoInteractions(ledger);
        assertEquals(200, status(quota, upload("/api/files/upload", 1000)));
    }

    @Test void uploadsStopWhenTheServerStoresTooMuchAndResumeOnlyAfterConfirmedRelease() throws Exception {
        PublicQuotaInterceptor quota = quota(true);
        signIn(7);
        Files.createDirectories(storage.resolve("a/b"));
        Files.write(storage.resolve("a/b/big"), new byte[4980]);
        MockHttpServletRequest admitted = upload("/api/files/upload", 10);
        assertEquals(200, status(quota, admitted));
        String id = reservations.keySet().iterator().next();
        ledger.bindResource(id, "file:large");
        quota.afterCompletion(admitted, new MockHttpServletResponse(), new Object(), null);
        clock.addAndGet(30_000);
        assertEquals(507, status(quota, upload("/api/files/upload", 10)));
        assertEquals(200, status(quota, request("POST", "/api/messages")));
        Files.delete(storage.resolve("a/b/big"));
        clock.addAndGet(30_000);
        assertEquals(507, status(quota, upload("/api/files/upload", 10)), "disk changes do not release durable occupancy");
        ledger.releaseConfirmedAbsent(id);
        assertEquals(200, status(quota, upload("/api/files/upload", 10)));
    }

    @Test void theSharedCatalogCannotBeChangedButCanBeRead() throws Exception {
        PublicQuotaInterceptor quota = quota(true);
        signIn(7);
        assertEquals(403, status(quota, upload("/api/companion/assets/model", 10)));
        assertEquals(403, status(quota, request("PUT", "/api/companion/assets/model/rename")));
        assertEquals(403, status(quota, request("DELETE", "/api/companion/assets/motion/wave")));
        assertEquals(200, status(quota, request("GET", "/api/companion/assets/model")));
        assertEquals(200, status(quota, upload("/api/companion/user-assets/model", 10)));
        SecurityContextHolder.clearContext();
        assertEquals(403, status(quota, upload("/api/companion/assets/motion", 10)));
    }

    @Test void knowledgeBasesCanBeClosedToWritesWhileStayingReadable() throws Exception {
        PublicQuotaInterceptor closed = wired(new PublicQuotaInterceptor(true, 1000, 5000, 3, 2, 400, false, List.of(storage), clock::get));
        signIn(7);
        assertEquals(403, status(closed, request("POST", "/api/agent/knowledge")));
        assertEquals(403, status(closed, upload("/api/agent/knowledge/3/documents", 10)));
        assertEquals(403, status(closed, request("DELETE", "/api/agent/knowledge/3")));
        assertEquals(200, status(closed, request("GET", "/api/agent/knowledge")));
        assertEquals(200, status(closed, request("POST", "/api/agent/knowledgeable")));
        assertEquals(200, status(quota(true), request("POST", "/api/agent/knowledge")));
        PublicQuotaInterceptor off = wired(new PublicQuotaInterceptor(false, 1000, 5000, 3, 2, 400, false, List.of(storage), clock::get));
        assertEquals(200, status(off, upload("/api/agent/knowledge/3/documents", 10)));
    }

    @Test void modelRequestsAreLimitedToTwoAtATimeAndFinishedOnesFreeTheirSlot() throws Exception {
        PublicQuotaInterceptor quota = wired(new PublicQuotaInterceptor(true, 1000, 5000, 100, 2, 400, true, List.of(storage), clock::get));
        signIn(7);
        MockHttpServletRequest first = request("POST", "/api/agent/sessions/as_1/chat/stream");
        MockHttpServletRequest second = request("POST", "/api/companion/messages/stream");
        assertEquals(200, status(quota, first));
        assertEquals(200, status(quota, second));
        assertEquals(429, status(quota, request("POST", "/api/companion/inner-voice/3")));
        signIn(8);
        assertEquals(200, status(quota, request("POST", "/api/agent/sessions/as_2/chat")));
        signIn(7);

        // The second dispatch of a streamed answer is not a new request, and its completion frees the slot once.
        first.setDispatcherType(DispatcherType.ASYNC);
        assertEquals(200, status(quota, first));
        quota.afterCompletion(first, new MockHttpServletResponse(), new Object(), null);
        quota.afterCompletion(first, new MockHttpServletResponse(), new Object(), null);
        assertEquals(200, status(quota, request("POST", "/api/agent/chats/5/summarize")));
        assertEquals(429, status(quota, request("POST", "/api/agent/providers/9/test")));

        // A request that never reports completion stops holding its slot.
        clock.addAndGet(15 * MINUTE);
        assertEquals(200, status(quota, request("POST", "/api/companion/model-test/3")));
    }

    @Test void modelRequestsAreCappedPerDayAndOrdinaryRequestsAreNotCounted() throws Exception {
        PublicQuotaInterceptor quota = quota(true);
        signIn(7);
        for (int i = 0; i < 50; i++) {
            assertEquals(200, status(quota, request("POST", "/api/messages")));
            assertEquals(200, status(quota, request("GET", "/api/agent/sessions/as_1/chat/stream")));
            assertEquals(200, status(quota, request("POST", "/api/agent/sessions")));
        }
        for (int i = 0; i < 3; i++) {
            MockHttpServletRequest call = request("POST", "/api/agent/sessions/as_1/runs/r_1/resume/stream");
            assertEquals(200, status(quota, call));
            quota.afterCompletion(call, new MockHttpServletResponse(), new Object(), null);
        }
        assertEquals(429, status(quota, request("POST", "/api/agent/mcp/servers/4/tools/refresh")));
        clock.addAndGet(24 * 60 * MINUTE);
        assertEquals(200, status(quota, request("POST", "/api/agent/chats/5/todo-extract")));
    }

    @Test void restartDoesNotResetUploadOrModelChargesInsideTheUtcDay() throws Exception {
        signIn(7);
        PublicQuotaInterceptor first = quota(true);
        MockHttpServletRequest upload = upload("/api/files/upload", 1000);
        assertEquals(200, status(first, upload));
        first.afterCompletion(upload, new MockHttpServletResponse(), new Object(), null);
        assertEquals(0, occupied, "an unbound completion releases physical admission only");
        assertEquals(429, status(quota(true), upload("/api/files/upload", 1)));
        for (int i = 0; i < 3; i++) {
            PublicQuotaInterceptor restarted = quota(true);
            MockHttpServletRequest model = request("POST", "/api/companion/skills/7/versions/1/trial");
            assertEquals(200, status(restarted, model));
            restarted.afterCompletion(model, new MockHttpServletResponse(), new Object(), null);
        }
        assertEquals(429, status(quota(true), request("POST", "/api/companion/model-test/3")));
        clock.addAndGet(24 * 60 * MINUTE);
        assertEquals(200, status(quota(true), upload("/api/files/upload", 1)));
        assertEquals(200, status(quota(true), request("POST", "/api/companion/model-test/3")));
    }

    @Test void completionRoutesBoundSingleAndMergeReceiptsExactlyOnce() throws Exception {
        signIn(7);
        for (boolean consolidated : new boolean[]{false, true}) {
            PublicQuotaInterceptor quota = quota(true);
            MockHttpServletRequest request = upload(consolidated ? "/api/files/upload/chunk" : "/api/files/upload", 10);
            assertEquals(200, status(quota, request));
            String id = "admission-" + sequence;
            @SuppressWarnings("unchecked")
            java.util.function.Consumer<String> bind = (java.util.function.Consumer<String>) request.getAttribute(com.nexus.chat.service.UploadQuotaReceipt.RESOURCE_ATTRIBUTE);
            assertNotNull(bind);
            bind.accept("file:receipt");
            request.setAttribute(com.nexus.chat.service.UploadQuotaReceipt.ATTRIBUTE,
                    new com.nexus.chat.service.UploadQuotaReceipt.Receipt(10, "file:receipt", consolidated));
            quota.afterCompletion(request, new MockHttpServletResponse(), new Object(), null);
            quota.afterCompletion(request, new MockHttpServletResponse(), new Object(), null);
            if (consolidated) org.mockito.Mockito.verify(ledger).settleVerifiedMerge(id, 10, "file:receipt");
            else org.mockito.Mockito.verify(ledger).settleVerifiedWrite(id, 10, "file:receipt");
            assertEquals("retained", states.get(id));
            assertEquals(10L, reservations.get(id).longValue());
            assertEquals(10L, occupied, "merge consolidates the earlier retained receipt, not just the current request");
            org.mockito.Mockito.verify(ledger, org.mockito.Mockito.never()).markOutcome(org.mockito.ArgumentMatchers.eq(id), org.mockito.ArgumentMatchers.anyBoolean());
        }
    }

    @Test void boundFailureAndHttpSuccessWithoutReceiptRetainReservation() throws Exception {
        signIn(7);
        for (boolean success : new boolean[]{false, true}) {
            PublicQuotaInterceptor quota = quota(true);
            MockHttpServletRequest request = upload("/api/files/upload", 10);
            assertEquals(200, status(quota, request));
            String id = "admission-" + sequence;
            ledger.bindResource(id, "file:uncertain");
            MockHttpServletResponse response = new MockHttpServletResponse();
            response.setStatus(success ? 200 : 500);
            quota.afterCompletion(request, response, new Object(), success ? null : new Exception("interrupted write"));
            assertTrue(reservations.containsKey(id));
            org.mockito.Mockito.verify(ledger).markOutcome(id, success);
        }
        assertEquals(40, occupied);
    }

    @Test void requestsWithoutAnAccountAreLeftForTheHandlerToRefuse() throws Exception {
        PublicQuotaInterceptor quota = quota(true);
        for (int i = 0; i < 10; i++) {
            assertEquals(200, status(quota, upload("/api/files/upload", 900)));
            assertEquals(200, status(quota, request("POST", "/api/companion/messages")));
        }
    }
}
