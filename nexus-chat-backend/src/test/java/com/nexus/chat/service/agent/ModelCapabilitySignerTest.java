package com.nexus.chat.service.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.nexus.chat.dto.agent.AgentProviderDtos;
import com.nexus.chat.exception.agent.AgentException;
import com.nexus.chat.model.ModelCredential;
import com.nexus.chat.repository.ModelCredentialRepository;
import com.nexus.chat.service.CompanionCryptoService;
import com.nexus.chat.util.CredentialAddressPolicy;
import com.nexus.chat.util.ModelEndpointGuard;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Synthetic isolated source regressions; this batch does not compile/run them or call any server. */
class ModelCapabilitySignerTest {
    private static final String SECRET = "synthetic-signing-secret";
    private static final String MODEL = "synthetic-model-30";
    private static final String KEY = "fixture-only-30";
    private static final String BODY = "{\"options\":{\"reasoningEffort\":\"max\"},\"providerId\":31}";
    private static final String REVISION = "0".repeat(64);
    private final ObjectMapper json = new ObjectMapper();

    private AgentProviderService.ResolvedProvider channel(List<String> levels) {
        return new AgentProviderService.ResolvedProvider(31L, "anthropic", "Synthetic", "https://synthetic.invalid/v1",
                MODEL, KEY, REVISION, new AgentProviderDtos.ReasoningCapability(MODEL, levels, "provider_reported"));
    }

