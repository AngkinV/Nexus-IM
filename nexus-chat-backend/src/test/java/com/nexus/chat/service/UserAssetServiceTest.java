package com.nexus.chat.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.server.ResponseStatusException;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** Real filesystem persistence and owner separation; does not touch the user's library. */
class UserAssetServiceTest {
    @TempDir Path directory;
    UserAssetService assets;
    record Lease(long owner, String target, String temporary) {}
    final Map<String, Lease> journals = new java.util.LinkedHashMap<>();
    final java.util.Set<String> verified = new java.util.HashSet<>();

    @BeforeEach void setup() {
        assets = newService();
    }
    UserAssetService newService() {
        return configure(new UserAssetService(new ObjectMapper()));
    }
    UserAssetService configure(UserAssetService service) {
        UserAssetLifecycle lifecycle = org.mockito.Mockito.mock(UserAssetLifecycle.class);
        // Synthetic durable owner journal shared by recreated service mocks. Quota SQL
        // itself is exercised through real UserAssetLifecycle methods in its own test.
        org.mockito.Mockito.doAnswer(call -> {
            long owner = call.getArgument(0);
            String operation = call.getArgument(1), target = call.getArgument(2), temporary = call.getArgument(3);
            if (journals.putIfAbsent(operation, new Lease(owner, target, temporary)) != null)
                throw new IllegalStateException("Duplicate synthetic operation");
            return null;
        }).when(lifecycle).begin(org.mockito.ArgumentMatchers.anyLong(), org.mockito.ArgumentMatchers.anyString(),
                org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyString(),
                org.mockito.ArgumentMatchers.anyLong(), org.mockito.ArgumentMatchers.anyLong(),
                org.mockito.ArgumentMatchers.anyLong(), org.mockito.ArgumentMatchers.anyLong());
        org.mockito.Mockito.doAnswer(call -> {
            long owner = call.getArgument(0), expected = call.getArgument(2);
            String operation = call.getArgument(1);
            Lease lease = journals.get(operation);
            if (lease == null || lease.owner() != owner) throw new IllegalStateException("Missing owner journal");
            long actual = 0;
            try (var paths = Files.walk(directory.resolve("owned").resolve(Long.toString(owner)))) {
                for (Path path : paths.toList()) if (Files.isRegularFile(path)) actual = Math.addExact(actual, Files.size(path));
            }
            if (actual != expected) throw new IllegalStateException("Unknown synthetic physical receipt");
            verified.add(operation);
            return null;
        }).when(lifecycle).complete(org.mockito.ArgumentMatchers.anyLong(), org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyLong());
        org.mockito.Mockito.when(lifecycle.pending(org.mockito.ArgumentMatchers.anyLong())).thenAnswer(call -> {
            long owner = call.getArgument(0);
            return journals.entrySet().stream().filter(e -> e.getValue().owner() == owner && !verified.contains(e.getKey()))
                    .limit(100).map(e -> Map.<String, Object>of("operation_id", e.getKey(), "target_relative", e.getValue().target(), "temp_relative", e.getValue().temporary())).toList();
        });
        org.mockito.Mockito.when(lifecycle.motionTarget(org.mockito.ArgumentMatchers.anyLong(), org.mockito.ArgumentMatchers.anyString()))
                .thenAnswer(call -> {
                    long owner = call.getArgument(0); String id = call.getArgument(1);
                    String target = id + ".fbx";
                    if (id == null || !id.matches("[a-f0-9\\-]{36}") || journals.values().stream().noneMatch(l -> l.owner() == owner && l.target().equals(target)))
                        throw new ResponseStatusException(org.springframework.http.HttpStatus.NOT_FOUND, "Asset not found");
                    return target;
                });
        ReflectionTestUtils.setField(service, "lifecycle", lifecycle);
        ReflectionTestUtils.setField(service, "storageBaseline", new PublicStorageBaseline(java.util.List.of(directory.resolve("owned"))));
        ReflectionTestUtils.setField(service, "rootDir", directory.resolve("owned").toString());
        ReflectionTestUtils.setField(service, "builtInModelsDir", directory.resolve("builtins").toString());
        ReflectionTestUtils.setField(service, "builtInMotionsConfig", directory.resolve("motions.json").toString());
        return service;
    }
    MockMultipartFile motion() {
        return new MockMultipartFile("file", "walk.fbx", "application/octet-stream",
                "Kaydara FBX Binary  \0\032\0".getBytes(java.nio.charset.StandardCharsets.US_ASCII));
    }
    @Test void newServiceUploadUsesDedicatedAdmissionWithFileAndManifestBytes() throws Exception {
        UserAssetService fresh = newService();
        ReflectionTestUtils.setField(fresh, "quotaEnabled", true);
        PublicStorageBaseline baseline = org.mockito.Mockito.mock(PublicStorageBaseline.class);
        org.mockito.Mockito.when(baseline.measure()).thenReturn(73L);
        ReflectionTestUtils.setField(fresh, "storageBaseline", baseline);
        UserAssetLifecycle lifecycle = (UserAssetLifecycle) ReflectionTestUtils.getField(fresh, "lifecycle");
        Map<String, Object> uploaded = fresh.upload(7L, "motion", motion());
        String id = (String) uploaded.get("id");
        Path owner = directory.resolve("owned/7");
        long manifestBytes = Files.size(owner.resolve("library.json"));
        org.mockito.Mockito.verify(lifecycle).begin(org.mockito.ArgumentMatchers.eq(7L),
                org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.eq(id + ".fbx"),
                org.mockito.ArgumentMatchers.matches("\\.library-[a-f0-9-]{36}\\.json"),
                org.mockito.ArgumentMatchers.eq(0L), org.mockito.ArgumentMatchers.eq(motion().getSize() + manifestBytes),
                org.mockito.ArgumentMatchers.eq(motion().getSize()), org.mockito.ArgumentMatchers.eq(73L));
        org.mockito.Mockito.verify(baseline).measure();
        org.mockito.Mockito.verify(lifecycle).complete(org.mockito.ArgumentMatchers.eq(7L),
                org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.eq(motion().getSize() + manifestBytes));
        assertArrayEquals(motion().getBytes(), Files.readAllBytes(fresh.file(7L, "motion", id)));
    }

