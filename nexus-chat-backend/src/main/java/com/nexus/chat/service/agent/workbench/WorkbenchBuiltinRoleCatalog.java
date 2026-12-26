package com.nexus.chat.service.agent.workbench;

import java.util.Map;

/**
 * Server-owned, explicitly versioned catalog for built-in workbench roles
 * when a node does not bind a custom {@code agent_role_profiles} row.
 *
 * <p>Provides stable server-owned profile identifiers and versions for budget
 * provenance without fabricating numeric user profile IDs or mutating nullable
 * wire {@code profileId}/{@code profileVersion} fields.
 */
public final class WorkbenchBuiltinRoleCatalog {
    public static final String CATALOG_VERSION = "wb-role-catalog-v1";
    public static final String BUILTIN_PROFILE_VERSION = "builtin-v1";

    public record BuiltinRole(
            String catalogVersion,
            String builtinProfileId,
            String builtinProfileVersion,
            String role,
            String systemPrompt) {}

    private static final BuiltinRole SYSTEM_PLANNER = new BuiltinRole(
            CATALOG_VERSION,
            "builtin:system:planner",
            BUILTIN_PROFILE_VERSION,
            "planner",
            "Workbench system planner baseline instructions.");

    private static final Map<String, BuiltinRole> LOGICAL_ROLES = Map.of(
            "fact", new BuiltinRole(CATALOG_VERSION, "builtin:logical:fact", BUILTIN_PROFILE_VERSION,
                    "fact", "Workbench fact extraction baseline instructions."),
            "summary", new BuiltinRole(CATALOG_VERSION, "builtin:logical:summary", BUILTIN_PROFILE_VERSION,
                    "summary", "Workbench summary synthesis baseline instructions."),
            "todo", new BuiltinRole(CATALOG_VERSION, "builtin:logical:todo", BUILTIN_PROFILE_VERSION,
                    "todo", "Workbench todo extraction baseline instructions."),
            "reply", new BuiltinRole(CATALOG_VERSION, "builtin:logical:reply", BUILTIN_PROFILE_VERSION,
                    "reply", "Workbench reply drafting baseline instructions."),
            "review", new BuiltinRole(CATALOG_VERSION, "builtin:logical:review", BUILTIN_PROFILE_VERSION,
                    "review", "Workbench review baseline instructions."),
            "synth", new BuiltinRole(CATALOG_VERSION, "builtin:logical:synth", BUILTIN_PROFILE_VERSION,
                    "synth", "Workbench final synthesis baseline instructions."));

    private WorkbenchBuiltinRoleCatalog() {}

    public static BuiltinRole require(String catalogVersion, String phase, String role) {
        if (!CATALOG_VERSION.equals(catalogVersion) || phase == null || role == null) {
            throw WorkbenchException.fail("bad_plan_node");
        }
        if ("system".equals(phase)) {
            if (!"planner".equals(role)) {
                throw WorkbenchException.fail("bad_plan_node");
            }
            return SYSTEM_PLANNER;
        }
        if ("logical".equals(phase)) {
            BuiltinRole entry = LOGICAL_ROLES.get(role);
            if (entry == null) {
                throw WorkbenchException.fail("bad_plan_node");
            }
            return entry;
        }
        throw WorkbenchException.fail("bad_plan_node");
    }

    public static BuiltinRole requireForNodeRole(String role) {
        if ("planner".equals(role)) {
            return SYSTEM_PLANNER;
        }
        BuiltinRole entry = role == null ? null : LOGICAL_ROLES.get(role);
        if (entry == null) {
            throw WorkbenchException.fail("task_params_mismatch");
        }
        return entry;
    }
}
