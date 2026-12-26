package com.nexus.chat.service.agent.workbench;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.nexus.chat.config.ChatParticipantSchema;
import com.nexus.chat.dto.agent.WorkbenchDtos;
import com.nexus.chat.model.ActorRef;
import com.nexus.chat.repository.JdbcAgentParticipantRepository;
import com.nexus.chat.repository.JdbcMessageAuthorMetadataRepository;
import com.nexus.chat.repository.agent.AgentMessageQueryRepository;
import com.nexus.chat.repository.agent.WorkbenchMessageQueryRepository;
import com.nexus.chat.repository.agent.WorkbenchStateRepository;
import com.nexus.chat.service.MessageAuthorPreviewResolver;
import com.nexus.chat.service.agent.AgentProviderService;
import com.nexus.chat.service.agent.facts.AgentMessageReader;
import com.nexus.chat.service.agent.scope.ScopeDtos;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.nio.charset.StandardCharsets;
import java.sql.ResultSet;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * SOURCE_ONLY regression source: real WB query RowMappers, M3 metadata/participant
 * repositories and preview authority, page/part/ACK/receive paths, semantic verifier,
 * signed input replay and cache entry path. JDBC/state/Scope/role/step ports are doubles.
 * No database, model, runtime adapter, schema migration or execution pass is claimed.
 */
class WorkbenchTypedAuthorPipelineTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final long NOW = 1_765_500_000_000L;
    private static final String SNAPSHOT = "sn_1", READER = "reader_1", PAGE = "page_1";

    @Test
    void realQueryMappersKeepNullAgentAndSameNumericUserIdentityDistinctInEveryReadPath() throws Exception {
        Fixture f = new Fixture(true);
        f.user(4, 7L, "Alice", "user body");
        f.agent(5, "7", "Agent Seven", "agent body");
        var page = f.facts.page(12, 100, null, null, null, null, 20);
        var agent = page.get(0);
        var user = page.get(1);
        assertNull(agent.senderId());
        assertNull(agent.senderName());
        assertEquals(ActorRef.agent("7"), agent.author());
        assertEquals("Agent Seven", agent.authorDisplayName());
        assertEquals(7L, user.senderId());
        assertEquals("Alice", user.senderName());
        assertEquals(ActorRef.user(7L), user.author());
        assertNotEquals(user.author(), agent.author());
        assertArrayEquals(bytes("agent body"), agent.body());
        assertEquals(agent.author(), f.facts.message(12, 5, 100, null, null, true).author());
        assertEquals(List.of(user.author(), agent.author()), f.facts.scan(12, 100, null, null, 0, 20)
                .stream().map(WorkbenchMessageQueryRepository.Fact::author).toList());
        var projection = f.facts.projectionSourceMetadata(12, List.of(4L, 5L));
        assertEquals(List.of(user.author(), agent.author()), projection.stream()
                .map(WorkbenchMessageQueryRepository.Fact::author).toList());
        assertTrue(projection.stream().allMatch(fact -> fact.body() == null));
        assertTrue(f.sql.stream().filter(sql -> sql.contains("FROM messages m"))
                .noneMatch(sql -> sql.contains("message_author_metadata") || sql.contains("agent_actors")));
        assertTrue(f.sql.stream().anyMatch(sql -> sql.contains("FROM message_author_metadata")));
        assertTrue(f.sql.stream().anyMatch(sql -> sql.contains("JOIN chat_agent_participants")));
        verifyNoInteractions(f.legacyFacts);
    }

    @Test
    void disabledRealSchemaGateReadsLegacyUserWithoutAnyM3SqlAndNeverMakesNullSenderUser() throws Exception {
        Fixture f = new Fixture(false);
        assertFalse(f.schema.enabled());
        f.user(4, 7L, "Alice", "legacy body");
        ObjectNode page = f.page(65536);
        assertEquals(2, page.path("pageVersion").asInt());
        JsonNode message = page.path("messages").get(0);
        assertEquals(7L, message.path("senderId").asLong());
        assertEquals("Alice", message.path("senderName").asText());
        assertFalse(message.has("author"));
        assertFalse(message.has("authorDisplayName"));
        f.ack(page);
        assertEquals(ActorRef.user(7L), f.reader.sourceFact(f.context, f.ref(4), READER).author());
        assertTrue(f.sql.stream().noneMatch(sql -> sql.contains("message_author_metadata")
                || sql.contains("agent_actors") || sql.contains("chat_agent_participants")));
        f.agent(5, "7", "Agent Seven", "unavailable typed author");
        assertReason("source_changed", () -> f.facts.message(12, 5, 100, null, null, true));
        assertReason("source_changed", () -> f.facts.scan(12, 100, null, null, 0, 20));
        verifyNoInteractions(f.legacyFacts);
    }

    @Test
    void missingAndBrokenStoredAgentMetadataFailBeforeAnyPageOrAcknowledgementProof() throws Exception {
        List<Consumer<Fixture>> corruptions = List.of(
                f -> f.authors.remove(5L),
                f -> f.authors.get(5L).put("author_type", null),
                f -> f.authors.get(5L).put("author_type", "OTHER"),
                f -> f.authors.get(5L).put("author_id", ""),
                f -> f.authors.get(5L).put("invoking_user_id", 0L),
                f -> f.authors.get(5L).put("trigger_type", "OTHER"),
                f -> f.authors.get(5L).put("trigger_type", "USER_SEND"),
                f -> f.authors.get(5L).put("run_id", null),
                f -> f.authors.get(5L).put("author_type", "USER"),
                f -> f.actors.clear());
        for (Consumer<Fixture> corruption : corruptions) {
            Fixture f = new Fixture(true);
            f.agent(5, "7", "Agent Seven", "body");
            corruption.accept(f);
            assertReason("source_changed", () -> f.page(65536));
            assertTrue(f.pages.isEmpty());
            assertTrue(f.inputs.isEmpty());
            assertTrue(f.writes.stream().noneMatch(sql -> sql.contains("agent_workbench_page_receipt")
                    || sql.contains("agent_workbench_part_receipt") || sql.contains("agent_summary_cache")));
            verify(f.manager).rollback(any());
            verifyNoInteractions(f.legacyFacts);
        }
    }

    @Test
    void zeroOrMismatchedUserSenderAndAgentBackedByUserRowNeverFallbackSuccessfully() throws Exception {
        Fixture f = new Fixture(true);
        f.user(4, 7L, "Alice", "body");
        f.messages.get(4L).put("sender_id", 0L);
        assertReason("source_changed", () -> f.facts.message(12, 4, 100, null, null, true));
        f.messages.get(4L).put("sender_id", 8L);
        assertReason("source_changed", () -> f.facts.message(12, 4, 100, null, null, true));
        f.messages.get(4L).put("sender_id", 7L);
        f.setAgent(4, "7", "Agent Seven");
        assertReason("source_changed", () -> f.facts.message(12, 4, 100, null, null, true));
        assertTrue(f.pages.isEmpty());
    }

    @Test
    void pageAndReceiveReplaysFreezeNamesAndImRevisionButNotAChangedAuthor() throws Exception {
        Fixture f = new Fixture(true);
        f.user(4, 7L, "Alice", "user body");
        f.agent(5, "7", "Agent Seven", "agent body");
        ObjectNode page = f.page(65536);
        String original = CanonicalJsonV3.text(page);
        assertTrue(page.path("messages").get(0).path("senderId").isNull());
        assertTrue(page.path("messages").get(0).path("senderName").isNull());
        assertEquals("AGENT", page.path("messages").get(0).path("author").path("type").asText());
        assertEquals("7", page.path("messages").get(0).path("author").path("id").asText());
        assertFalse(page.path("messages").get(0).has("invokingUserId"));
        ObjectNode ack = f.ack(page);
        assertEquals(2, ack.path("ackedMessageIds").size());
        assertEquals(Set.of("chatId", "messageId", "contentRevision", "bodySha256", "startByte", "endByte"), keys(f.ref(5)));
        for (var proof : f.receipt().path("completionProofs")) {
            assertEquals(Set.of("messageId", "contentRevision", "bodySha256", "totalBytes", "completionProofId"), keys(proof));
        }
        f.messages.get(4L).put("sender_name", "Alice renamed");
        f.messages.get(4L).put("message_revision", 90L);
        f.actors.get("7").put("display_name", "Agent renamed");
        f.messages.get(5L).put("message_revision", 91L);
        assertEquals(original, CanonicalJsonV3.text(f.page(65536)));
        assertEquals("Alice", f.reader.sourceFact(f.context, f.ref(4), READER).senderName());
        var fact = f.reader.sourceFact(f.context, f.ref(5), READER);
        assertNull(fact.senderId());
        assertEquals(ActorRef.agent("7"), fact.author());
        assertEquals("Agent Seven", fact.authorDisplayName());
        assertEquals(8L, fact.messageRevision());
        assertEquals(ack, f.ack(page));
        String frozenReceipt = CanonicalJsonV3.text(f.receipt());
        f.setAgent(5, "8", "Other Agent");
        f.writes.clear();
        assertReason("source_changed", () -> f.page(65536));
        assertReason("source_changed", () -> f.ack(page));
        assertReason("source_changed", () -> f.reader.sourceFact(f.context, f.ref(5), READER));
        assertReason("source_changed", () -> f.reader.coverage(f.context, 12, SNAPSHOT, READER, null, 20));
        // Coverage may attempt a scan INSERT before rejecting receive evidence; the real
        // transaction rolls it back. It must not issue a new ACK/page/part/cache proof.
        assertTrue(f.writes.stream().noneMatch(sql -> sql.contains("agent_workbench_page_receipt")
                || sql.contains("agent_workbench_part_receipt") || sql.contains("agent_summary_cache")));
        assertEquals(frozenReceipt, CanonicalJsonV3.text(f.receipt()));
        verify(f.manager, atLeastOnce()).rollback(any());
    }

    @Test
    void sameNumericIdCannotTurnAReceivedUserIntoAnAgent() throws Exception {
        Fixture f = new Fixture(true);
        f.user(4, 7L, "Alice", "same body");
        ObjectNode page = f.page(65536);
        f.ack(page);
        f.messages.get(4L).put("sender_id", null);
        f.messages.get(4L).put("sender_name", null);
        f.setAgent(4, "7", "Agent Seven");
        assertReason("source_changed", () -> f.page(65536));
        assertReason("source_changed", () -> f.ack(page));
        assertReason("source_changed", () -> f.reader.sourceFact(f.context, f.ref(4), READER));
    }

    @Test
    void legacyReceiptLayoutIsUserOnlyAndPartialTypedEvidenceCannotBypassIt() throws Exception {
        Fixture user = new Fixture(true);
        user.user(4, 7L, "Alice", "body");
        ObjectNode oldPage = user.page(65536);
        user.ack(oldPage);
        ((ObjectNode) user.receipt().path("issued").get(0)).remove(List.of(
                "authorEvidenceVersion", "senderId", "author", "authorDisplayName"));
        assertEquals(7L, user.reader.sourceFact(user.context, user.ref(4), READER).senderId());
        assertEquals(oldPage, user.page(65536));

        Fixture agent = new Fixture(true);
        agent.agent(5, "7", "Agent Seven", "body");
        ObjectNode page = agent.page(65536);
        agent.ack(page);
        ObjectNode issued = (ObjectNode) agent.receipt().path("issued").get(0);
        ObjectNode valid = issued.deepCopy();
        issued.remove("authorEvidenceVersion");
        assertReason("body_proof_invalid", () -> agent.page(65536));
        issued.remove(List.of("senderId", "author", "authorDisplayName"));
        assertReason("body_proof_invalid", () -> agent.reader.sourceFact(agent.context, agent.ref(5), READER));
        issued.removeAll(); issued.setAll(valid);
        issued.put("senderId", 0);
        assertReason("body_proof_invalid", () -> agent.ack(page));
        issued.removeAll(); issued.setAll(valid);
        issued.putNull("author");
        assertReason("body_proof_invalid", () -> agent.page(65536));
        issued.removeAll(); issued.setAll(valid);
        ((ObjectNode) issued.get("author")).put("role", "summary");
        assertReason("body_proof_invalid", () -> agent.reader.sourceFact(agent.context, agent.ref(5), READER));
    }

    @Test
    void missingMetadataAfterIssuanceRejectsReplayAckAndCoverageWithoutNewProofs() throws Exception {
        Fixture f = new Fixture(true);
        f.agent(5, "7", "Agent Seven", "body");
        ObjectNode page = f.page(65536);
        f.ack(page);
        String receipt = CanonicalJsonV3.text(f.receipt());
        f.authors.remove(5L);
        f.writes.clear();
        assertReason("source_changed", () -> f.page(65536));
        assertReason("source_changed", () -> f.ack(page));
        assertReason("source_changed", () -> f.reader.coverage(f.context, 12, SNAPSHOT, READER, null, 20));
        assertEquals(receipt, CanonicalJsonV3.text(f.receipt()));
        assertTrue(f.writes.isEmpty());
    }

    @Test
    void typedLongBodyKeepsContiguousUtf8AndAssembledHashRulesAndRejectsChangedAuthor() throws Exception {
        Fixture f = new Fixture(true);
        f.agent(5, "7", "Agent Seven", "🙂".repeat(2048));
        ObjectNode page = f.page(4096);
        assertFalse(page.path("messages").get(0).path("bodyComplete").asBoolean());
        assertTrue(page.path("bodyProgress").path("hasPendingBody").asBoolean());
        assertTrue(page.path("resultBytes").asInt() <= 4096);
        String hash = f.ref(5).path("bodySha256").asText();
        ObjectNode first = f.reader.part(f.context, 5, SNAPSHOT, READER, PAGE, hash, null, 4096);
        assertEquals(4096L, first.path("partBytes").asLong());
        ObjectNode wrong = f.partAck(first).put("startByte", 1);
        assertReason("body_proof_invalid", () -> f.reader.bodyAck(f.context, SNAPSHOT, READER, PAGE, wrong));
        ObjectNode firstAck = f.reader.bodyAck(f.context, SNAPSHOT, READER, PAGE, f.partAck(first));
        assertFalse(firstAck.path("bodyComplete").asBoolean());
        String cursor = first.path("nextPartCursor").asText();
        f.setAgent(5, "8", "Other Agent");
        f.writes.clear();
        assertReason("source_changed", () -> f.reader.part(f.context, 5, SNAPSHOT, READER, PAGE, hash, cursor, 4096));
        assertReason("source_changed", () -> f.reader.bodyAck(f.context, SNAPSHOT, READER, PAGE, f.partAck(first)));
        assertTrue(f.writes.isEmpty());
        f.setAgent(5, "7", "Agent renamed");
        ObjectNode last = f.reader.part(f.context, 5, SNAPSHOT, READER, PAGE, hash, cursor, 4096);
        assertTrue(last.path("complete").asBoolean());
        assertReason("body_proof_invalid", () -> f.reader.bodyAck(f.context, SNAPSHOT, READER, PAGE, f.partAck(last)));
        ObjectNode finalProof = f.partAck(last).put("assembledBodySha256", hash);
        ObjectNode finalAck = f.reader.bodyAck(f.context, SNAPSHOT, READER, PAGE, finalProof);
        assertTrue(finalAck.path("bodyComplete").asBoolean());
        assertEquals(finalAck, f.reader.bodyAck(f.context, SNAPSHOT, READER, PAGE, finalProof));
        assertEquals(page, f.page(4096)); // Original page remains immutable after body completion.
        assertEquals("Agent Seven", f.reader.sourceFact(f.context, f.ref(5), READER).authorDisplayName());
        verifyNoInteractions(f.legacyFacts);
    }

    @Test
    void coverageCountsRequireActualAckAndTypedMetadataAndNeverAdvanceImReadState() throws Exception {
        Fixture f = new Fixture(true);
        f.agent(5, "7", "Agent Seven", "body");
        ObjectNode page = f.page(65536);
        ObjectNode before = f.reader.coverage(f.context, 12, SNAPSHOT, READER, null, 20);
        assertTrue(before.path("scanComplete").asBoolean());
        assertTrue(before.path("countKnown").asBoolean());
        assertEquals(0, before.path("processedTextMessages").asInt());
        ObjectNode ack = f.ack(page);
        assertEquals(1, ack.path("coverage").path("processedTextMessages").asInt());
        assertTrue(f.writes.stream().noneMatch(sql -> sql.contains("message_read_status")
                || sql.contains("message_delivery_status") || sql.startsWith("UPDATE messages")
                || sql.contains("usage") || sql.contains("quota")));
    }

    @Test
    void userOnlySemanticFrameAndInstructionStayExactlyV2() throws Exception {
        Fixture f = new Fixture(true);
        f.user(4, 7L, "Alice", "body");
        f.ack(f.page(65536));
        InputFixture input = new InputFixture(f, List.of(4L));
        ObjectNode request = input.request(false);
        var expanded = input.verifier.expand(f.context, request);
        assertEquals(input.expectedFrame(false), expanded.frame());
        assertEquals("wb-input-frame-v2", expanded.frame().path("frameSchemaVersion").asText());
        assertFalse(expanded.frame().path("orderedFacts").get(0).has("author"));
        assertFalse(expanded.frame().path("orderedFacts").get(0).has("authorDisplayNameSha256"));
        assertEquals(7L, expanded.frame().path("orderedFacts").get(0).path("senderId").asLong());
        assertEquals("wb-piece-render-v2", request.path("inputSemanticProof").path("pieceInstructionVersion").asText());
        assertEquals("wb-cache-3", expanded.cacheIdentity().path("cacheSchemaVersion").asText());
        assertEquals(CanonicalJsonV3.hash(input.expectedFrame(false)), expanded.cacheIdentity().path("modelInputSemanticHash").asText());
        assertReason("input_proof_mismatch", () -> input.verifier.expand(f.context, input.request(true)));
        ObjectNode silentlyExtended = input.expectedFrame(false);
        ((ObjectNode) silentlyExtended.path("orderedFacts").get(0)).set("author", JSON.createObjectNode().put("type", "USER").put("id", "7"));
        ((ObjectNode) request.get("inputSemanticProof")).put("modelInputSemanticHash", CanonicalJsonV3.hash(silentlyExtended));
        assertReason("input_proof_mismatch", () -> input.verifier.expand(f.context, request));
    }

    @Test
    void typedSemanticFrameBindsRealAuthorsAndSortOrderWithoutInvokerRoleOrZeroSubstitution() throws Exception {
        Fixture f = new Fixture(true);
        f.user(4, 7L, "Alice", "same body");
        f.agent(5, "7", "Agent Seven", "same body");
        f.ack(f.page(65536));
        InputFixture input = new InputFixture(f, List.of(5L, 4L));
        ObjectNode request = input.request(true);
        var expanded = input.verifier.expand(f.context, request);
        assertEquals(input.expectedFrame(true), expanded.frame());
        assertEquals("wb-input-frame-v3", expanded.frame().path("frameSchemaVersion").asText());
        assertEquals(List.of(1, 0), JSON.convertValue(request.path("inputSemanticProof").path("orderedSourceIndexes"), List.class));
        JsonNode user = expanded.frame().path("orderedFacts").get(0), agent = expanded.frame().path("orderedFacts").get(1);
        assertEquals("USER", user.path("author").path("type").asText());
        assertEquals("AGENT", agent.path("author").path("type").asText());
        assertEquals(user.path("author").path("id"), agent.path("author").path("id"));
        assertNotEquals(user.path("author"), agent.path("author"));
        assertTrue(agent.path("senderId").isNull());
        assertEquals(WorkbenchCrypto.sha(""), agent.path("senderNameSha256").asText());
        assertEquals(WorkbenchCrypto.sha("Agent Seven"), agent.path("authorDisplayNameSha256").asText());
        assertFalse(agent.has("invokingUserId"));
        assertFalse(agent.has("role"));
        assertTrue(CanonicalJsonV3.text(expanded.frame()).contains("\"senderId\":null"));
        assertTrue(CanonicalJsonV3.text(expanded.frame()).contains("\"type\":\"AGENT\""));
        assertReason("input_proof_mismatch", () -> input.verifier.expand(f.context, input.request(false)));
        for (int replacement : List.of(0, 7)) {
            ObjectNode falseFrame = input.expectedFrame(true);
            ((ObjectNode) falseFrame.path("orderedFacts").get(1)).put("senderId", replacement);
            ObjectNode falseRequest = request.deepCopy();
            ((ObjectNode) falseRequest.get("inputSemanticProof")).put("modelInputSemanticHash", CanonicalJsonV3.hash(falseFrame));
            assertReason("input_proof_mismatch", () -> input.verifier.expand(f.context, falseRequest));
        }
        ObjectNode emptyAuthor = input.expectedFrame(true);
        ((ObjectNode) emptyAuthor.path("orderedFacts").get(1)).putNull("author");
        ObjectNode bad = request.deepCopy();
        ((ObjectNode) bad.get("inputSemanticProof")).put("modelInputSemanticHash", CanonicalJsonV3.hash(emptyAuthor));
        assertReason("input_proof_mismatch", () -> input.verifier.expand(f.context, bad));
        assertTrue(f.inputs.isEmpty());
    }

    @Test
    void typedInputReceiptRetriesAndCompletionRetainOriginalAuthorEvidenceAndHash() throws Exception {
        Fixture f = new Fixture(true);
        f.agent(5, "7", "Agent Seven", "body");
        f.ack(f.page(65536));
        InputFixture input = new InputFixture(f, List.of(5L));
        ObjectNode request = input.request(true);
        ObjectNode first = input.verifier.verify(f.context, request);
        ObjectNode receipt = (ObjectNode) first.get("receipt");
        assertEquals(2, receipt.path("receiptVersion").asInt());
        assertEquals("summary", receipt.path("agentId").asText());
        input.crypto.verifySigned("WBI1", receipt, "receiptSignature");
        assertEquals(first, input.verifier.verify(f.context, request));
        assertEquals(1, f.inputs.size());
        f.actors.get("7").put("display_name", "Agent renamed");
        f.messages.get(5L).put("message_revision", 99L);
        assertEquals(first, input.verifier.verify(f.context, request));
        WorkbenchResourceGuard.Context current = f.attempt("att_2", "pr_2", "c".repeat(64));
        ObjectNode completion = request.deepCopy().put("verificationPhase", "completion")
                .put("originalInputVerificationId", receipt.path("verificationId").asText());
        ((ObjectNode) completion.get("stepContext")).put("entryAttemptId", "att_2").put("stepId", "step_2").put("jobStepSeq", 2);
        ObjectNode completed = input.verifier.verify(current, completion);
        assertTrue(completed.path("receipt").isNull());
        assertEquals(receipt.get("modelInputSemanticHash"), completed.path("completionPermit").get("modelInputSemanticHash"));
        assertEquals(receipt.get("inputProofDigest"), completed.path("completionPermit").get("originalInputProofDigest"));
        input.crypto.verifySigned("WBCV1", (ObjectNode) completed.get("completionPermit"), "permitSignature");
        assertEquals(1, f.inputs.size());
        f.setAgent(5, "8", "Other Agent");
        assertReason("source_changed", () -> input.verifier.verify(current, completion));
        assertEquals(1, f.inputs.size());
    }

    @Test
    void authorChangeAtTransactionEntryRejectsInputBeforeBindingOrCaching() throws Exception {
        Fixture f = new Fixture(true);
        f.agent(5, "7", "Agent Seven", "body");
        f.ack(f.page(65536));
        InputFixture input = new InputFixture(f, List.of(5L));
        ObjectNode request = input.request(true);
        when(f.manager.getTransaction(any())).thenAnswer(inv -> {
            f.setAgent(5, "8", "Other Agent");
            return new SimpleTransactionStatus();
        });
        f.writes.clear();
        assertReason("source_changed", () -> input.verifier.verify(f.context, request));
        assertTrue(f.inputs.isEmpty());
        assertTrue(f.writes.isEmpty());
        assertEquals("route_pending", input.unit.path("state").asText());
        verify(f.manager).rollback(any());
    }

    @Test
    void actualCacheEntryRechecksOriginalTypedReceiptBeforeAnyCacheOrQuotaWrite() throws Exception {
        Fixture f = new Fixture(true);
        f.agent(5, "7", "Agent Seven", "body");
        f.ack(f.page(65536));
        InputFixture input = new InputFixture(f, List.of(5L));
        ObjectNode request = input.request(true);
        input.verifier.verify(f.context, request);
        ObjectNode envelope = input.cacheEnvelope(request);
        assertEquals(envelope.get("cacheIdentity"), input.verifier.acceptedCacheIdentity(f.context, envelope));
        WorkbenchCacheService cache = input.cache();
        assertFalse(cache.lookup(f.context, envelope).path("hit").asBoolean());
        f.setAgent(5, "8", "Other Agent");
        f.writes.clear();
        assertReason("source_changed", () -> cache.lookup(f.context, envelope));
        assertTrue(f.writes.isEmpty());
        f.setAgent(5, "7", "Agent Seven");
        f.authors.remove(5L);
        assertReason("source_changed", () -> cache.lookup(f.context, envelope));
        assertTrue(f.writes.isEmpty());
        assertEquals(1, f.inputs.size());
    }

    @Test
    void inTransactionCacheIdentityUsesExistingManifestThenChatGatesBeforeAuthorRecheck() throws Exception {
        Fixture f = new Fixture(true);
        f.agent(5, "7", "Agent Seven", "body");
        f.ack(f.page(65536));
        InputFixture input = new InputFixture(f, List.of(5L));
        ObjectNode request = input.request(true);
        input.verifier.verify(f.context, request);
        f.reads.clear();
        TransactionSynchronizationManager.setActualTransactionActive(true);
        try {
            input.verifier.acceptedCacheIdentity(f.context, input.cacheEnvelope(request));
        } finally {
            TransactionSynchronizationManager.setActualTransactionActive(false);
        }
        assertTrue(f.reads.get(0).contains("agent_workbench_manifest WHERE manifest_id=? FOR UPDATE"));
        assertTrue(f.reads.get(1).contains("agent_fact_chat_versions WHERE chat_id=? FOR UPDATE"));
    }

    @Test
    void actualProofNamespaceConsumerRejectsChangedTypedIdentityWithoutBroadeningRawRead() throws Exception {
        Fixture f = new Fixture(true);
        f.agent(5, "7", "Agent Seven", "body");
        ObjectNode ack = f.ack(f.page(65536));
        InputFixture input = new InputFixture(f, List.of(5L));
        input.verifier.verify(f.context, input.request(true));
        var bindings = new WorkbenchProofNamespaceResolver(f.db, input.crypto).resolve(f.context, input.unit);
        ArrayNode ids = JSON.createArrayNode().add(ack.path("completionProofs").get(0).path("completionProofId").asText());
        f.reader.requireCompletionProofIds(f.context, ids, bindings);
        verify(f.guard, atLeastOnce()).boundary(eq(f.context), eq(SNAPSHOT), eq(12L), eq(false));
        assertReason("body_proof_invalid", () -> f.reader.requireCompletionProofIds(f.context, JSON.createArrayNode().add("foreign_proof"), bindings));
        f.setAgent(5, "8", "Other Agent");
        assertReason("source_changed", () -> f.reader.requireCompletionProofIds(f.context, ids, bindings));
    }

    private static void assertReason(String reason, org.junit.jupiter.api.function.Executable action) {
        assertEquals(reason, assertThrows(WorkbenchException.class, action).reason());
    }
    private static byte[] bytes(String value) { return value.getBytes(StandardCharsets.UTF_8); }
    private static Set<String> keys(JsonNode value) {
        var keys = new java.util.HashSet<String>(); value.fieldNames().forEachRemaining(keys::add); return keys;
    }
    private static Map<String, Object> row(Object... entries) {
        Map<String, Object> row = new LinkedHashMap<>();
        for (int i = 0; i < entries.length; i += 2) row.put((String) entries[i], entries[i + 1]);
        return row;
    }
    private static Object[] parameters(Object[] arguments, int offset) {
        return arguments.length == offset + 1 && arguments[offset] instanceof Object[] array
                ? array : Arrays.copyOfRange(arguments, offset, arguments.length);
    }
    private static ResultSet resultSet(Map<String, Object> values) throws Exception {
        ResultSet rs = mock(ResultSet.class); AtomicBoolean wasNull = new AtomicBoolean();
        when(rs.getLong(anyString())).thenAnswer(inv -> {
            Object value = values.get(inv.getArgument(0)); wasNull.set(value == null);
            return value == null ? 0L : ((Number) value).longValue();
        });
        when(rs.getString(anyString())).thenAnswer(inv -> {
            Object value = values.get(inv.getArgument(0)); wasNull.set(value == null); return value == null ? null : value.toString();
        });
        when(rs.getTimestamp(anyString())).thenAnswer(inv -> {
            Object value = values.get(inv.getArgument(0)); wasNull.set(value == null);
            return value == null ? null : Timestamp.valueOf((LocalDateTime) value);
        });
        when(rs.getBoolean(anyString())).thenAnswer(inv -> {
            Object value = values.get(inv.getArgument(0)); wasNull.set(value == null); return Boolean.TRUE.equals(value);
        });
        when(rs.getBytes(anyString())).thenAnswer(inv -> {
            Object value = values.get(inv.getArgument(0)); wasNull.set(value == null); return value;
        });
        when(rs.wasNull()).thenAnswer(inv -> wasNull.get());
        return rs;
    }

    private static final class Fixture {
        final JdbcTemplate jdbc = mock(JdbcTemplate.class);
        final WorkbenchStateRepository db = mock(WorkbenchStateRepository.class);
        final PlatformTransactionManager manager = mock(PlatformTransactionManager.class);
        final WorkbenchResourceGuard guard = mock(WorkbenchResourceGuard.class);
        final WorkbenchCorpusService corpus = mock(WorkbenchCorpusService.class);
        final AgentMessageQueryRepository legacyFacts = mock(AgentMessageQueryRepository.class);
        final ChatParticipantSchema schema;
        final WorkbenchMessageQueryRepository facts;
        final WorkbenchMessageReader reader;
        final WorkbenchSourceRefs sources;
        final WorkbenchResourceGuard.Context context;
        final Map<Long, Map<String, Object>> messages = new LinkedHashMap<>(), authors = new LinkedHashMap<>();
        final Map<String, Map<String, Object>> actors = new LinkedHashMap<>(), parts = new LinkedHashMap<>(), tokens = new LinkedHashMap<>(), scans = new LinkedHashMap<>(), inputs = new LinkedHashMap<>();
        final Map<String, ObjectNode> pages = new LinkedHashMap<>(), states = new LinkedHashMap<>(), projections = new LinkedHashMap<>();
        final List<String> sql = new ArrayList<>(), reads = new ArrayList<>(), writes = new ArrayList<>();
        final ObjectNode manifest = JSON.createObjectNode();
        InputFixture input;

        @SuppressWarnings({"unchecked", "rawtypes"})
        Fixture(boolean enabled) throws Exception {
            when(manager.getTransaction(any())).thenAnswer(inv -> new SimpleTransactionStatus());
            when(db.mapper()).thenReturn(JSON);
            when(db.now()).thenReturn(NOW);
            when(db.encode(any())).thenAnswer(inv -> JSON.writeValueAsString(inv.getArgument(0)));
            when(db.tree(any())).thenAnswer(inv -> (ObjectNode) JSON.readTree((String) inv.getArgument(0)));
            when(db.row(anyString(), any(Object[].class))).thenAnswer(inv -> stateRow(inv.getArgument(0), parameters(inv.getArguments(), 1)));
            when(db.rows(anyString(), any(Object[].class))).thenAnswer(inv -> stateRows(inv.getArgument(0), parameters(inv.getArguments(), 1)));
            when(db.number(anyString(), any(Object[].class))).thenAnswer(inv -> {
                String query = inv.getArgument(0); reads.add(query);
                return query.contains("SELECT chat_id") ? 12L : query.contains("COUNT(*) FROM agent_workbench_input_verification") ? (long) inputs.size() : 0L;
            });
            when(db.update(anyString(), any(Object[].class))).thenAnswer(inv -> stateWrite(inv.getArgument(0), parameters(inv.getArguments(), 1)));
            when(jdbc.query(anyString(), any(RowMapper.class), any(Object[].class))).thenAnswer(inv -> {
                String query = inv.getArgument(0); sql.add(query);
                if (!enabled && (query.contains("message_author_metadata") || query.contains("agent_actors") || query.contains("chat_agent_participants")))
                    throw new AssertionError("Disabled old-schema path queried an M3 table");
                RowMapper<Object> mapper = inv.getArgument(1);
                List<Object> answer = new ArrayList<>();
                for (var raw : factRows(query, parameters(inv.getArguments(), 2))) answer.add(mapper.mapRow(resultSet(raw), answer.size()));
                return answer;
            });
            if (enabled) {
                schema = mock(ChatParticipantSchema.class); when(schema.enabled()).thenReturn(true);
            } else {
                Environment environment = mock(Environment.class);
                when(environment.getProperty("agent.chat-participant.enabled", Boolean.class, false)).thenReturn(false);
                schema = new ChatParticipantSchema(environment, jdbc); // Real disabled gate: no schema query.
            }
            MessageAuthorPreviewResolver resolver = new MessageAuthorPreviewResolver(schema);
            ReflectionTestUtils.setField(resolver, "metadata", new JdbcMessageAuthorMetadataRepository(jdbc));
            ReflectionTestUtils.setField(resolver, "participants", new JdbcAgentParticipantRepository(jdbc));
            facts = new WorkbenchMessageQueryRepository(jdbc, resolver);
            sources = new WorkbenchSourceRefs(db, guard, facts);
            AgentMessageReader configuration = new AgentMessageReader(legacyFacts, JSON, "UTC", 65536);
            reader = new WorkbenchMessageReader(db, facts, guard, corpus, configuration, manager);
            ScopeDtos.AuthorizedScope scope = new ScopeDtos.AuthorizedScope(1, "grant_1", 7L, "session_1", "run_1", 1L, 1L, 1L,
                    List.of(12L), List.of(9L), ScopeDtos.TimeRange.unbounded(), "a".repeat(64));
            ObjectNode authority = JSON.createObjectNode().put("manifestId", "mf_1").put("authorityVersion", 1)
                    .put("userInput", "Summarize literal run=keep and nonce=keep");
            authority.set("workbenchRun", JSON.createObjectNode().put("environmentId", "env_1").put("storageZone", "UTC")
                    .put("userTaskSha256", WorkbenchCrypto.sha(authority.path("userInput").asText())));
            ObjectNode projection = JSON.createObjectNode().put("projectionId", "pr_1").put("corpusViewId", "cv_1")
                    .put("authorizationPartitionHash", "a".repeat(64));
            projections.put("pr_1", projection.deepCopy());
            context = new WorkbenchResourceGuard.Context("data", new WorkbenchDtos.ActualCaller(7L, "trace_1", "session_1", "run_1", "att_1", "summary", "summary_0", scope),
                    scope, authority, projection, JSON.createObjectNode().put("rawRead", true));
            when(guard.recheck(any(), anyString())).thenAnswer(inv -> inv.getArgument(0));
            when(guard.boundary(any(), anyString(), anyLong(), anyBoolean())).thenAnswer(inv ->
                    new WorkbenchDtos.TrustedBoundary("mf_1", inv.getArgument(1), 1, inv.getArgument(2), 100, null, null, "UTC", 1, 1));
        }

        void user(long id, Long sender, String name, String body) {
            message(id, sender, name, body);
            authors.put(id, row("message_id", id, "author_type", "USER", "author_id", sender.toString(), "invoking_user_id", sender,
                    "trigger_type", "USER_SEND", "agent_session_id", null, "run_id", null, "source_message_id", null));
        }
        void agent(long id, String actor, String display, String body) { message(id, null, null, body); setAgent(id, actor, display); }
        void setAgent(long id, String actor, String display) {
            authors.put(id, row("message_id", id, "author_type", "AGENT", "author_id", actor, "invoking_user_id", 7L,
                    "trigger_type", "AGENT_CONFIRMED_REPLY", "agent_session_id", "m3_session_1", "run_id", "m3_run_1", "source_message_id", null));
            actors.put(actor, row("chat_id", 12L, "id", actor, "display_name", display, "avatar_url", null));
        }
        void message(long id, Long sender, String name, String body) {
            messages.put(id, row("id", id, "chat_id", 12L, "sender_id", sender, "sender_name", name, "message_type", "text",
                    "created_at", LocalDateTime.of(2026, 12, 1, 12, 0).plusSeconds(id), "content_revision", 1L, "message_revision", 8L,
                    "recalled", false, "has_body", true, "total_bytes", (long) bytes(body).length, "body_sha256", CanonicalJsonV3.sha256(bytes(body)), "body", bytes(body)));
        }
        ObjectNode ref(long id) {
            Map<String, Object> m = messages.get(id);
            return JSON.createObjectNode().put("chatId", 12L).put("messageId", id).put("contentRevision", ((Number) m.get("content_revision")).longValue())
                    .put("bodySha256", (String) m.get("body_sha256")).put("startByte", 0).put("endByte", ((Number) m.get("total_bytes")).longValue());
        }
        ObjectNode page(int cap) { return reader.page(context, 12, SNAPSHOT, READER, PAGE, null, 20, cap); }
        ObjectNode receipt() { return pages.get(PAGE); }
        ObjectNode ack(ObjectNode page) {
            ArrayNode proofs = JSON.createArrayNode();
            for (var message : page.path("messages")) if (message.path("bodyComplete").asBoolean()) {
                ObjectNode proof = JSON.createObjectNode();
                for (String field : List.of("receiptId", "messageId", "contentRevision", "bodySha256")) proof.set(field, message.get(field));
                proof.set("utf8Bytes", message.get("totalBytes")); proofs.add(proof);
            }
            return reader.pageAck(context, SNAPSHOT, READER, PAGE, proofs);
        }
        ObjectNode partAck(ObjectNode part) {
            ObjectNode proof = JSON.createObjectNode();
            for (String field : List.of("receiptId", "startByte", "endByte", "partBytes", "contentSha256")) proof.set(field, part.get(field));
            return proof;
        }
        WorkbenchResourceGuard.Context attempt(String attempt, String projectionId, String partition) {
            ObjectNode projection = context.projection().deepCopy().put("projectionId", projectionId).put("authorizationPartitionHash", partition);
            projections.put(projectionId, projection.deepCopy());
            var old = context.caller();
            return new WorkbenchResourceGuard.Context("data", new WorkbenchDtos.ActualCaller(old.actorUserId(), old.traceId(), old.sessionId(), old.runId(), attempt, old.agentId(), old.nodeId(), old.scope()),
                    context.parent(), context.authority(), projection, context.policy());
        }

        List<Map<String, Object>> factRows(String query, Object[] p) {
            if (query.contains("FROM message_author_metadata")) return authors.values().stream()
                    .filter(r -> Arrays.asList(p).contains(r.get("message_id"))).toList();
            if (query.contains("FROM agent_actors")) return actors.values().stream()
                    .filter(r -> Arrays.asList(p).contains(r.get("chat_id")) && Arrays.asList(p).contains(r.get("id"))).toList();
            if (!query.contains("FROM messages m")) throw new AssertionError(query);
            List<Map<String, Object>> rows = new ArrayList<>(messages.values().stream().filter(r -> Objects.equals(r.get("chat_id"), p[0])).toList());
            if (query.contains("m.id IN (")) {
                rows.removeIf(r -> !Arrays.asList(p).subList(1, p.length).contains(r.get("id")));
            } else if (query.contains("m.id=?")) {
                rows.removeIf(r -> !Objects.equals(r.get("id"), p[1]) || ((Number) r.get("id")).longValue() > ((Number) p[2]).longValue());
            } else if (query.contains("m.id>?")) {
                rows.removeIf(r -> ((Number) r.get("id")).longValue() <= ((Number) p[1]).longValue() || ((Number) r.get("id")).longValue() > ((Number) p[2]).longValue());
            } else {
                rows.removeIf(r -> ((Number) r.get("id")).longValue() > ((Number) p[1]).longValue() || Boolean.TRUE.equals(r.get("recalled"))
                        || !Set.of("text", "emoji").contains(r.get("message_type")) || !Boolean.TRUE.equals(r.get("has_body")));
            }
            rows.sort(Comparator.comparingLong(r -> ((Number) r.get("id")).longValue()));
            if (query.contains("DESC")) java.util.Collections.reverse(rows);
            if (query.contains("LIMIT ?")) return rows.subList(0, Math.min(rows.size(), ((Number) p[p.length - 1]).intValue()));
            return rows;
        }
        Map<String, Object> stateRow(String query, Object[] p) throws Exception {
            reads.add(query);
            if (query.contains("agent_workbench_page_receipt")) return pages.containsKey(p[1]) ? row("metadata_json", JSON.writeValueAsString(pages.get(p[1]))) : null;
            if (query.contains("agent_workbench_read_token")) return tokens.get(p[0]);
            if (query.contains("agent_workbench_part_receipt")) {
                if (query.contains("receipt_id=?")) return parts.get(p[0]);
                return parts.values().stream().filter(r -> Objects.equals(r.get("reader_id"), p[0]) && Objects.equals(r.get("page_request_id"), p[1])
                        && (!query.contains("start_byte=?") || Objects.equals(r.get("start_byte"), p[2]))).findFirst().orElse(null);
            }
            if (query.contains("agent_workbench_scan_receipt")) return scans.get(p[0]);
            if (query.contains("agent_workbench_read_state")) return states.containsKey(READER) ? row("metadata_json", JSON.writeValueAsString(states.get(READER)), "reader_id", READER) : null;
            if (query.contains("agent_workbench_input_verification")) {
                if (query.contains("WHERE run_id=?")) return inputs.values().stream().filter(r -> Objects.equals(r.get("run_id"), p[0])
                        && Objects.equals(r.get("attempt_id"), p[1]) && Objects.equals(r.get("summary_node_id"), p[2]) && Objects.equals(r.get("step_id"), p[3])
                        && Objects.equals(r.get("input_hash"), p[4])).findFirst().orElse(null);
                return inputs.get(p[0]);
            }
            if (query.contains("agent_workbench_node_projection")) {
                ObjectNode projection = projections.get(p[0]);
                return projection == null ? null : row("corpus_view_id", "cv_1", "metadata_json", JSON.writeValueAsString(projection),
                        "owned_node_json", input == null ? "{}" : JSON.writeValueAsString(input.node),
                        "safe_runtime_json", input == null ? "{}" : JSON.writeValueAsString(input.semantic));
            }
            if (query.contains("agent_workbench_summary_node")) return input == null ? null : input.unitRow();
            if (query.contains("agent_fact_chunk_catalog")) return row("chat_id", 12L);
            if (query.contains("agent_fact_chunk_piece")) return row("piece_id", "piece_1");
            if (query.contains("agent_workbench_snapshot")) return row("snapshot_id", SNAPSHOT, "snapshot_seq", 1L, "chat_id", 12L);
            if (query.contains("agent_fact_chat_versions")) return row("chat_id", 12L);
            if (query.contains("agent_workbench_manifest")) return row("manifest_id", "mf_1", "metadata_json", JSON.writeValueAsString(manifest));
            if (query.contains("agent_workbench_lease")) return row("lease_id", "lease_1", "holder_id", "holder_1");
            return null;
        }
        List<Map<String, Object>> stateRows(String query, Object[] p) throws Exception {
            reads.add(query);
            if (query.contains("agent_workbench_page_receipt")) {
                List<Map<String, Object>> result = new ArrayList<>();
                for (ObjectNode page : pages.values()) result.add(row("reader_id", page.path("readerId").asText(), "snapshot_seq", page.path("snapshotSeq").asLong(), "metadata_json", JSON.writeValueAsString(page)));
                return result;
            }
            if (query.contains("agent_workbench_scan_receipt")) return new ArrayList<>(scans.values());
            if (query.contains("agent_fact_chunk_piece_source") && input != null) {
                List<Map<String, Object>> result = new ArrayList<>(); int index = 0;
                for (var raw : input.definition.path("rawSourceBindings")) {
                    var ref = raw.get("source");
                    result.add(row("source_ordinal", (long) index++, "chat_id", 12L, "message_id", ref.path("messageId").asLong(),
                            "content_revision", ref.path("contentRevision").asLong(), "body_sha256", ref.path("bodySha256").asText(),
                            "start_byte", ref.path("startByte").asLong(), "end_byte", ref.path("endByte").asLong(), "total_bytes", ref.path("endByte").asLong()));
                }
                return result;
            }
            return List.of();
        }
        int stateWrite(String query, Object[] p) throws Exception {
            writes.add(query);
            if (query.startsWith("INSERT INTO agent_workbench_read_state")) {
                ObjectNode state = (ObjectNode) JSON.readTree((String) p[p.length - 1]); states.put(state.path("readerId").asText(), state);
            } else if (query.startsWith("INSERT INTO agent_workbench_page_receipt")) {
                ObjectNode page = (ObjectNode) JSON.readTree((String) p[p.length - 1]); pages.put(page.path("pageRequestId").asText(), page);
            } else if (query.startsWith("UPDATE agent_workbench_page_receipt")) {
                ObjectNode page = (ObjectNode) JSON.readTree((String) p[2]); pages.put(page.path("pageRequestId").asText(), page);
            } else if (query.startsWith("INSERT INTO agent_workbench_read_token")) {
                tokens.put((String) p[0], row("token_id", p[0], "actor_user_id", p[1], "manifest_id", p[2], "snapshot_id", p[3], "reader_id", p[4],
                        "page_request_id", p[5], "kind", p[6], "expected_start", p[7], "after_position", p[8], "required_proof_id", p[9], "expired", false, "metadata_json", p[10]));
            } else if (query.startsWith("INSERT INTO agent_workbench_part_receipt")) {
                String[] fields = {"receipt_id", "reader_id", "page_request_id", "snapshot_id", "message_id", "content_revision", "body_sha256", "start_byte", "end_byte", "part_bytes", "content_sha256", "max_bytes", "next_token_id"};
                Map<String, Object> part = new LinkedHashMap<>(); for (int i = 0; i < fields.length; i++) part.put(fields[i], p[i]);
                part.put("state", "issued"); parts.put((String) p[0], part);
            } else if (query.startsWith("UPDATE agent_workbench_part_receipt SET state='acked'")) {
                parts.get(p[0]).put("state", "acked");
            } else if (query.startsWith("UPDATE agent_workbench_part_receipt SET ack_response_json")) {
                parts.get(p[1]).put("ack_response_json", p[0]);
            } else if (query.startsWith("INSERT INTO agent_workbench_scan_receipt")) {
                scans.put((String) p[0], row("scan_id", p[0], "reader_id", p[1], "snapshot_id", p[2], "last_id", p[4], "visited_id_hash", p[5], "counts_json", p[6], "terminal", p[7], "mutation_version", p[8], "scan_boundary_hash", p[9]));
            } else if (query.startsWith("INSERT INTO agent_workbench_input_verification")) {
                String[] fields = {"verification_id", "manifest_id", "actor_user_id", "run_id", "attempt_id", "runtime_node_id", "summary_node_id", "unit_route_hash", "unit_parent_bindings_hash", "step_id", "job_step_seq", "input_hash", "input_proof_digest", "receipt_json", "step_context_json", "cache_identity_json", "stable_source_refs_json", "source_reader_id", "source_snapshot_id"};
                Map<String, Object> saved = new LinkedHashMap<>(); for (int i = 0; i < fields.length; i++) saved.put(fields[i], p[i]); inputs.put((String) p[0], saved);
            } else if (query.startsWith("UPDATE agent_workbench_summary_node SET state='input_bound'")) {
                input.unit.put("state", "input_bound").put("inputHash", (String) p[0]).put("originalInputVerificationId", (String) p[1]);
            }
            return 1;
        }
    }

    private static final class InputFixture {
        final Fixture f;
        final TaskSemanticMapper tasks;
        final WorkbenchCrypto crypto;
        final SummaryUnitDagOwner units = mock(SummaryUnitDagOwner.class);
        final SummaryResultMetadataVerifier metadata = mock(SummaryResultMetadataVerifier.class);
        final WorkbenchRuntimePorts.RoleResolver role = mock(WorkbenchRuntimePorts.RoleResolver.class);
        final WorkbenchRuntimePorts.StepEvidence step = mock(WorkbenchRuntimePorts.StepEvidence.class);
        final ObjectNode node, definition, unit, semantic, resolved;
        final WorkbenchInputSemanticVerifier verifier;
        final List<Long> ids;
        final String route;

        @SuppressWarnings("unchecked")
        InputFixture(Fixture f, List<Long> ids) throws Exception {
            this.f = f; this.ids = List.copyOf(ids); f.input = this; tasks = new TaskSemanticMapper(f.db);
            crypto = new WorkbenchCrypto("synthetic-typed-test-token", "synthetic-typed-test-secret", f.db, f.manager);
            ObjectNode config = JSON.createObjectNode().put("configSchemaVersion", "wb-safe-config-v1").put("taskSchemaVersion", "wb-task-2")
                    .put("promptVersion", "wb-prompt-1").put("pieceInstructionVersion", "wb-piece-render-v2").put("outputSchemaVersion", "wb-summary-1")
                    .put("outputLanguage", "auto").put("visibilityPolicyVersion", "wb-visible-text-v1").put("outputLimitPolicyVersion", "wb-output-limit-v1");
            config.put("configHash", CanonicalJsonV3.hash(config)); f.context.authority().set("configRef", config);
            ObjectNode options = JSON.createObjectNode().put("visibility", "PRIVATE_ONLY").put("maxOutputTokens", 512).put("temperature", 0.2)
                    .put("maxIterations", 6).put("collaborationEnabled", false).put("webSearchEnabled", false);
            ObjectNode task = JSON.createObjectNode().put("requestSchemaVersion", "wb-task-request-v1").put("operationType", "ASSISTANT_CHAT")
                    .put("historyMode", "day7").put("mediaPolicy", "metadata_only");
            task.putArray("goals").add("summary"); task.set("options", options); f.context.authority().set("taskRequest", task);
            ObjectNode readScope = WorkbenchBootstrapService.semantic(f.context.caller().scope());
            node = JSON.createObjectNode().put("nodeId", "summary_0").put("role", "summary").put("goal", "Summarize full history")
                    .put("profileId", 11L).put("expectedProfileVersion", 3L).put("required", true);
            node.set("readScope", readScope); node.putArray("parentIds");
            node.putArray("inputRefs").add(JSON.createObjectNode().put("kind", "corpus").set("readScope", readScope))
                    .add(JSON.createObjectNode().put("kind", "user_task").put("taskSha256", WorkbenchCrypto.sha(f.context.authority().path("userInput").asText())));
            node.put("taskInputHash", CanonicalJsonV3.hash(node.get("inputRefs")));
            definition = JSON.createObjectNode().put("routeSchemaVersion", "wb-unit-route-v2").put("logicalNodeId", "summary_0")
                    .put("summaryNodeId", "su_1").put("unitKind", "piece").put("unitRole", "piece").put("catalogId", "catalog_1")
                    .put("unitOrdinal", 0).put("nodeTaskInputHash", node.path("taskInputHash").asText()).put("nodeBindingsHash", "d".repeat(64))
                    .put("outputSchemaVersion", "wb-summary-1").put("exportsCatalog", false).put("exportsLogical", false);
            definition.putArray("parentEdges"); definition.putArray("logicalInputCoverage").add(0).add(1);
            ArrayNode raw = definition.putArray("rawSourceBindings"); int index = 0;
            for (long id : ids) raw.add(JSON.createObjectNode().put("sourceIndex", index++).put("logicalInputRefIndex", 0).set("source", f.ref(id)));
            ObjectNode seed = definition.deepCopy(); seed.remove("summaryNodeId"); definition.put("summaryNodeId", "su_" + CanonicalJsonV3.hash(seed).substring(0, 32));
            ObjectNode routeIdentity = JSON.createObjectNode().put("routeVersion", 2).put("actorUserId", 7L).put("sessionId", "session_1")
                    .put("runId", "run_1").put("manifestId", "mf_1").put("corpusViewId", "cv_1").put("summaryIdentityHash", "e".repeat(64))
                    .put("nodeTaskInputHash", node.path("taskInputHash").asText()).put("unitDefinitionHash", CanonicalJsonV3.hash(definition));
            route = CanonicalJsonV3.hash(routeIdentity);
            unit = definition.deepCopy().put("unitRouteHash", route).put("unitDefinitionHash", CanonicalJsonV3.hash(definition))
                    .put("corpusViewId", "cv_1").put("summaryIdentityHash", "e".repeat(64)).put("nodeVersion", 1).put("state", "route_pending")
                    .putNull("inputHash").putNull("originalInputVerificationId");
            when(units.resolveUnit(any(), eq(unit.path("summaryNodeId").asText()), eq(route))).thenReturn(unit);
            when(units.ownedLogical(any())).thenReturn(node);
            when(units.parents(any(), eq(unit))).thenReturn(JSON.createArrayNode());
            when(units.routeBinding(any(), eq(unit))).thenReturn(JSON.createObjectNode());
            String prompt = "Synthetic owned prompt";
            ArrayNode skills = JSON.createArrayNode(); ObjectNode settings = JSON.createObjectNode().put("temperature", 0.2);
            var fixed = tasks.buildFixedFrame(f.context.authority(), node, config, prompt, skills, "data");
            AgentProviderService providers = mock(AgentProviderService.class);
            when(providers.resolveForRequest(7L, 50L)).thenReturn(java.util.Optional.of(new AgentProviderService.ResolvedProvider(
                    50L, "openai-compatible", "Synthetic", "https://synthetic.invalid/v1", "gpt-synthetic", "synthetic-test-key")));
            when(providers.catalog(7L, 50L)).thenReturn(JSON.createObjectNode().put("revision", "synthetic-catalog-v1"));
            var budgets = new WorkbenchBudgetMaterialService(providers, new WorkbenchBudgetProperties(16000, 1024, "wb-budget-test-v1"), JSON,
                    Clock.fixed(Instant.ofEpochMilli(NOW), ZoneOffset.UTC));
            ObjectNode budget = budgets.produce(new WorkbenchBudgetMaterialService.BudgetMaterialRequest(7L, "session_1", "run_1", 50L, "11", "3",
                    JSON.getNodeFactory().numberNode(512), fixed.messages(), fixed.tools())).toMetadataJson(JSON);
            String settingsHash = TaskSemanticMapper.modelSettingsBudgetHash(settings, budget.path("semanticBudgetHash").asText());
            semantic = JSON.createObjectNode().put("nodeId", "summary_0").put("role", "summary").put("profileId", 11L).put("profileVersion", 3L)
                    .put("taskInputHash", node.path("taskInputHash").asText()).put("providerId", 50L).put("providerAdapter", "openai-compatible").put("model", "gpt-synthetic")
                    .put("nodePolicyKind", "data").put("actualOutputLimit", 512).put("modelSettingsHash", settingsHash).put("promptSha256", WorkbenchCrypto.sha(prompt))
                    .put("skillsHash", CanonicalJsonV3.hash(skills)).put("toolSchemaHash", CanonicalJsonV3.hash(fixed.tools())).put("configHash", config.path("configHash").asText())
                    .put("outputLimitPolicyVersion", "wb-output-limit-v1");
            semantic.set("modelSettings", settings); semantic.set("budgetMaterial", budget);
            f.manifest.set("budgetMaterials", JSON.createObjectNode().set("summary_0", budget));
            resolved = JSON.createObjectNode();
            for (String field : List.of("nodeId", "taskInputHash", "providerId", "providerAdapter", "model", "profileVersion", "promptSha256", "skillsHash",
                    "configHash", "outputLimitPolicyVersion", "toolSchemaHash", "modelSettingsHash", "actualOutputLimit", "modelSettings")) resolved.set(field, semantic.get(field));
            resolved.put("promptText", prompt); resolved.set("skills", skills);
            when(role.verifyNodeInputs(any(), eq(node), any())).thenReturn(new WorkbenchRuntimePorts.VerifiedNodeInputs(resolved, false, budget,
                    WorkbenchBudgetMaterialValidator.validateStrict(budget), fixed.digest()));
            ObjectProvider<WorkbenchRuntimePorts.RoleResolver> roles = mock(ObjectProvider.class);
            ObjectProvider<WorkbenchRuntimePorts.StepEvidence> steps = mock(ObjectProvider.class);
            when(roles.getIfAvailable()).thenReturn(role); when(steps.getIfAvailable()).thenReturn(step);
            verifier = new WorkbenchInputSemanticVerifier(f.db, f.guard, units, f.reader, f.sources, metadata, tasks, crypto, roles, steps, f.manager);
        }
        ArrayNode raw() { ArrayNode raw = JSON.createArrayNode(); ids.forEach(id -> raw.add(f.ref(id))); return raw; }
        ObjectNode expectedFrame(boolean typed) {
            var mapped = tasks.fromOwnedRequestNodeAndUnit(f.context.authority(), node, unit, (ObjectNode) f.context.authority().get("configRef"));
            ObjectNode frame = JSON.createObjectNode().put("frameSchemaVersion", typed ? "wb-input-frame-v3" : "wb-input-frame-v2");
            frame.set("unitKind", unit.get("unitKind")); frame.set("unitRole", unit.get("unitRole")); frame.set("task", mapped.task());
            frame.put("systemPromptSha256", WorkbenchCrypto.sha(tasks.systemText(resolved)));
            frame.put("pieceInstructionSha256", WorkbenchCrypto.sha(tasks.render(mapped, tasks.descriptor(unit, raw(), JSON.createArrayNode(), 512))));
            ArrayNode ordered = frame.putArray("orderedFacts");
            for (long id : ids.stream().sorted().toList()) {
                var message = f.messages.get(id); ObjectNode fact = f.ref(id);
                fact.put("contentSha256", (String) message.get("body_sha256"));
                Long sender = (Long) message.get("sender_id"); if (sender == null) fact.putNull("senderId"); else fact.put("senderId", sender);
                fact.put("timestampMs", ((LocalDateTime) message.get("created_at")).toInstant(ZoneOffset.UTC).toEpochMilli());
                String name = (String) message.get("sender_name"); fact.put("senderNameSha256", WorkbenchCrypto.sha(name == null ? "" : name));
                if (typed) {
                    String actor = sender == null ? (String) f.authors.get(id).get("author_id") : sender.toString();
                    fact.set("author", JSON.createObjectNode().put("type", sender == null ? "AGENT" : "USER").put("id", actor));
                    String display = sender == null ? (String) f.actors.get(actor).get("display_name") : name;
                    fact.put("authorDisplayNameSha256", WorkbenchCrypto.sha(display == null ? "" : display));
                }
                ordered.add(fact);
            }
            frame.putArray("orderedParentSummaries"); frame.set("toolSchemaHash", resolved.get("toolSchemaHash")); frame.set("modelSettings", semantic.get("modelSettings"));
            frame.put("actualOutputLimit", 512); frame.set("effectiveScopeIdentity", node.get("readScope")); frame.set("mediaPolicy", mapped.params().get("mediaPolicy")); frame.set("language", mapped.params().get("language"));
            return frame;
        }
        ObjectNode request(boolean typed) {
            var mapped = tasks.fromOwnedRequestNodeAndUnit(f.context.authority(), node, unit, (ObjectNode) f.context.authority().get("configRef"));
            ObjectNode frame = expectedFrame(typed);
            ObjectNode proof = JSON.createObjectNode().put("proofSchemaVersion", typed ? "wb-input-proof-v4" : "wb-input-proof-v3")
                    .put("unitRouteHash", route).put("unitParentBindingsHash", CanonicalJsonV3.hash(JSON.createArrayNode()));
            proof.set("safeTaskParams", mapped.params()); proof.set("userTaskSha256", mapped.task().get("userTaskSha256"));
            ObjectNode goal = JSON.createObjectNode(); goal.set("goal", node.get("goal")); goal.set("params", mapped.params());
            proof.put("goalAndParamsHash", CanonicalJsonV3.hash(goal)); proof.set("systemPromptSha256", frame.get("systemPromptSha256"));
            proof.put("pieceInstructionVersion", "wb-piece-render-v2"); proof.set("pieceInstructionSha256", frame.get("pieceInstructionSha256"));
            proof.set("toolSchemaHash", resolved.get("toolSchemaHash")); proof.set("modelSettingsHash", resolved.get("modelSettingsHash")); proof.put("actualOutputLimit", 512);
            ArrayNode indexes = proof.putArray("orderedSourceIndexes"); ids.stream().sorted().forEach(id -> indexes.add(ids.indexOf(id)));
            proof.putArray("orderedParents"); proof.put("modelInputSemanticHash", CanonicalJsonV3.hash(frame));
            ObjectNode request = JSON.createObjectNode().put("verificationPhase", "dispatch").putNull("originalInputVerificationId").put("unitKind", "piece")
                    .put("summaryNodeId", unit.path("summaryNodeId").asText()).put("unitRouteHash", route).put("readerId", READER);
            request.set("sourceMembers", raw()); request.putArray("parentResultBindings"); request.set("inputSemanticProof", proof);
            request.set("stepContext", JSON.createObjectNode().put("jobStepSeq", 1).put("stepId", "step_1").put("nodeId", "summary_0").put("entryPhase", "summary_unit")
                    .put("inputVersion", route).put("entryAttemptId", "att_1").put("epoch", 1));
            return request;
        }
        Map<String, Object> unitRow() throws Exception {
            return row("corpus_view_id", "cv_1", "summary_identity_hash", unit.path("summaryIdentityHash").asText(), "summary_node_id", unit.path("summaryNodeId").asText(),
                    "runtime_node_id", "summary_0", "unit_route_hash", route, "input_hash", unit.hasNonNull("inputHash") ? unit.path("inputHash").asText() : null,
                    "original_input_verification_id", unit.hasNonNull("originalInputVerificationId") ? unit.path("originalInputVerificationId").asText() : null,
                    "state", unit.path("state").asText(), "unit_definition_json", JSON.writeValueAsString(definition), "unit_definition_hash", CanonicalJsonV3.hash(definition));
        }
        ObjectNode cacheEnvelope(ObjectNode request) throws Exception {
            var saved = f.inputs.get(unit.path("originalInputVerificationId").asText());
            ObjectNode identity = (ObjectNode) JSON.readTree((String) saved.get("cache_identity_json"));
            ObjectNode envelope = JSON.createObjectNode().put("environmentId", "env_1").put("cacheKey", CanonicalJsonV3.hash(identity)).put("unitRouteHash", route)
                    .put("readerId", READER).put("leaseId", "lease_1").put("ownerToken", "synthetic-holder-token").put("holderId", "holder_1");
            envelope.set("cacheIdentity", identity); envelope.set("inputSemanticProof", request.get("inputSemanticProof")); envelope.putArray("parentResultBindings"); return envelope;
        }
        @SuppressWarnings("unchecked")
        WorkbenchCacheService cache() {
            ObjectProvider<WorkbenchRuntimePorts.ReplayAuthorizer> replay = mock(ObjectProvider.class);
            return new WorkbenchCacheService(f.db, f.guard, verifier, units, metadata, mock(WorkbenchQuotaService.class), mock(WorkbenchLeaseService.class),
                    mock(WorkbenchOperationOwner.class), mock(WorkbenchSummaryPayload.class), f.sources, f.reader, crypto, mock(WorkbenchLedgerRpc.class), replay, f.manager);
        }
    }
}
