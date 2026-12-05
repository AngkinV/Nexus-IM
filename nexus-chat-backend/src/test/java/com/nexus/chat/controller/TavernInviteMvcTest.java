package com.nexus.chat.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.nexus.chat.dto.CompanionRoleDTO;
import com.nexus.chat.exception.GlobalExceptionHandler;
import com.nexus.chat.model.*;
import com.nexus.chat.repository.*;
import com.nexus.chat.service.*;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.context.support.StaticMessageSource;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.SimpleTransactionStatus;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.hasSize;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/**
 * The HTTP contract of inviting a guest and of the two model lists, through the
 * real controllers, services and catalogue in a standalone MockMvc.
 *
 * No application context: repositories, the model and the transaction manager
 * are mocks, and the models directory is a JUnit temp directory. Security
 * filters are not part of a standalone setup, so only the controllers' own
 * {@code CurrentUser} check is exercised here.
 */
class TavernInviteMvcTest {
    private static final Long USER = 7L;
    private static final Long ROLE = 41L;
    private static final String INVITE = "/api/tavern/roles/invite";
    private static final String INVITE_MODELS = "/api/tavern/roles/models";
    private static final String SETTINGS_MODELS = "/api/companion/assets/models";
    private static final String PORTRAITS = "/api/companion/user-assets/portraits";
    private static final byte[] PORTRAIT_BYTES = java.util.Base64.getDecoder().decode(
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=");

    @TempDir
    Path modelsDir;

    @TempDir
    Path outsideDir;

    @TempDir
    Path libraryDir;

    private final TavernSessionRepository sessions = mock(TavernSessionRepository.class);
    private final CompanionRoleRepository roles = mock(CompanionRoleRepository.class);
    private final CompanionMessageRepository messages = mock(CompanionMessageRepository.class);
    private final CompanionConversationRepository conversations = mock(CompanionConversationRepository.class);
    private final CompanionStatusRepository statuses = mock(CompanionStatusRepository.class);
    private final CompanionModelResolver resolver = mock(CompanionModelResolver.class);
    private final CompanionModelService model = mock(CompanionModelService.class);
    private final PlatformTransactionManager transactionManager = mock(PlatformTransactionManager.class);
    private final CompanionConversationGuard guard = new CompanionConversationGuard();
    private final CompanionModelAssetCatalog catalog = new CompanionModelAssetCatalog();
    private final ObjectMapper json = new ObjectMapper().findAndRegisterModules();
    /** The real per-account library, on its own temporary directory. */
    private final UserAssetService library = new UserAssetService(new ObjectMapper());
    private TavernSessionService sessionService;
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(USER, null, List.of()));
        ReflectionTestUtils.setField(catalog, "modelsDir", modelsDir.toString());
        ReflectionTestUtils.setField(library, "rootDir", libraryDir.toString());
        ReflectionTestUtils.setField(library, "builtInModelsDir", modelsDir.toString());
        ReflectionTestUtils.setField(library, "builtInModelNames", "");
        ReflectionTestUtils.setField(library, "builtInMotionsConfig", outsideDir.resolve("motions.json").toString());
        configureOwnerJournal();
        when(transactionManager.getTransaction(any(TransactionDefinition.class)))
                .thenAnswer(invocation -> new SimpleTransactionStatus());
        // No usable channel: every invite here uses the built-in persona, so no model request exists to make.
        when(resolver.resolveForUser(USER)).thenReturn(new CompanionModelResolver.Resolved(null, null, true));
        when(roles.save(any(CompanionRole.class))).thenAnswer(invocation -> {
            CompanionRole saved = invocation.getArgument(0);
            saved.setId(ROLE);
            return saved;
        });
        CompanionService companionService = new CompanionService(roles, mock(CompanionGrowthRepository.class),
                mock(CompanionMemoryRepository.class), conversations, messages,
                mock(CompanionModelBindingRepository.class), mock(ModelCredentialRepository.class), statuses,
                new CompanionFallbackService(), model, mock(CompanionCryptoService.class), sessions, resolver, catalog,
                mock(UserAssetService.class));
        sessionService = new TavernSessionService(sessions, roles, messages, mock(CompanionMemoryRepository.class),
                resolver, model, new CompanionFallbackService(), conversations, statuses, transactionManager,
                guard, catalog, library);
        mvc = MockMvcBuilders.standaloneSetup(
                        new TavernSessionController(sessionService, companionService, catalog),
                        new CompanionAssetController(new ObjectMapper(), catalog, roles, transactionManager),
                        new UserAssetController(library),
                        new CompanionController(companionService, guard))
                .setControllerAdvice(new GlobalExceptionHandler(new StaticMessageSource()))
                .build();
    }

    /** Owner-scoped synthetic journal, not a no-op lifecycle or a SQL quota test. */
    private void configureOwnerJournal() {
        record Lease(long owner, String target, String temporary) {}
        Map<String, Lease> journal = new LinkedHashMap<>();
        java.util.Set<String> completed = new java.util.HashSet<>();
        UserAssetLifecycle lifecycle = mock(UserAssetLifecycle.class);
        doAnswer(call -> {
            long owner = call.getArgument(0);
            String operation = call.getArgument(1), target = call.getArgument(2), temporary = call.getArgument(3);
            if (journal.putIfAbsent(operation, new Lease(owner, target, temporary)) != null)
                throw new IllegalStateException("Duplicate owner operation");
            return null;
        }).when(lifecycle).begin(anyLong(), anyString(), anyString(), anyString(), anyLong(), anyLong(), anyLong(), anyLong());
        when(lifecycle.pending(anyLong())).thenAnswer(call -> {
            long owner = call.getArgument(0);
            return journal.entrySet().stream()
                    .filter(e -> e.getValue().owner() == owner && !completed.contains(e.getKey()))
                    .limit(100).map(e -> Map.<String, Object>of("operation_id", e.getKey(),
                            "target_relative", e.getValue().target(), "temp_relative", e.getValue().temporary())).toList();
        });
        doAnswer(call -> {
            long owner = call.getArgument(0), expected = call.getArgument(2);
            String operation = call.getArgument(1);
            Lease lease = journal.get(operation);
            if (lease == null || lease.owner() != owner) throw new IllegalStateException("Missing owner journal");
            Path directory = libraryDir.resolve(Long.toString(owner));
            long measured = 0;
            try (var paths = Files.walk(directory)) {
                for (Path path : paths.toList()) {
                    if (Files.isSymbolicLink(path)) throw new IllegalStateException("Unsafe receipt");
                    if (Files.isRegularFile(path)) measured = Math.addExact(measured, Files.size(path));
                }
            }
            if (measured != expected || !Files.notExists(directory.resolve(lease.temporary())))
                throw new IllegalStateException("Unknown physical receipt");
            if (!Files.isRegularFile(directory.resolve(lease.target())))
                throw new IllegalStateException("Missing imported model");
            completed.add(operation);
            return null;
        }).when(lifecycle).complete(anyLong(), anyString(), anyLong());
        ReflectionTestUtils.setField(library, "lifecycle", lifecycle);
        ReflectionTestUtils.setField(library, "storageBaseline", new PublicStorageBaseline(List.of(libraryDir)));
    }

    @AfterEach
    void clearContext() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void portraitListAndBytesBelongOnlyToTheAuthenticatedAccountAndExcludeMissingFiles() throws Exception {
        var own = library.upload(USER, "portrait", new org.springframework.mock.web.MockMultipartFile(
                "file", "own.png", "image/png", PORTRAIT_BYTES));
        var foreign = library.upload(8L, "portrait", new org.springframework.mock.web.MockMultipartFile(
                "file", "foreign.png", "image/png", PORTRAIT_BYTES));
        var missing = library.upload(USER, "portrait", new org.springframework.mock.web.MockMultipartFile(
                "file", "missing.png", "image/png", PORTRAIT_BYTES));
        Files.delete(library.file(USER, "portrait", (String) missing.get("id")));

        mvc.perform(get(PORTRAITS).param("userId", "8")).andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(1)))
                .andExpect(jsonPath("$[0].fileUrl").value(own.get("fileUrl")))
                .andExpect(jsonPath("$[0].owned").value(true));
        mvc.perform(get((String) own.get("fileUrl"))).andExpect(status().isOk())
                .andExpect(content().contentType(MediaType.IMAGE_PNG))
                .andExpect(header().string("Cache-Control", "private, no-store"))
                .andExpect(header().string("X-Content-Type-Options", "nosniff"))
                .andExpect(content().bytes(PORTRAIT_BYTES));
        mvc.perform(get((String) foreign.get("fileUrl"))).andExpect(status().isNotFound());
        mvc.perform(get((String) missing.get("fileUrl"))).andExpect(status().isNotFound());
        SecurityContextHolder.clearContext();
        mvc.perform(get(PORTRAITS)).andExpect(status().isUnauthorized());
        mvc.perform(get((String) own.get("fileUrl"))).andExpect(status().isUnauthorized());
        verifyNoInteractions(resolver, model, roles, transactionManager);
    }

    @Test
    void anInvitationWithoutAModelStoresOnlyTheChosenPrivateUpload() throws Exception {
        var own = library.upload(USER, "portrait", new org.springframework.mock.web.MockMultipartFile(
                "file", "own.png", "image/png", PORTRAIT_BYTES));
        mvc.perform(invite(Map.of("modelUrl", TavernSessionService.NO_MODEL, "portraitUrl", own.get("fileUrl"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.portraitUrl").value(own.get("fileUrl")))
                .andExpect(jsonPath("$.modelUrl").doesNotExist())
                .andExpect(jsonPath("$.modelType").doesNotExist());
        verifyNoInteractions(model);
    }

    @ParameterizedTest
    @ValueSource(strings = {"/portraits/portrait-1.svg", "portrait-2.svg", "/portraits/portrait-3.svg",
            "https://external.invalid/face.png", "/api/companion/user-assets/file/portrait/not-an-id",
            "/api/companion/user-assets/file/portrait/00000000-0000-0000-0000-000000000001/../other"})
    void aLegacyOrInvalidPortraitFailsBeforeAnyModelCallOrDatabaseWrite(String portrait) throws Exception {
        mvc.perform(invite(Map.of("modelUrl", TavernSessionService.NO_MODEL, "portraitUrl", portrait)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(UserAssetService.PORTRAIT_NOT_FOUND));
        verifyNoInteractions(resolver, model, roles, transactionManager);
    }

    @Test
    void anInvitationCannotBindAnotherAccountsUploadedPortrait() throws Exception {
        var foreign = library.upload(8L, "portrait", new org.springframework.mock.web.MockMultipartFile(
                "file", "foreign.png", "image/png", PORTRAIT_BYTES));
        mvc.perform(invite(Map.of("modelUrl", TavernSessionService.NO_MODEL, "portraitUrl", foreign.get("fileUrl"))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(UserAssetService.PORTRAIT_NOT_FOUND));
        verifyNoInteractions(resolver, model, roles, transactionManager);
    }

    @Test
    void invitingAndListingRequireTheAuthenticatedUser() throws Exception {
        vrm("a.vrm");
        SecurityContextHolder.clearContext();

        mvc.perform(invite(Map.of("modelUrl", "/models/a.vrm")).param("userId", USER.toString()))
                .andExpect(status().isUnauthorized());
        mvc.perform(get(INVITE_MODELS).param("userId", USER.toString()))
                .andExpect(status().isUnauthorized());

        verifyNoInteractions(resolver, model, roles, transactionManager);
    }

    @Test
    void aClaimedUserIdThatIsNotTheCallerIsForbidden() throws Exception {
        mvc.perform(invite(Map.of()).param("userId", "8")).andExpect(status().isForbidden());

        verifyNoInteractions(resolver, model, roles, transactionManager);
    }

    @Test
    void theInviteListIsTheStageReadySubsetOfTheSettingsList() throws Exception {
        vrm("a.vrm");
        raw("b.glb");
        raw("c.gltf");
        raw("d.fbx");
        raw("broken.vrm");
        raw("notes.txt");
        Path linked = outsideDir.resolve("real.vrm");
        Files.write(linked, glb());
        Files.createSymbolicLink(modelsDir.resolve("link.vrm"), linked);

        mvc.perform(get(INVITE_MODELS))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(1)))
                .andExpect(jsonPath("$[0].fileName").value("a.vrm"))
                .andExpect(jsonPath("$[0].fileUrl").value("/models/a.vrm"))
                .andExpect(jsonPath("$[0].size").value(24))
                .andExpect(jsonPath("$[0].type").value("vrm"))
                .andExpect(jsonPath("$[0].stageReady").doesNotExist());

        mvc.perform(get(SETTINGS_MODELS))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[*].fileUrl").value(contains(
                        "/models/a.vrm", "/models/b.glb", "/models/broken.vrm", "/models/c.gltf", "/models/d.fbx")))
                .andExpect(jsonPath("$[*].type").value(contains("vrm", "gltf", "vrm", "gltf", "fbx")))
                .andExpect(jsonPath("$[0].stageReady").doesNotExist());
    }

    @Test
    void anEmptyDirectoryIsAnEmptyListOnBothEndpoints() throws Exception {
        mvc.perform(get(INVITE_MODELS)).andExpect(status().isOk()).andExpect(content().json("[]"));
        mvc.perform(get(SETTINGS_MODELS)).andExpect(status().isOk()).andExpect(content().json("[]"));
    }

    @ParameterizedTest
    @ValueSource(strings = {INVITE_MODELS, SETTINGS_MODELS})
    void aDirectoryThatCannotBeReadIsA500WithACodeNotAnEmptyList(String url) throws Exception {
        modelsDirectoryIsUnreadable();

        mvc.perform(get(url))
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.status").value(500))
                .andExpect(jsonPath("$.message").value("model_catalog_unavailable"));
    }

    @ParameterizedTest
    @CsvSource({
            "/models/missing.vrm, model_not_found",
            "missing.vrm, model_not_found",
            "/models/link.vrm, model_not_found",
            "/models/A.VRM, model_not_found",
            "/models/b.glb, model_type_unsupported",
            "/models/d.fbx, model_type_unsupported",
            "/models/broken.vrm, model_file_invalid",
            "../outside.vrm, model_url_invalid",
            "/models/../outside.vrm, model_url_invalid",
            "/models/sub/a.vrm, model_url_invalid",
            "/models/%2e%2e%2foutside.vrm, model_url_invalid",
            "/models/sub%2Fa.vrm, model_url_invalid",
            "https://evil.example/models/a.vrm, model_url_invalid",
            "//evil.example/a.vrm, model_url_invalid",
            "file:///etc/passwd, model_url_invalid",
            "\\models\\a.vrm, model_url_invalid",
            "/models/..\\outside.vrm, model_url_invalid",
            "/models/notes.txt, model_url_invalid"
    })
    void aChosenModelThatCannotBeWornIsA400NamingWhy(String modelUrl, String code) throws Exception {
        vrm("a.vrm");
        raw("b.glb");
        raw("d.fbx");
        raw("broken.vrm");
        raw("notes.txt");
        Files.write(modelsDir.getParent().resolve("outside.vrm"), glb());
        Path linked = outsideDir.resolve("real.vrm");
        Files.write(linked, glb());
        Files.createSymbolicLink(modelsDir.resolve("link.vrm"), linked);

        mvc.perform(invite(Map.of("sceneKey", "rain-fireplace", "modelUrl", modelUrl)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value(400))
                .andExpect(jsonPath("$.message").value(code));

        // Refused before anything was spent or stored, and no other model was put in its place.
        verifyNoInteractions(resolver, model, roles, statuses, transactionManager);
    }

    @ParameterizedTest
    @ValueSource(strings = {"{\"modelUrl\":123}", "{\"modelUrl\":{\"fileUrl\":\"/models/a.vrm\"}}",
            "{\"modelUrl\":[\"/models/a.vrm\"]}"})
    void aModelUrlThatIsNotAStringIsRefusedNotGuessedAt(String body) throws Exception {
        vrm("a.vrm");

        mvc.perform(post(INVITE).contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("model_url_invalid"));

        verifyNoInteractions(resolver, model, roles);
    }

    @ParameterizedTest
    @ValueSource(strings = {"/models/a.vrm", "a.vrm", "  /models/a.vrm  "})
    void aChosenModelIsStoredAndReturnedInCanonicalForm(String spelling) throws Exception {
        vrm("a.vrm");
        vrm("b.vrm");

        CompanionRoleDTO invited = read(mvc.perform(invite(Map.of("modelUrl", spelling)))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray());

        assertEquals("/models/a.vrm", invited.getModelUrl());
        assertEquals("vrm", invited.getModelType());
        assertEquals("guest", invited.getKind());
        assertEquals(ROLE, invited.getId());
        assertNull(invited.getLastMessage());
        assertNull(invited.getLastMessageAt());
        verifyNoInteractions(model);
    }

    @Test
    void withNoModelUploadedAnInviteStillSucceedsAsTextOnly() throws Exception {
        // No body at all, and an empty models directory.
        CompanionRoleDTO invited = read(mvc.perform(post(INVITE))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray());

        assertNull(invited.getModelUrl());
        assertNull(invited.getModelType());
        assertEquals("guest", invited.getKind());
    }

    @Test
    void anAutomaticInviteNeverPicksAModelTheStageCannotShow() throws Exception {
        raw("b.glb");
        raw("d.fbx");
        raw("broken.vrm");

        CompanionRoleDTO invited = read(mvc.perform(invite(Map.of("sceneKey", "rain-fireplace")))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray());

        assertNull(invited.getModelUrl());
        assertNull(invited.getModelType());
    }

    @Test
    void anAutomaticInviteSkipsModelsWornByVisibleCharactersHoweverTheyWereStored() throws Exception {
        vrm("a.vrm");
        vrm("b.vrm");
        vrm("c.vrm");
        when(roles.findByUserIdOrderByIdAsc(USER)).thenReturn(List.of(
                wearing("a.vrm", false),            // bare name
                wearing("/models/b.vrm", false),
                wearing("/models/c.vrm", true)));   // hidden: does not hold c.vrm

        for (int i = 0; i < 8; i++) {
            CompanionRoleDTO invited = read(mvc.perform(invite(Map.of()))
                    .andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray());
            assertEquals("/models/c.vrm", invited.getModelUrl());
        }
    }

    @Test
    void anAutomaticInviteWithAnUnreadableDirectoryIsA500BeforeAnythingIsSpent() throws Exception {
        modelsDirectoryIsUnreadable();

        mvc.perform(invite(Map.of()))
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.message").value("model_catalog_unavailable"));

        verifyNoInteractions(resolver, model, statuses, transactionManager);
        verify(roles, never()).save(any());
    }

    @Test
    void aSecondInviteWhileOneIsRunningIsA409AndTheNextOneAfterItSucceeds() throws Exception {
        var resolved = usableModel();
        when(resolver.resolveForUser(USER)).thenReturn(resolved);
        var modelEntered = new CountDownLatch(1);
        var finishModel = new CountDownLatch(1);
        when(model.generateRole(resolved.binding(), resolved.credential(), "rain-fireplace")).thenAnswer(inv -> {
            modelEntered.countDown();
            assertTrue(finishModel.await(5, TimeUnit.SECONDS), "the test must release the mocked model");
            return new CompanionModelService.GeneratedRole("旅人", "沉默", "简短", "望着雨幕", "从山间而来", "晚上好。");
        });
        var executor = Executors.newSingleThreadExecutor();
        try {
            // The first invite is this account's other tab: the service call, mid model request.
            var first = executor.submit(() -> sessionService.inviteRole(USER, "rain-fireplace", null));
            assertTrue(modelEntered.await(5, TimeUnit.SECONDS), "the first invite must reach the mocked model");

            mvc.perform(invite(Map.of("sceneKey", "rain-fireplace")))
                    .andExpect(status().isConflict())
                    .andExpect(jsonPath("$.status").value(409))
                    .andExpect(jsonPath("$.message").value("invite_in_progress"));
            verify(model, times(1)).generateRole(any(), any(), any());
            verify(roles, never()).save(any());

            finishModel.countDown();
            assertEquals("旅人 · " + ROLE, first.get(5, TimeUnit.SECONDS).getName());
            mvc.perform(invite(Map.of("sceneKey", "rain-fireplace"))).andExpect(status().isOk());
        } finally {
            finishModel.countDown();
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    @Test
    void updatingARoleReturnsTheRealPreviewAndIgnoresTheOneTheClientSent() throws Exception {
        vrm("b.vrm");
        LocalDateTime lastAt = LocalDateTime.of(2026, 11, 20, 21, 30);
        CompanionRole role = wearing("/models/a.vrm", false);
        role.setId(ROLE);
        role.setKind(CompanionRole.Kind.guest);
        when(roles.findByIdAndUserId(ROLE, USER)).thenReturn(Optional.of(role));
        CompanionMessage last = new CompanionMessage();
        last.setContent("真实的最后一句。");
        when(messages.findLatestForRole(USER, ROLE)).thenReturn(Optional.of(last));
        CompanionConversation conversation = new CompanionConversation();
        conversation.setLastMessageAt(lastAt);
        when(conversations.findByUserIdAndRoleId(USER, ROLE)).thenReturn(Optional.of(conversation));

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("modelUrl", "/models/b.vrm");
        body.put("modelType", "vrm");
        body.put("id", 999);
        body.put("lastMessage", "伪造的预览");
        body.put("lastMessageAt", "1999-01-01T00:00:00");
        body.put("presence", "伪造的状态");
        body.put("kind", "regular");
        body.put("conversationHidden", true);
        CompanionRoleDTO updated = read(mvc.perform(put("/api/companion/roles/" + ROLE)
                        .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body)))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray());

        assertEquals("/models/b.vrm", updated.getModelUrl());
        assertEquals(ROLE, updated.getId());
        assertEquals("真实的最后一句。", updated.getLastMessage());
        assertEquals(lastAt, updated.getLastMessageAt());
        assertNull(updated.getPresence());
        assertEquals("guest", updated.getKind());
        assertFalse(updated.isConversationHidden());
        assertEquals(CompanionRole.Kind.guest, role.getKind());
        assertFalse(role.isConversationHidden());
        verify(messages, never()).save(any());
        verify(conversations, never()).save(any());
        verify(statuses, never()).save(any());
    }

    @Test
    void modelsImportedInSettingsFollowTheSharedOnesAndAreMarkedAsTheAccountsOwn() throws Exception {
        vrm("a.vrm");
        String mine = imported(USER, "mine.vrm");
        imported(8L, "someone-elses.vrm");

        mvc.perform(get(INVITE_MODELS))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(2)))
                .andExpect(jsonPath("$[0].fileUrl").value("/models/a.vrm"))
                .andExpect(jsonPath("$[0].owned").value(false))
                .andExpect(jsonPath("$[1].fileName").value("mine.vrm"))
                .andExpect(jsonPath("$[1].fileUrl").value(mine))
                .andExpect(jsonPath("$[1].size").value(ownVrm().length))
                .andExpect(jsonPath("$[1].type").value("vrm"))
                .andExpect(jsonPath("$[1].owned").value(true))
                // Where the bytes are kept is never part of the answer.
                .andExpect(jsonPath("$[1].storedName").doesNotExist());
    }

    @Test
    void anImportedModelWhoseFileIsGoneIsNotOffered() throws Exception {
        String mine = imported(USER, "mine.vrm");
        Files.delete(libraryDir.resolve(USER.toString()).resolve(UserAssetService.ownModelId(mine) + ".vrm"));

        mvc.perform(get(INVITE_MODELS)).andExpect(status().isOk()).andExpect(content().json("[]"));
        mvc.perform(invite(Map.of("modelUrl", mine)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("model_not_found"));
        verifyNoInteractions(resolver, model, roles, statuses, transactionManager);
    }

    @Test
    void aLibraryThatCannotBeReadIsA500WithACodeNotAShorterList() throws Exception {
        vrm("a.vrm");
        imported(USER, "mine.vrm");
        Files.writeString(libraryDir.resolve(USER.toString()).resolve("library.json"), "not json");

        mvc.perform(get(INVITE_MODELS))
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.message").value("model_catalog_unavailable"));
        // Letting the tavern choose would have to read the same library.
        mvc.perform(invite(Map.of("sceneKey", "rain-fireplace")))
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.message").value("model_catalog_unavailable"));
        verifyNoInteractions(resolver, model, statuses, transactionManager);
        verify(roles, never()).save(any());
    }

    @Test
    void aGuestCanBeInvitedWearingAModelFromTheAccountsOwnLibrary() throws Exception {
        vrm("a.vrm");
        String mine = imported(USER, "mine.vrm");

        CompanionRoleDTO invited = read(mvc.perform(invite(Map.of("sceneKey", "rain-fireplace", "modelUrl", mine)))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray());

        assertEquals(ROLE, invited.getId());
        assertEquals("guest", invited.getKind());
        assertEquals(mine, invited.getModelUrl());
        assertEquals("vrm", invited.getModelType());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "/api/companion/user-assets/file/model/00000000-0000-0000-0000-000000000000",
            "/api/companion/user-assets/file/model/",
            "/api/companion/user-assets/file/model/../8/library.json",
            "/api/companion/user-assets/file/model/NOT-AN-ID",
            "/api/companion/user-assets/file/motion/00000000-0000-0000-0000-000000000000"
    })
    void aLibraryReferenceThisAccountDoesNotHoldIsRefusedAndNothingIsStored(String modelUrl) throws Exception {
        vrm("a.vrm");
        imported(USER, "mine.vrm");

        mvc.perform(invite(Map.of("modelUrl", modelUrl)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value(400));
        verifyNoInteractions(resolver, model, roles, statuses, transactionManager);
    }

    @Test
    void anotherAccountsImportedModelCannotBeWorn() throws Exception {
        String theirs = imported(8L, "someone-elses.vrm");

        mvc.perform(invite(Map.of("modelUrl", theirs)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("model_not_found"));
        verifyNoInteractions(resolver, model, roles, statuses, transactionManager);
    }

    @Test
    void lettingTheTavernChooseCountsTheAccountsOwnModels() throws Exception {
        // Nothing shared at all: her own model is the only one there is.
        String mine = imported(USER, "mine.vrm");
        CompanionRoleDTO first = read(mvc.perform(invite(Map.of("sceneKey", "rain-fireplace")))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray());
        assertEquals(mine, first.getModelUrl());
        assertEquals("vrm", first.getModelType());

        // Once someone visible wears it, a free shared model is preferred over wearing it twice.
        vrm("a.vrm");
        when(roles.findByUserIdOrderByIdAsc(USER)).thenReturn(List.of(wearing(mine, false)));
        for (int attempt = 0; attempt < 12; attempt++) {
            CompanionRoleDTO next = read(mvc.perform(invite(Map.of("sceneKey", "rain-fireplace")))
                    .andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray());
            assertEquals("/models/a.vrm", next.getModelUrl());
        }
    }

    private MockHttpServletRequestBuilder invite(Map<String, Object> body) throws Exception {
        return post(INVITE).contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "   ", "\nName", "Name\t", "Name\u007f", "Name\u0085"})
    void invalidInvitationNameIsRejectedBeforeModelOrPersistence(String name) throws Exception {
        mvc.perform(invite(Map.of("name", name))).andExpect(status().isBadRequest());
        verifyNoInteractions(resolver, model, roles, transactionManager);
    }

    @Test void sharedVrmCanCreateDistinctInstancesWithCustomAndDefaultNames() throws Exception {
        vrm("a.vrm");
        var sequence = new java.util.concurrent.atomic.AtomicLong(100);
        when(roles.save(any(CompanionRole.class))).thenAnswer(invocation -> {
            CompanionRole role = invocation.getArgument(0);
            if (role.getId() == null) role.setId(sequence.incrementAndGet());
            return role;
        });
        var first = read(mvc.perform(invite(Map.of("modelUrl", "/models/a.vrm", "name", "  Sample  "))).andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray());
        var second = read(mvc.perform(invite(Map.of("modelUrl", "/models/a.vrm"))).andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray());
        var third = read(mvc.perform(invite(Map.of("modelUrl", "/models/a.vrm"))).andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray());
        assertEquals("Sample", first.getName()); assertNotEquals(first.getId(), second.getId());
        assertNotEquals(second.getName(), third.getName()); assertEquals(first.getModelUrl(), second.getModelUrl());
        mvc.perform(invite(Map.of("name", "名".repeat(51)))).andExpect(status().isBadRequest());
        mvc.perform(invite(Map.of("modelUrl", "/models/a.vrm", "name", "名".repeat(50)))).andExpect(status().isOk());
    }

    /**
     * Read from the bytes: the mock response decodes a body without a charset as
     * ISO-8859-1. Dates come back in whatever form the converter writes, and
     * reading them as the DTO is format-neutral.
     */
    private CompanionRoleDTO read(byte[] responseBody) throws Exception {
        return json.readValue(responseBody, CompanionRoleDTO.class);
    }

    /** A minimal binary glTF container: header, then one JSON chunk holding "{}". */
    private static byte[] glb() {
        byte[] chunk = "{}  ".getBytes(StandardCharsets.US_ASCII);
        return ByteBuffer.allocate(20 + chunk.length).order(ByteOrder.LITTLE_ENDIAN)
                .putInt(0x46546C67).putInt(2).putInt(20 + chunk.length)
                .putInt(chunk.length).putInt(0x4E4F534A).put(chunk)
                .array();
    }

    /** A self-contained VRM as the settings library accepts it: a glTF container whose JSON declares the VRM extension. */
    private static byte[] ownVrm() {
        byte[] chunk = "{\"extensions\":{\"VRMC_vrm\":{}}}   ".getBytes(StandardCharsets.US_ASCII);
        return ByteBuffer.allocate(20 + chunk.length).order(ByteOrder.LITTLE_ENDIAN)
                .putInt(0x46546C67).putInt(2).putInt(20 + chunk.length)
                .putInt(chunk.length).putInt(0x4E4F534A).put(chunk)
                .array();
    }

    /** Imports a model into an account's own library the way settings does, and returns its reference. */
    private String imported(Long owner, String name) throws Exception {
        Map<String, Object> entry = library.upload(owner, "model",
                new org.springframework.mock.web.MockMultipartFile("file", name, "model/gltf-binary", ownVrm()));
        return (String) entry.get("fileUrl");
    }

    private void vrm(String name) throws Exception {
        Files.write(modelsDir.resolve(name), glb());
    }

    private void raw(String name) throws Exception {
        Files.write(modelsDir.resolve(name), new byte[] {1, 2, 3});
    }

    /** The configured path exists but is a file, so listing it fails. */
    private void modelsDirectoryIsUnreadable() throws Exception {
        Path notADirectory = outsideDir.resolve("models-is-a-file");
        Files.write(notADirectory, new byte[] {1});
        ReflectionTestUtils.setField(catalog, "modelsDir", notADirectory.toString());
    }

    private CompanionRole wearing(String modelUrl, boolean conversationHidden) {
        CompanionRole worn = new CompanionRole();
        worn.setUserId(USER);
        worn.setModelUrl(modelUrl);
        worn.setConversationHidden(conversationHidden);
        return worn;
    }

    private CompanionModelResolver.Resolved usableModel() {
        CompanionModelBinding binding = new CompanionModelBinding();
        binding.setEndpoint("https://example.invalid/v1");
        binding.setModelName("test-model");
        ModelCredential credential = new ModelCredential();
        credential.setApiKeyEncrypted("test-only");
        return new CompanionModelResolver.Resolved(binding, credential, true);
    }
}