    @Test void ownedBytesAndRecordPersistAcrossServiceRecreation() throws Exception {
        Map<String, Object> uploaded = assets.upload(7L, "motion", motion());
        String id = (String) uploaded.get("id");
        UserAssetService restarted = newService();
        assertArrayEquals(motion().getBytes(), Files.readAllBytes(restarted.file(7L, "motion", id)));
        assertEquals(1, ((java.util.List<?>) restarted.listMotions(7L).get("motions")).size());
        assertEquals(0, ((java.util.List<?>) restarted.listMotions(8L).get("motions")).size());
        assertThrows(ResponseStatusException.class, () -> restarted.file(8L, "motion", id));
    }
    @Test void renameChangesLabelNotStableFileBinding() throws Exception {
        Map<String, Object> original = assets.upload(7L, "motion", motion());
        Map<String, Object> renamed = assets.rename(7L, "motion", (String) original.get("id"), "New display name");
        assertEquals(original.get("fileUrl"), renamed.get("fileUrl"));
        assertEquals("New display name", renamed.get("fileName"));
        assertThrows(ResponseStatusException.class, () -> assets.rename(8L, "motion", (String) original.get("id"), "stolen"));
    }
    @Test void deleteOnlyAffectsTheOwnersMotion() throws Exception {
        Map<String, Object> uploaded = assets.upload(7L, "motion", motion());
        String id = (String) uploaded.get("id");
        assertThrows(ResponseStatusException.class, () -> assets.deleteMotion(8L, id));
        assertTrue(Files.exists(assets.file(7L, "motion", id)));
        assets.deleteMotion(7L, id);
        assertThrows(ResponseStatusException.class, () -> assets.file(7L, "motion", id));
    }
    @Test void filenamesCannotEscapeTheUserDirectory() {
        MockMultipartFile malicious = new MockMultipartFile("file", "../other.fbx", "application/octet-stream", new byte[]{1});
        assertThrows(ResponseStatusException.class, () -> assets.upload(7L, "motion", malicious));
        assertThrows(ResponseStatusException.class, () -> assets.upload(7L, "unknown", motion()));
        assertThrows(ResponseStatusException.class, () -> assets.upload(7L, "model", motion()));
    }
    @Test void failedPhysicalDeleteKeepsManifestTargetAndCanRetryAfterRestart() throws Exception {
        String id = (String) assets.upload(7L, "motion", motion()).get("id");
        Path target = assets.file(7L, "motion", id);
        UserAssetService failing = configure(new UserAssetService(new ObjectMapper()) {
            @Override protected void deleteAsset(Path path) throws java.io.IOException {
                throw new java.io.IOException("synthetic deletion failure");
            }
        });
        assertThrows(java.io.IOException.class, () -> failing.deleteMotion(7L, id));
        assertTrue(Files.exists(target));
        assertTrue(Files.readString(target.getParent().resolve("library.json")).contains(id));
        newService().deleteMotion(7L, id);
        assertTrue(Files.notExists(target));
    }
    @Test void durableAdmissionFailurePreventsAssetAndManifestByteWrites() throws Exception {
        UserAssetLifecycle lifecycle = (UserAssetLifecycle) ReflectionTestUtils.getField(assets, "lifecycle");
        org.mockito.Mockito.doThrow(new IllegalStateException("synthetic admission rejection")).when(lifecycle)
                .begin(org.mockito.ArgumentMatchers.anyLong(), org.mockito.ArgumentMatchers.anyString(),
                        org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyString(),
                        org.mockito.ArgumentMatchers.anyLong(), org.mockito.ArgumentMatchers.anyLong(),
                        org.mockito.ArgumentMatchers.anyLong(), org.mockito.ArgumentMatchers.anyLong());
        assertThrows(IllegalStateException.class, () -> assets.upload(7L, "motion", motion()));
        try (var paths = Files.list(directory.resolve("owned/7"))) {
            assertEquals(java.util.List.of(".owner.lock"), paths.map(p -> p.getFileName().toString()).toList());
        }
    }
    @Test void settlementFailureDoesNotDeleteManifestReferencedUpload() throws Exception {
        UserAssetLifecycle lifecycle = (UserAssetLifecycle) ReflectionTestUtils.getField(assets, "lifecycle");
        org.mockito.Mockito.doThrow(new IllegalStateException("synthetic uncertain settlement")).when(lifecycle)
                .complete(org.mockito.ArgumentMatchers.anyLong(), org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyLong());
        assertThrows(IllegalStateException.class, () -> assets.upload(7L, "motion", motion()));
        var entries = new ObjectMapper().readTree(directory.resolve("owned/7/library.json").toFile());
        assertEquals(1, entries.size());
        String stored = entries.get(0).path("storedName").asText();
        assertArrayEquals(motion().getBytes(), Files.readAllBytes(directory.resolve("owned/7").resolve(stored)));
    }
    @Test void incomingStreamCannotWriteBeyondItsAdmittedSize() throws Exception {
        MockMultipartFile lying = new MockMultipartFile("file", "walk.fbx", "application/octet-stream", motion().getBytes()) {
            @Override public long getSize() { return 2; }
        };
        assertThrows(java.io.IOException.class, () -> assets.upload(7L, "motion", lying));
        assertTrue(Files.notExists(directory.resolve("owned/7/library.json")));
        try (var paths = Files.list(directory.resolve("owned/7"))) {
            for (Path path : paths.toList()) assertEquals(0, Files.size(path));
        }
    }

