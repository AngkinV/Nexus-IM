package com.nexus.chat.service.agent.workbench;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.util.regex.Pattern;

/**
 * Explicit workbench budget policy properties.
 *
 * <p>Unconfigured ceilings remain {@code null} (unavailable) and never fall back
 * to 12000/1024 as a model context window.
 */
@Component
@ConfigurationProperties(prefix = "agent.workbench.budget")
public class WorkbenchBudgetProperties {
    public static final int MAX_FINITE_INPUT_TOKENS = 10_000_000;
    public static final int MAX_FINITE_OUTPUT_TOKENS = 1_000_000;
    public static final int MAX_EXPLICIT_POLICY_VERSION_LENGTH = 64;
    public static final int MAX_POLICY_VERSION_LENGTH = 128;
    public static final int MAX_CATALOG_REVISION_LENGTH = 128;
    public static final String CATALOG_ONLY_POLICY_VERSION = "catalog-only";
    public static final String CATALOG_POLICY_VERSION_PREFIX = "catalog:";
    public static final String CATALOG_HASH_POLICY_VERSION_PREFIX = "catalog-sha256:";
    public static final int MAX_INLINE_CATALOG_REVISION_LENGTH =
            MAX_POLICY_VERSION_LENGTH - CATALOG_POLICY_VERSION_PREFIX.length();
    private static final Pattern POLICY_VERSION_PATTERN =
            Pattern.compile("[A-Za-z0-9._:-]{1," + MAX_EXPLICIT_POLICY_VERSION_LENGTH + "}");

    private Integer maxInputEstimateTokens;
    private Integer maxOutputTokens;
    private String policyVersion;

    public WorkbenchBudgetProperties() {}

    public WorkbenchBudgetProperties(Integer maxInputEstimateTokens, Integer maxOutputTokens, String policyVersion) {
        this.maxInputEstimateTokens = maxInputEstimateTokens;
        this.maxOutputTokens = maxOutputTokens;
        this.policyVersion = policyVersion;
    }

    public Integer getMaxInputEstimateTokens() {
        return maxInputEstimateTokens;
    }

    public void setMaxInputEstimateTokens(Integer maxInputEstimateTokens) {
        this.maxInputEstimateTokens = maxInputEstimateTokens;
    }

    public Integer getMaxOutputTokens() {
        return maxOutputTokens;
    }

    public void setMaxOutputTokens(Integer maxOutputTokens) {
        this.maxOutputTokens = maxOutputTokens;
    }

    public String getPolicyVersion() {
        return policyVersion;
    }

    public void setPolicyVersion(String policyVersion) {
        this.policyVersion = policyVersion;
    }

    public Integer validatedMaxInputEstimateTokens() {
        if (maxInputEstimateTokens == null) return null;
        if (maxInputEstimateTokens < 1 || maxInputEstimateTokens > MAX_FINITE_INPUT_TOKENS) {
            throw WorkbenchException.unavailable("reader_config_invalid");
        }
        return maxInputEstimateTokens;
    }

    public Integer validatedMaxOutputTokens() {
        if (maxOutputTokens == null) return null;
        if (maxOutputTokens < 1 || maxOutputTokens > MAX_FINITE_OUTPUT_TOKENS) {
            throw WorkbenchException.unavailable("reader_config_invalid");
        }
        return maxOutputTokens;
    }

    public static boolean isValidExplicitPolicyVersion(String value) {
        return value != null && POLICY_VERSION_PATTERN.matcher(value).matches();
    }

    /**
     * Pure derivation of the catalog-only {@code policyVersion} from a nullable catalog
     * revision, rejecting blank values and lengths above {@code 128} at this entry:
     * {@code null} yields {@code "catalog-only"}, lengths {@code <= 120} keep exact
     * {@code "catalog:" + rev} compatibility, and lengths {@code 121..128} hash the full
     * UTF-8 revision via {@link WorkbenchCrypto#sha}
     * ({@code "catalog-sha256:" + 64-hex}, 79 chars).
     *
     * @throws WorkbenchException if the non-null revision is blank or longer than 128
     */
    public static String deriveCatalogPolicyVersion(String catalogRevision) {
        if (catalogRevision == null) return CATALOG_ONLY_POLICY_VERSION;
        if (catalogRevision.length() > MAX_CATALOG_REVISION_LENGTH || catalogRevision.isBlank()) {
            throw WorkbenchException.fail("task_params_mismatch");
        }
        if (catalogRevision.length() <= MAX_INLINE_CATALOG_REVISION_LENGTH) {
            return CATALOG_POLICY_VERSION_PREFIX + catalogRevision;
        }
        return CATALOG_HASH_POLICY_VERSION_PREFIX + WorkbenchCrypto.sha(catalogRevision);
    }

    public String validatedPolicyVersion() {
        if (policyVersion == null) return null;
        if (!isValidExplicitPolicyVersion(policyVersion)) {
            throw WorkbenchException.unavailable("reader_config_invalid");
        }
        return policyVersion;
    }

    public void validateConfigured() {
        Integer input = validatedMaxInputEstimateTokens();
        Integer output = validatedMaxOutputTokens();
        validatedPolicyVersion();
        if (input != null && output != null && output >= input) {
            throw WorkbenchException.unavailable("reader_config_invalid");
        }
    }
}