    private static String sha(String text) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
    }

    private static String mac(String payload) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return HexFormat.of().formatHex(mac.doFinal(payload.getBytes(StandardCharsets.UTF_8)));
    }

    private static String payload(HttpHeaders headers, String body) throws Exception {
        String value = headers.getFirst("X-Internal-Timestamp") + "." + headers.getFirst("X-Internal-Nonce") + "." + sha(body);
        if (headers.containsKey("X-Model-Provider")) {
            value += "." + sha(String.join("|", headers.getFirst("X-Model-Provider"), headers.getFirst("X-Model-Base-URL"),
                    headers.getFirst("X-Model-Name"), headers.getFirst("X-Model-Api-Key")));
        }
        if (headers.containsKey("X-Model-Capabilities")) {
            value += "." + sha(InternalRequestSigner.capabilitySignatureContext(headers.getFirst("X-Internal-Service"),
                    headers.getFirst("X-Actor-User-Id"), headers.getFirst("X-Trace-Id"), headers.getFirst("X-Model-Capabilities")));
        }
        return value;
    }

    @Test
    void absentMetadataRetainsLegacyHeadersAndExactFourFieldSignature() throws Exception {
        var legacy = new AgentProviderService.ResolvedProvider(31L, "anthropic", "Synthetic", "https://synthetic.invalid/v1", MODEL, KEY);
        HttpHeaders headers = InternalRequestSigner.headers(SECRET, 7, "synthetic-trace", BODY, legacy);
        assertFalse(headers.containsKey("X-Model-Capabilities"));
        assertEquals(mac(payload(headers, BODY)), headers.getFirst("X-Internal-Signature"));
        HttpHeaders noProvider = InternalRequestSigner.headers(SECRET, 7, "synthetic-trace", BODY, null);
        assertFalse(noProvider.containsKey("X-Model-Provider"));
        assertEquals(mac(payload(noProvider, BODY)), noProvider.getFirst("X-Internal-Signature"));
        String fixed = "1700000000000.synthetic-nonce." + sha(BODY) + "." +
                sha("anthropic|https://synthetic.invalid/v1|" + MODEL + "|" + Base64.getEncoder().encodeToString(KEY.getBytes(StandardCharsets.UTF_8)));
        assertEquals("6cecb7517ec2fcfb09ab6fbdb8fe45a29d23bf1c17b93c6a33123d9d78c36415", mac(fixed));
    }

    @Test
    void javaPythonCanonicalAndMetadataEncodingShareFixedVector() throws Exception {
        var cfg = channel(List.of("max", "low"));
        String encoded = InternalRequestSigner.encodeCapability(cfg);
        String expectedJson = "{\"providerId\":31,\"revision\":\"" + REVISION + "\",\"model\":\"" + MODEL +
                "\",\"source\":\"provider_reported\",\"supportedReasoningEfforts\":[\"low\",\"max\"]}";
        assertEquals(Base64.getEncoder().encodeToString(expectedJson.getBytes(StandardCharsets.UTF_8)), encoded);
        String canonical = InternalRequestSigner.capabilitySignatureContext("nexus-chat-backend", "7", "synthetic-trace", encoded);
        assertEquals("model-capability-v1|" + Base64.getEncoder().encodeToString("nexus-chat-backend".getBytes(StandardCharsets.UTF_8)) +
                "|7|" + Base64.getEncoder().encodeToString("synthetic-trace".getBytes(StandardCharsets.UTF_8)) + "|" + encoded, canonical);
        String fixed = "1700000000000.synthetic-nonce." + sha(BODY) + "." +
                sha("anthropic|https://synthetic.invalid/v1|" + MODEL + "|" + Base64.getEncoder().encodeToString(KEY.getBytes(StandardCharsets.UTF_8))) +
                "." + sha(canonical);
        assertEquals("681190ae8eefe0790689a357afed48b56ebf1fa6d6230b0aaffcf3a32cb6ce41", mac(fixed));
    }

    @Test
    void metadataActorTraceProviderAndBodyChangesCannotUseOriginalSignature() throws Exception {
        HttpHeaders original = InternalRequestSigner.headers(SECRET, 7, "synthetic-trace", BODY, channel(List.of("low", "max")));
        String signature = original.getFirst("X-Internal-Signature");
        assertEquals(mac(payload(original, BODY)), signature);
        for (String header : List.of("X-Actor-User-Id", "X-Trace-Id", "X-Model-Provider", "X-Model-Base-URL", "X-Model-Name", "X-Model-Api-Key")) {
            HttpHeaders changed = new HttpHeaders();
            changed.putAll(original);
            changed.set(header, original.getFirst(header) + "-synthetic-change");
            assertNotEquals(signature, mac(payload(changed, BODY)));
        }
        HttpHeaders changed = new HttpHeaders();
        changed.putAll(original);
        changed.set("X-Model-Capabilities", InternalRequestSigner.encodeCapability(channel(List.of("high"))));
        assertNotEquals(signature, mac(payload(changed, BODY)));
        assertNotEquals(signature, mac(payload(original, BODY + " ")));
        changed.remove("X-Model-Capabilities");
        assertNotEquals(signature, mac(payload(changed, BODY))); // no downgrade/fallback verification
    }

    @Test
    void signerRejectsWrongModelMissingRevisionAndUnverifiedVendor() {
        var cap = new AgentProviderDtos.ReasoningCapability(MODEL, List.of("max"), "provider_reported");
        for (var cfg : List.of(
                new AgentProviderService.ResolvedProvider(31L, "anthropic", "Synthetic", null, "synthetic-other", KEY, REVISION, cap),
                new AgentProviderService.ResolvedProvider(31L, "anthropic", "Synthetic", null, MODEL, KEY, null, cap),
                new AgentProviderService.ResolvedProvider(31L, "openai", "Synthetic", null, MODEL, KEY, REVISION, cap))) {
            IllegalArgumentException error = assertThrows(IllegalArgumentException.class, () -> InternalRequestSigner.encodeCapability(cfg));
            assertEquals("Invalid model capability context", error.getMessage());
            assertFalse(error.getMessage().contains(KEY));
        }
    }

    private ModelCredential ownedModel(String model) {
        var row = new ModelCredential();
        row.setId(31L); row.setUserId(7L); row.setProvider("anthropic"); row.setVendor("anthropic"); row.setApiFormat("anthropic");
        row.setPurpose("chat"); row.setDefaultModel(model); row.setBaseUrl("https://synthetic.invalid/v1");
        row.setApiKeyEncrypted("synthetic-encrypted");
        return row;
    }

    private ObjectNode catalogue(String model, String capabilityModel) {
        ObjectNode response = json.createObjectNode().put("status", "ready");
        ObjectNode row = response.putArray("models").addObject().put("id", model);
        var declaration = row.putObject("reasoningCapability").put("model", capabilityModel).put("source", "provider_reported");
        declaration.putArray("supportedReasoningEfforts").add("low").add("max");
        declaration.putArray("unreportedReasoningEfforts").add("xhigh");
        return response;
    }

    private AgentProviderService service(ModelCredentialRepository repository, PythonModelGateway gateway) {
        var crypto = mock(CompanionCryptoService.class);
        when(crypto.decrypt("synthetic-encrypted")).thenReturn(KEY);
        return new AgentProviderService(repository, crypto, json, mock(ModelEndpointGuard.class), gateway, mock(CredentialAddressPolicy.class));
    }

    @Test
    void actualOwnedCatalogProducerCarriesSelectedModelAndRevision() {
        var repository = mock(ModelCredentialRepository.class);
        var gateway = mock(PythonModelGateway.class);
        when(repository.findByIdAndUserId(31L, 7L)).thenReturn(Optional.of(ownedModel(MODEL)));
        var service = service(repository, gateway);
        var selected = service.resolveForRequest(7L, 31L).orElseThrow();
        assertNull(selected.reasoningCapability());
        when(gateway.catalog(7, selected, "chat")).thenReturn(catalogue(MODEL, MODEL));
        var resolved = service.withReasoningCapability(7L, selected);
        assertEquals(selected.revision(), resolved.revision());
        assertEquals(List.of("low", "max"), resolved.reasoningCapability().supportedReasoningEfforts());
        assertEquals(MODEL, resolved.reasoningCapability().model());
        assertEquals(List.of("xhigh"), resolved.reasoningCapability().unreportedReasoningEfforts());
        assertTrue(new String(Base64.getDecoder().decode(InternalRequestSigner.encodeCapability(resolved)), StandardCharsets.UTF_8)
                .contains("\"unreportedReasoningEfforts\":[\"xhigh\"]"));
        verify(gateway, times(1)).catalog(7, selected, "chat");
        assertFalse(resolved.toString().contains(KEY));
        assertFalse(resolved.toString().contains("synthetic.invalid"));
    }

    @Test
    void modelBindingAndConfigurationChangesRejectWithoutFallback() {
        var repository = mock(ModelCredentialRepository.class);
        var gateway = mock(PythonModelGateway.class);
        when(repository.findByIdAndUserId(31L, 7L)).thenReturn(Optional.of(ownedModel(MODEL)));
        var service = service(repository, gateway);
        var selected = service.resolveForRequest(7L, 31L).orElseThrow();
        when(gateway.catalog(7, selected, "chat")).thenReturn(catalogue(MODEL, "synthetic-other"));
        AgentException bad = assertThrows(AgentException.class, () -> service.withReasoningCapability(7L, selected));
        assertEquals("Selected model capability report is invalid", bad.getMessage());
        when(gateway.catalog(7, selected, "chat")).thenReturn(catalogue(MODEL, MODEL));
        when(repository.findByIdAndUserId(31L, 7L)).thenReturn(Optional.of(ownedModel(MODEL)), Optional.of(ownedModel("synthetic-other")));
        AgentException changed = assertThrows(AgentException.class, () -> service.withReasoningCapability(7L, selected));
        assertEquals("Selected channel changed while obtaining model capability", changed.getMessage());
        assertFalse(changed.getMessage().contains(KEY));
    }

    @Test
    void unreportedOtherVendorAndMissingSelectedModelCannotManufactureSupport() {
        var repository = mock(ModelCredentialRepository.class);
        var gateway = mock(PythonModelGateway.class);
        ModelCredential row = ownedModel(MODEL);
        row.setProvider("openai"); row.setVendor("openai"); row.setApiFormat("openai-compatible");
        when(repository.findByIdAndUserId(31L, 7L)).thenReturn(Optional.of(row));
        var service = service(repository, gateway);
        var selected = service.resolveForRequest(7L, 31L).orElseThrow();
        assertNull(service.withReasoningCapability(7L, selected).reasoningCapability());
        verifyNoInteractions(gateway);
        row.setProvider("anthropic"); row.setVendor("anthropic"); row.setApiFormat("anthropic");
        var nativeChannel = service.resolveForRequest(7L, 31L).orElseThrow();
        when(gateway.catalog(7, nativeChannel, "chat")).thenReturn(catalogue("synthetic-other", "synthetic-other"));
        assertNull(service.withReasoningCapability(7L, nativeChannel).reasoningCapability());
    }

    @Test
    void declarationsAreFiniteImmutableAndNeverAnUnsignedRequestField() {
        var cap = new AgentProviderDtos.ReasoningCapability(MODEL, List.of("max"), "provider_reported");
        assertThrows(UnsupportedOperationException.class, () -> cap.supportedReasoningEfforts().add("high"));
        for (String source : List.of("not_reported", "account_model_declaration", "model_name")) {
            assertThrows(IllegalArgumentException.class, () -> new AgentProviderDtos.ReasoningCapability(MODEL, List.of("max"), source));
        }
        assertThrows(IllegalArgumentException.class, () -> new AgentProviderDtos.ReasoningCapability(MODEL, List.of("none"), "provider_reported"));
        assertThrows(IllegalArgumentException.class, () -> new AgentProviderDtos.ReasoningCapability(MODEL, List.of("max", "max"), "provider_reported"));
        assertThrows(IllegalArgumentException.class, () -> new AgentProviderDtos.ReasoningCapability(MODEL, List.of("xhigh"), "provider_reported", List.of("xhigh")));
        assertThrows(IllegalArgumentException.class, () -> new AgentProviderDtos.ReasoningCapability(MODEL, List.of("max"), "provider_reported", List.of("high")));
        assertFalse(java.util.Arrays.stream(AgentProviderDtos.UpsertProviderRequest.class.getDeclaredFields())
                .anyMatch(field -> field.getName().equals("reasoningCapability")));
    }
}