    @Test void deletionSettlementFailureCanRetryUsingOwnerJournalAfterManifestRemoval() throws Exception {
        String id = (String) assets.upload(7L, "motion", motion()).get("id");
        Path target = assets.file(7L, "motion", id);
        UserAssetLifecycle lifecycle = (UserAssetLifecycle) ReflectionTestUtils.getField(assets, "lifecycle");
        org.mockito.Mockito.doThrow(new IllegalStateException("synthetic settlement failure")).when(lifecycle)
                .complete(org.mockito.ArgumentMatchers.anyLong(), org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyLong());
        assertThrows(IllegalStateException.class, () -> assets.deleteMotion(7L, id));
        assertTrue(Files.notExists(target));
        assertEquals(0, new ObjectMapper().readTree(target.getParent().resolve("library.json").toFile()).size());
        UserAssetService restarted = newService();
        UserAssetLifecycle recovery = (UserAssetLifecycle) ReflectionTestUtils.getField(restarted, "lifecycle");
        assertTrue(journals.values().stream().anyMatch(lease -> lease.owner() == 7L && lease.target().equals(id + ".fbx")));
        assertThrows(ResponseStatusException.class, () -> recovery.motionTarget(8L, id));
        restarted.deleteMotion(7L, id);
        assertTrue(Files.notExists(target));
    }

