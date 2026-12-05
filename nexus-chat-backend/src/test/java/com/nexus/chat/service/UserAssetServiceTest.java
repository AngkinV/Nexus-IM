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

    @BeforeEach void setup() {
        assets = newService();
    }
    UserAssetService newService() {
        UserAssetService service = new UserAssetService(new ObjectMapper());
        ReflectionTestUtils.setField(service, "rootDir", directory.resolve("owned").toString());
        ReflectionTestUtils.setField(service, "builtInModelsDir", directory.resolve("builtins").toString());
        ReflectionTestUtils.setField(service, "builtInMotionsConfig", directory.resolve("motions.json").toString());
        ReflectionTestUtils.setField(service, "builtInPortraitsDir", directory.resolve("portraits").toString());
        return service;
    }
    MockMultipartFile motion() {
        return new MockMultipartFile("file", "walk.fbx", "application/octet-stream",
                "Kaydara FBX Binary  \0\032\0".getBytes(java.nio.charset.StandardCharsets.US_ASCII));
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
        assertThrows(ResponseStatusException.class, () -> assets.file(8L, "portrait", id));
        assertEquals(1, assets.listOwnPortraits(7L).size());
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

    @Test void builtInPortraitsAreListedOnlyWhenDeployedAndBindableOnlyInTheirOwnForm() throws Exception {
        Path portraits = directory.resolve("portraits");
        Files.createDirectories(portraits);
        Files.writeString(portraits.resolve("portrait-1.svg"), "<svg xmlns=\"http://www.w3.org/2000/svg\"/>");
        Files.writeString(portraits.resolve("notes.txt"), "not a portrait");
        assets = newService();

        assertEquals(java.util.List.of("portrait-1.svg"), assets.builtInPortraitNames());
        var listed = assets.listPortraits(7L);
        assertEquals(1, listed.size());
        assertEquals("/portraits/portrait-1.svg", listed.get(0).get("fileUrl"));
        assertEquals(false, listed.get(0).get("owned"));

        assertEquals("/portraits/portrait-1.svg", assets.resolvePortraitUrl(7L, "portrait-1.svg"));
        assertEquals("/portraits/portrait-1.svg", assets.resolvePortraitUrl(7L, "/portraits/portrait-1.svg"));
        // Clearing is a choice, not a failure.
        assertNull(assets.resolvePortraitUrl(7L, ""));
        assertNull(assets.resolvePortraitUrl(7L, null));
        // Anything else is refused rather than stored: traversal, a remote URL, a file that is not there.
        for (String refused : new String[]{"/portraits/../secret.svg", "/portraits/missing.svg",
                "https://example.invalid/a.png", "/portraits/notes.txt", "/portraits/a%2Fb.svg"}) {
            var failure = assertThrows(ResponseStatusException.class, () -> assets.resolvePortraitUrl(7L, refused));
            assertEquals(400, failure.getStatusCode().value());
            assertEquals(UserAssetService.PORTRAIT_NOT_FOUND, failure.getReason());
        }
    }

    @Test void aPortraitOfTheOwnLibraryIsBindableOnlyForTheAccountThatHoldsIt() throws Exception {
        String id = (String) assets.upload(7L, "portrait", portrait("face.png", png())).get("id");
        String url = UserAssetService.PORTRAIT_URL_PREFIX + id;
        assertEquals(url, assets.resolvePortraitUrl(7L, url));
        var failure = assertThrows(ResponseStatusException.class, () -> assets.resolvePortraitUrl(8L, url));
        assertEquals(UserAssetService.PORTRAIT_NOT_FOUND, failure.getReason());
        // The id of a model or motion is not a portrait, whatever the prefix is edited into.
        var other = assertThrows(ResponseStatusException.class,
                () -> assets.resolvePortraitUrl(7L, UserAssetService.MODEL_URL_PREFIX + id));
        assertEquals(UserAssetService.PORTRAIT_NOT_FOUND, other.getReason());
    }
}
