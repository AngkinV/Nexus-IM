package com.nexus.chat.service.agent.workbench;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.nexus.chat.exception.agent.AgentErrorCode;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Raw-request owner checks and owned role-profile/skill reads from actual tables. */
@Service
public final class WorkbenchProfileReader {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Set<String> LOGICAL_ROLES = Set.of("fact", "summary", "todo", "reply", "review", "synth");

    public record OwnedRoleProfile(
            long id,
            long ownerUserId,
            String name,
            String role,
            String systemPrompt,
            List<Long> skillIds,
            Long providerId,
            boolean enabled,
            long version) {}

    public record OwnedSkill(String skillId, long version, String text, String textSha256) {}

    private final JdbcTemplate jdbc;

    public WorkbenchProfileReader(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public void requireEnabledOwner(Long actor, long profileId) {
        var rows = jdbc.queryForList("SELECT id FROM agent_role_profiles WHERE id=? AND owner_user_id=? AND enabled=TRUE", profileId, actor);
        if (rows.size() != 1) throw new WorkbenchException(AgentErrorCode.AGENT_ROLE_40406, "profile_not_found", false);
    }

    /**
     * Reads complete owned/enabled role profile columns from {@code agent_role_profiles}.
     * Missing, foreign, and disabled profiles all return 404 {@code profile_not_found}.
     */
    public OwnedRoleProfile requireOwnedProfile(Long actor, long profileId, Long expectedVersion, String expectedRole) {
        if (actor == null || actor < 1 || profileId < 1) {
            throw new WorkbenchException(AgentErrorCode.AGENT_ROLE_40406, "profile_not_found", false);
        }
        var rows = jdbc.queryForList(
                "SELECT id, owner_user_id, name, role, system_prompt, skill_ids_json, provider_id, enabled, version "
                        + "FROM agent_role_profiles WHERE id=? AND owner_user_id=? AND enabled=TRUE",
                profileId, actor);
        if (rows.size() != 1) {
            throw new WorkbenchException(AgentErrorCode.AGENT_ROLE_40406, "profile_not_found", false);
        }
        Map<String, Object> row = rows.get(0);
        long id = WorkbenchResourceGuard.number(row.get("id"));
        long ownerUserId = WorkbenchResourceGuard.number(row.get("owner_user_id"));
        boolean enabled = WorkbenchResourceGuard.expired(row.get("enabled"));
        if (!enabled || ownerUserId != actor) {
            throw new WorkbenchException(AgentErrorCode.AGENT_ROLE_40406, "profile_not_found", false);
        }
        long version = WorkbenchResourceGuard.number(row.get("version"));
        if (version < 1) {
            throw WorkbenchException.invalid("bad_role_profile");
        }
        if (expectedVersion != null && version != expectedVersion) {
            throw new WorkbenchException(AgentErrorCode.AGENT_ROLE_40905, "profile_version_conflict", false);
        }
        String name = row.get("name") instanceof String s ? s : null;
        String role = row.get("role") instanceof String s ? s : null;
        String prompt = row.get("system_prompt") instanceof String s ? s : null;
        if (name == null || name.isBlank() || name.length() > 64
                || role == null || !LOGICAL_ROLES.contains(role)
                || prompt == null || prompt.length() > 8192) {
            throw WorkbenchException.invalid("bad_role_profile");
        }
        if (expectedRole != null && !expectedRole.equals(role)) {
            throw WorkbenchException.invalid("bad_role_profile");
        }
        List<Long> skillIds = parseSkillIds(row.get("skill_ids_json"));
        Object rawProvider = row.get("provider_id");
        Long providerId = rawProvider == null ? null : WorkbenchResourceGuard.number(rawProvider);
        if (providerId != null && providerId < 1) {
            throw WorkbenchException.invalid("bad_role_profile");
        }
        return new OwnedRoleProfile(id, ownerUserId, name, role, prompt, skillIds, providerId, true, version);
    }

    /**
     * Loads published skills owned by {@code actor} from {@code companion_skills} and
     * {@code companion_skill_versions}, sorted strictly by {@code (skillId, version)}.
     */
    public List<OwnedSkill> loadOwnedSkills(Long actor, List<Long> skillIds) {
        if (skillIds == null || skillIds.isEmpty()) {
            return List.of();
        }
        if (actor == null || actor < 1 || skillIds.size() > 16) {
            throw WorkbenchException.invalid("bad_role_profile");
        }
        List<OwnedSkill> loaded = new ArrayList<>(skillIds.size());
        for (Long skillId : skillIds) {
            if (skillId == null || skillId < 1) {
                throw WorkbenchException.invalid("bad_role_profile");
            }
            var rows = jdbc.queryForList(
                    "SELECT s.id, v.revision, v.package_json "
                            + "FROM companion_skills s "
                            + "JOIN companion_skill_versions v "
                            + "  ON v.skill_id=s.id AND v.user_id=s.user_id AND v.revision=s.latest_revision "
                            + "WHERE s.id=? AND s.user_id=? AND s.deleted=FALSE AND v.status='PUBLISHED'",
                    skillId, actor);
            if (rows.size() != 1) {
                throw new WorkbenchException(AgentErrorCode.AGENT_ROLE_40406, "profile_not_found", false);
            }
            Map<String, Object> row = rows.get(0);
            long id = WorkbenchResourceGuard.number(row.get("id"));
            long revision = WorkbenchResourceGuard.number(row.get("revision"));
            String text = row.get("package_json") instanceof String s ? s : null;
            if (revision < 1 || text == null || text.length() > 32768) {
                throw WorkbenchException.invalid("bad_role_profile");
            }
            loaded.add(new OwnedSkill("sk_" + id, revision, text, WorkbenchCrypto.sha(text)));
        }
        loaded.sort(Comparator.comparing(OwnedSkill::skillId).thenComparingLong(OwnedSkill::version));
        return List.copyOf(loaded);
    }

    private static List<Long> parseSkillIds(Object raw) {
        if (!(raw instanceof String text) || text.isBlank()) {
            throw WorkbenchException.invalid("bad_role_profile");
        }
        try {
            JsonNode parsed = JSON.readTree(text);
            if (!parsed.isArray() || parsed.size() > 16) {
                throw WorkbenchException.invalid("bad_role_profile");
            }
            LinkedHashSet<Long> unique = new LinkedHashSet<>();
            for (JsonNode item : parsed) {
                long id = WorkbenchJson.integer(item, 1, Long.MAX_VALUE, "bad_role_profile");
                unique.add(id);
            }
            return List.copyOf(unique);
        } catch (WorkbenchException e) {
            throw e;
        } catch (Exception invalid) {
            throw WorkbenchException.invalid("bad_role_profile");
        }
    }
}