    @Test void pendingRecoveryPreservesManifestReferencedAssetsAndOnlyDeletesMappedTemporary() throws Exception {
        String id = (String) assets.upload(7L, "motion", motion()).get("id");
        Path target = assets.file(7L, "motion", id);
        Path temporary = target.getParent().resolve(".library-old.json");
        Files.writeString(temporary, "synthetic abandoned replacement");
        Path unrelated = target.getParent().resolve("unmapped.fbx");
        Files.writeString(unrelated, "must not be scan-deleted");
        UserAssetLifecycle lifecycle = (UserAssetLifecycle) ReflectionTestUtils.getField(assets, "lifecycle");
        journals.put("old", new Lease(7L, target.getFileName().toString(), temporary.getFileName().toString()));
        assets.rename(7L, "motion", id, "Recovered label");
        assertTrue(Files.exists(target));
        assertTrue(Files.exists(unrelated));
        assertTrue(Files.notExists(temporary));
        org.mockito.Mockito.verify(lifecycle, org.mockito.Mockito.never()).complete(7L, "old", 0L);
    }

    @Test void legacySharedUploadsAreNotAssignedToAnAccount() throws Exception {
        Files.writeString(directory.resolve("motions.json"), "{\"motions\":[{\"key\":\"walk\",\"file\":\"walk.fbx\"},{\"key\":\"old-upload\",\"file\":\"old.fbx\",\"uploaded\":true}]}");
        var motions = (java.util.List<?>) assets.listMotions(7L).get("motions");
        assertEquals(1, motions.size());
        assertEquals("walk", ((Map<?, ?>) motions.get(0)).get("key"));
    }

    MockMultipartFile portrait(String name, byte[] bytes) {
        return new MockMultipartFile("file", name, "application/octet-stream", bytes);
    }
    static byte[] png() {
        // A decodable picture, not just a file signature: the upload round trip
        // must preserve bytes that an image reader can actually display.
        try (var output = new java.io.ByteArrayOutputStream()) {
            var picture = new java.awt.image.BufferedImage(2, 2, java.awt.image.BufferedImage.TYPE_INT_ARGB);
            picture.setRGB(0, 0, 0xFF668899);
            if (!javax.imageio.ImageIO.write(picture, "png", output)) throw new IllegalStateException("PNG writer unavailable");
            return output.toByteArray();
        } catch (java.io.IOException error) {
            throw new IllegalStateException("Could not create the isolated portrait fixture", error);
        }
    }

    @Test void anUploadedPortraitIsOwnedByItsAccountAndServedAsAnImage() throws Exception {
        Map<String, Object> uploaded = assets.upload(7L, "portrait", portrait("face.png", png()));
        String id = (String) uploaded.get("id"), url = (String) uploaded.get("fileUrl");
        assertEquals("/api/companion/user-assets/file/portrait/" + id, url);
        assertArrayEquals(png(), Files.readAllBytes(assets.file(7L, "portrait", id)));
        assertEquals("image/png", assets.portraitContentType(assets.file(7L, "portrait", id)));
        assertNotNull(javax.imageio.ImageIO.read(assets.file(7L, "portrait", id).toFile()));
        // Another account neither sees it nor can read its bytes.
        assertEquals(0, assets.listOwnPortraits(8L).size());
        assertEquals(0, assets.listPortraits(8L).size());
        assertThrows(ResponseStatusException.class, () -> assets.file(8L, "portrait", id));
        assertEquals(1, assets.listOwnPortraits(7L).size());
        assertEquals(assets.listOwnPortraits(7L), assets.listPortraits(7L));
        assertEquals(true, assets.listPortraits(7L).get(0).get("owned"));
    }

    @Test void onlyRealPicturesWithAnAcceptedExtensionBecomePortraits() {
        // SVG is a scriptable document; a renamed markup or script file is not a picture.
        assertThrows(ResponseStatusException.class,
                () -> assets.upload(7L, "portrait", portrait("face.svg", "<svg xmlns=\"http://www.w3.org/2000/svg\"/>".getBytes())));
        assertThrows(ResponseStatusException.class,
                () -> assets.upload(7L, "portrait", portrait("face.png", "<script>alert(1)</script>".getBytes())));
        assertThrows(ResponseStatusException.class,
                () -> assets.upload(7L, "portrait", portrait("face.png", new byte[0])));
        assertThrows(ResponseStatusException.class,
                () -> assets.upload(7L, "portrait", portrait("../escape.png", png())));
        // An oversized picture is refused before anything is written.
        assertThrows(ResponseStatusException.class,
                () -> assets.upload(7L, "portrait", portrait("big.png", new byte[8 * 1024 * 1024 + 1])));
    }

    @Test void aPortraitCanBeDeletedByItsOwnerOnly() throws Exception {
        String id = (String) assets.upload(7L, "portrait", portrait("face.png", png())).get("id");
        assertThrows(ResponseStatusException.class, () -> assets.deletePortrait(8L, id));
        assertTrue(Files.exists(assets.file(7L, "portrait", id)));
        assets.deletePortrait(7L, id);
        assertThrows(ResponseStatusException.class, () -> assets.file(7L, "portrait", id));
    }

    @Test void legacyPortraitFilesAreNeitherListedNorBindableEvenWhenPresent() throws Exception {
        Path portraits = directory.resolve("portraits");
        Files.createDirectories(portraits);
        Files.writeString(portraits.resolve("portrait-1.svg"), "<svg xmlns=\"http://www.w3.org/2000/svg\"/>");
        Files.writeString(portraits.resolve("portrait-2.svg"), "<svg xmlns=\"http://www.w3.org/2000/svg\"/>");
        Files.writeString(portraits.resolve("portrait-3.svg"), "<svg xmlns=\"http://www.w3.org/2000/svg\"/>");
        Files.write(portraits.resolve("face.png"), png());
        Files.writeString(portraits.resolve("notes.txt"), "not a portrait");
        assets = newService();

        assertTrue(assets.listPortraits(7L).isEmpty());
        assertTrue(assets.listPortraits(8L).isEmpty());
        // Clearing is a choice, not a failure.
        assertNull(assets.resolvePortraitUrl(7L, ""));
        assertNull(assets.resolvePortraitUrl(7L, null));
        // Anything else is refused rather than stored: traversal, a remote URL, a file that is not there.
        for (String refused : new String[]{"portrait-1.svg", "/portraits/portrait-1.svg",
                "/portraits/portrait-2.svg", "/portraits/portrait-3.svg", "/portraits/face.png",
                "/portraits/../secret.svg", "/portraits/missing.svg", "https://example.invalid/a.png",
                "/portraits/notes.txt", "/portraits/a%2Fb.svg"}) {
            var failure = assertThrows(ResponseStatusException.class, () -> assets.resolvePortraitUrl(7L, refused));
            assertEquals(400, failure.getStatusCode().value());
            assertEquals(UserAssetService.PORTRAIT_NOT_FOUND, failure.getReason());
        }
    }

    @Test void aPortraitOfTheOwnLibraryIsBindableOnlyForTheAccountThatHoldsIt() throws Exception {
        String id = (String) assets.upload(7L, "portrait", portrait("face.png", png())).get("id");
        String url = UserAssetService.PORTRAIT_URL_PREFIX + id;
        assertEquals(url, assets.resolvePortraitUrl(7L, url));
        assertEquals(url, assets.resolvePortraitUrl(7L, "  " + url + "  "));
        var failure = assertThrows(ResponseStatusException.class, () -> assets.resolvePortraitUrl(8L, url));
        assertEquals(400, failure.getStatusCode().value());
        assertEquals(UserAssetService.PORTRAIT_NOT_FOUND, failure.getReason());
        // The id of a model or motion is not a portrait, whatever the prefix is edited into.
        var other = assertThrows(ResponseStatusException.class,
                () -> assets.resolvePortraitUrl(7L, UserAssetService.MODEL_URL_PREFIX + id));
        assertEquals(UserAssetService.PORTRAIT_NOT_FOUND, other.getReason());
        String motionId = (String) assets.upload(7L, "motion", motion()).get("id");
        assertThrows(ResponseStatusException.class,
                () -> assets.resolvePortraitUrl(7L, UserAssetService.PORTRAIT_URL_PREFIX + motionId));
        for (String refused : new String[]{id, url + "/../other", url + "?download=1", url + "%2Fother",
                UserAssetService.PORTRAIT_URL_PREFIX + "not-an-id"}) {
            var refusal = assertThrows(ResponseStatusException.class, () -> assets.resolvePortraitUrl(7L, refused));
            assertEquals(400, refusal.getStatusCode().value());
            assertEquals(UserAssetService.PORTRAIT_NOT_FOUND, refusal.getReason());
        }
    }

    @Test void aMissingUploadedFileIsNeitherListedNorBindable() throws Exception {
        var present = assets.upload(7L, "portrait", portrait("present.png", png()));
        var missing = assets.upload(7L, "portrait", portrait("missing.png", png()));
        Files.delete(assets.file(7L, "portrait", (String) missing.get("id")));

        // The upload holds a Long size; a manifest read parses small JSON
        // numbers as Integer. Compare the complete serialized payload, including
        // ids, metadata and size, at the actual JSON transport boundary.
        var mapper = new ObjectMapper();
        assertEquals(mapper.readTree(mapper.writeValueAsString(java.util.List.of(present))),
                mapper.readTree(mapper.writeValueAsString(assets.listPortraits(7L))));
        var refusal = assertThrows(ResponseStatusException.class,
                () -> assets.resolvePortraitUrl(7L, (String) missing.get("fileUrl")));
        assertEquals(400, refusal.getStatusCode().value());
        assertEquals(UserAssetService.PORTRAIT_NOT_FOUND, refusal.getReason());
        assertArrayEquals(png(), Files.readAllBytes(assets.file(7L, "portrait", (String) present.get("id"))));
    }

    @Test void aSymlinkPortraitCannotExposeAFileOutsideTheAccountLibrary() throws Exception {
        var uploaded = assets.upload(7L, "portrait", portrait("face.png", png()));
        Path path = assets.file(7L, "portrait", (String) uploaded.get("id"));
        Path outside = directory.resolve("outside.png");
        Files.write(outside, png());
        Files.delete(path);
        Files.createSymbolicLink(path, outside);

        assertTrue(assets.listPortraits(7L).isEmpty());
        var refusal = assertThrows(ResponseStatusException.class,
                () -> assets.resolvePortraitUrl(7L, (String) uploaded.get("fileUrl")));
        assertEquals(400, refusal.getStatusCode().value());
        assertEquals(UserAssetService.PORTRAIT_NOT_FOUND, refusal.getReason());
        assertArrayEquals(png(), Files.readAllBytes(outside));
    }
}
