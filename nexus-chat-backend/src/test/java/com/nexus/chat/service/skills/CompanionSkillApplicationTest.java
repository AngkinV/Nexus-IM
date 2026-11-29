package com.nexus.chat.service.skills;

import com.nexus.chat.dto.CompanionRoleName;
import com.nexus.chat.dto.CompanionSessionToken;
import com.nexus.chat.model.*;
import com.nexus.chat.repository.*;
import org.hibernate.SessionFactory;
import org.hibernate.cfg.Configuration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.jpa.repository.support.JpaRepositoryFactory;
import org.springframework.orm.jpa.JpaTransactionManager;
import org.springframework.orm.jpa.SharedEntityManagerCreator;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/** Real repositories and skill services, with no running backend or provider. */
class CompanionSkillApplicationTest {
    SessionFactory database;
    TransactionTemplate tx;
    CompanionRoleRepository roles;
    TavernSessionRepository sessions;
    CompanionMessageRepository messages;
    CompanionConversationRepository conversations;
    CompanionGrowthRepository growths;
    CompanionMemoryRepository memories;
    CompanionSkillService skills;
    CompanionSkillRuntime runtime;
    CompanionSkill skill;
    CompanionRole first;
    CompanionRole second;
    TavernSession active;
    TavernSession closed;
    TavernSession other;
    CompanionMessage message;
    CompanionConversation conversation;
    CompanionGrowth growth;
    CompanionMemory memory;

    @BeforeEach void setup() {
        database = new Configuration().addAnnotatedClass(CompanionRole.class).addAnnotatedClass(TavernSession.class)
                .addAnnotatedClass(CompanionSkill.class).addAnnotatedClass(CompanionSkillVersion.class).addAnnotatedClass(CompanionSkillBinding.class)
                .addAnnotatedClass(CompanionMessage.class).addAnnotatedClass(CompanionConversation.class)
                .addAnnotatedClass(CompanionGrowth.class).addAnnotatedClass(CompanionMemory.class)
                .setProperty("hibernate.connection.driver_class", "org.h2.Driver")
                .setProperty("hibernate.connection.url", "jdbc:h2:mem:skill_apply_" + UUID.randomUUID() + ";MODE=MySQL")
                .setProperty("hibernate.hbm2ddl.auto", "create-drop").setProperty("hibernate.show_sql", "false").buildSessionFactory();
        tx = new TransactionTemplate(new JpaTransactionManager(database));
        var factory = new JpaRepositoryFactory(SharedEntityManagerCreator.createSharedEntityManager(database));
        roles = factory.getRepository(CompanionRoleRepository.class);
        sessions = factory.getRepository(TavernSessionRepository.class);
        messages = factory.getRepository(CompanionMessageRepository.class);
        conversations = factory.getRepository(CompanionConversationRepository.class);
        growths = factory.getRepository(CompanionGrowthRepository.class);
        memories = factory.getRepository(CompanionMemoryRepository.class);
        var assets = factory.getRepository(CompanionSkillRepository.class);
        var versions = factory.getRepository(CompanionSkillVersionRepository.class);
        var bindings = factory.getRepository(CompanionSkillBindingRepository.class);
        var parser = new SkillPackageValidator();
        skills = new CompanionSkillService(assets, versions, bindings, roles, parser);
        runtime = new CompanionSkillRuntime(skills, parser, sessions, roles);
        tx.executeWithoutResult(status -> {
            first = new CompanionRole(); first.setUserId(11L); first.setName("First"); first.setTone("base"); first.setModelUrl("/models/shared.vrm");
            roles.saveAndFlush(first);
            second = new CompanionRole(); second.setUserId(11L); second.setName("Second"); second.setTone("other"); second.setModelUrl(first.getModelUrl());
            roles.saveAndFlush(second);
            var parsed = parser.parse(SkillPackageValidatorTest.pack(SkillPackageValidatorTest.document("nexus:\n  type: personality\n  patch:\n    tone: concise\n    name: Persona\n", "Listen carefully.")));
            skill = new CompanionSkill(); skill.setUserId(11L); skill.setName(parsed.name()); skill.setDescription(parsed.description()); skill.setLatestRevision(1);
            assets.saveAndFlush(skill);
            var version = new CompanionSkillVersion(); version.setUserId(11L); version.setSkillId(skill.getId()); version.setRevision(1);
            version.setName(parsed.name()); version.setDescription(parsed.description()); version.setType(parsed.type()); version.setPackageVersion(parsed.packageVersion());
            version.setPackageJson(parsed.canonicalJson()); version.setHash(parsed.hash()); version.setStatus(CompanionSkillVersion.Status.PUBLISHED);
            versions.saveAndFlush(version);
            closed = new TavernSession(); closed.setUserId(11L); closed.setRoleId(first.getId()); closed.setStatus(TavernSession.Status.closed);
            runtime.freeze(closed, first); closed = sessions.saveAndFlush(closed);
            active = new TavernSession(); active.setUserId(11L); active.setRoleId(first.getId()); runtime.freeze(active, first); active = sessions.saveAndFlush(active);
            other = new TavernSession(); other.setUserId(11L); other.setRoleId(second.getId()); runtime.freeze(other, second); other = sessions.saveAndFlush(other);
            conversation = new CompanionConversation(); conversation.setUserId(11L); conversation.setRoleId(first.getId()); conversations.saveAndFlush(conversation);
            message = new CompanionMessage(); message.setUserId(11L); message.setRoleId(first.getId()); message.setConversationId(conversation.getId());
            message.setSessionId(closed.getId()); message.setContent("Existing message"); messages.saveAndFlush(message);
            growth = new CompanionGrowth(); growth.setUserId(11L); growth.setRoleId(first.getId()); growth.setIntimacy(25); growth.setTrust(30); growths.saveAndFlush(growth);
            memory = new CompanionMemory(); memory.setUserId(11L); memory.setRoleId(first.getId()); memory.setContent("Existing confirmed preference");
            memory.setConfirmed(true); memory.setSourceMessageId(message.getId()); memory.setSourceSessionId(closed.getId());
            memory.setEmbeddingVector("[1,0]"); memory.setEmbeddingRevision("fixture"); memory = memories.saveAndFlush(memory);
        });
    }

    @AfterEach void close() { database.close(); }

    @Test void explicitApplicationPersistsOnlyTheSelectedInstanceAndActiveSnapshot() {
        String archive = closed.getSkillSnapshot(), neighbor = other.getSkillSnapshot();
        var receipt = tx.execute(status -> runtime.apply(11L, first.getId(), new CompanionSessionToken(active.getId(), active.getVersion(), active.getId()), first.getVersion(), skill.getId(), 1, true, true, null, false));
        assertEquals(first.getId(), receipt.roleId()); assertEquals("Persona", receipt.roleName());
        assertEquals("loaded", receipt.skills().get(0).status()); assertTrue(receipt.sessionVersion() > active.getVersion());
        var reloadedRole = roles.findById(first.getId()).orElseThrow();
        var reloadedSession = sessions.findById(active.getId()).orElseThrow();
        assertEquals("concise", runtime.frame(11L, reloadedRole, reloadedSession, "hello").role().getTone());
        assertEquals(first.getModelUrl(), reloadedRole.getModelUrl());
        assertEquals(archive, sessions.findById(closed.getId()).orElseThrow().getSkillSnapshot());
        assertEquals(neighbor, sessions.findById(other.getId()).orElseThrow().getSkillSnapshot());
        assertEquals("Second", roles.findById(second.getId()).orElseThrow().getName());
        tx.executeWithoutResult(status -> {
            var next = new TavernSession(); next.setUserId(11L); next.setRoleId(first.getId()); runtime.freeze(next, reloadedRole);
            assertEquals("concise", runtime.frame(11L, reloadedRole, next, "hello").role().getTone());
        });
    }

    @Test void staleClosedForeignAndWrongInstanceTargetsCannotBind() {
        for (Long target : new Long[]{closed.getId(), other.getId(), null}) {
            assertEquals(409, assertThrows(ResponseStatusException.class, () -> tx.execute(status ->
                    runtime.apply(11L, first.getId(), new CompanionSessionToken(target, target == null ? null : active.getVersion(), active.getId()), first.getVersion(), skill.getId(), 1, true, false, null, false))).getStatusCode().value());
        }
        assertEquals(409, assertThrows(ResponseStatusException.class, () -> tx.execute(status ->
                runtime.apply(11L, first.getId(), new CompanionSessionToken(active.getId(), 99L, active.getId()), first.getVersion(), skill.getId(), 1, true, false, null, false))).getStatusCode().value());
        assertEquals(404, assertThrows(ResponseStatusException.class, () -> tx.execute(status ->
                runtime.apply(12L, first.getId(), new CompanionSessionToken(active.getId(), active.getVersion(), active.getId()), first.getVersion(), skill.getId(), 1, true, false, null, false))).getStatusCode().value());
        assertTrue(skills.listBindings(11L, first.getId()).isEmpty());
    }

    @Test void renameAndUnbindKeepIdentityAndArchiveWhileRefreshingTheCurrentPersona() {
        var applied = tx.execute(status -> runtime.apply(11L, first.getId(), new CompanionSessionToken(active.getId(), active.getVersion(), active.getId()), first.getVersion(), skill.getId(), 1, true, true, null, false));
        tx.executeWithoutResult(status -> {
            var role = roles.findById(first.getId()).orElseThrow(); role.setName(new CompanionRoleName("Renamed").value()); roles.save(role);
            var session = sessions.findById(active.getId()).orElseThrow(); runtime.refreshBase(session, role); sessions.saveAndFlush(session);
        });
        var renamed = roles.findById(first.getId()).orElseThrow(); var scene = sessions.findById(active.getId()).orElseThrow();
        assertEquals("Renamed", runtime.frame(11L, renamed, scene, "hello").role().getName());
        assertEquals("First", runtime.frame(11L, renamed, sessions.findById(closed.getId()).orElseThrow(), "hello").role().getName());
        var removed = tx.execute(status -> runtime.apply(11L, first.getId(), new CompanionSessionToken(scene.getId(), scene.getVersion(), scene.getId()), roles.findById(first.getId()).orElseThrow().getVersion(), skill.getId(), 0, false, false, applied.bindings().get(0).version(), true));
        assertTrue(removed.bindings().isEmpty()); assertTrue(removed.skills().isEmpty());
        assertEquals("base", runtime.frame(11L, renamed, sessions.findById(active.getId()).orElseThrow(), "hello").role().getTone());
    }

    @Test void applicationAndRenameLeaveHistoryRelationshipGrowthAndMemoryUntouched() {
        var history = messages.findById(message.getId()).orElseThrow();
        var relationship = conversations.findById(conversation.getId()).orElseThrow();
        var growthBefore = growths.findById(growth.getId()).orElseThrow();
        var memoryBefore = memories.findById(memory.getId()).orElseThrow();
        tx.executeWithoutResult(status -> runtime.apply(11L, first.getId(), new CompanionSessionToken(active.getId(), active.getVersion(), active.getId()), first.getVersion(), skill.getId(), 1, true, true, null, false));
        tx.executeWithoutResult(status -> {
            var role = roles.findById(first.getId()).orElseThrow(); role.setName(new CompanionRoleName("Renamed").value()); roles.save(role);
            var scene = sessions.findById(active.getId()).orElseThrow(); runtime.refreshBase(scene, role); sessions.saveAndFlush(scene);
        });
        assertEquals(history, messages.findById(message.getId()).orElseThrow()); assertEquals(1L, messages.count());
        assertEquals(relationship, conversations.findById(conversation.getId()).orElseThrow());
        assertEquals(growthBefore, growths.findById(growth.getId()).orElseThrow());
        assertEquals(memoryBefore, memories.findById(memory.getId()).orElseThrow());
    }

    @Test void noActiveSceneSavesTheInstanceBindingWithoutChangingAnyClosedSnapshot() {
        String snapshot = active.getSkillSnapshot();
        tx.executeWithoutResult(status -> {
            var scene = sessions.findById(active.getId()).orElseThrow(); scene.setStatus(TavernSession.Status.closed); sessions.saveAndFlush(scene);
        });
        var result = tx.execute(status -> runtime.apply(11L, first.getId(), new CompanionSessionToken(null, null, active.getId()), first.getVersion(), skill.getId(), 1, true, true, null, false));
        assertNull(result.sessionId()); assertNull(result.sessionVersion()); assertEquals("Persona", result.roleName());
        assertEquals(snapshot, sessions.findById(active.getId()).orElseThrow().getSkillSnapshot());
        assertEquals(closed.getSkillSnapshot(), sessions.findById(closed.getId()).orElseThrow().getSkillSnapshot());
        tx.executeWithoutResult(status -> {
            var next = new TavernSession(); next.setUserId(11L); next.setRoleId(first.getId());
            var role = roles.findById(first.getId()).orElseThrow(); runtime.freeze(next, role); sessions.saveAndFlush(next);
            assertEquals("concise", runtime.frame(11L, role, next, "hello").role().getTone());
        });
    }

    @Test void aStaleBindingVersionRollsBackTheWholeApplication() {
        tx.executeWithoutResult(status -> runtime.apply(11L, first.getId(), new CompanionSessionToken(active.getId(), active.getVersion(), active.getId()), first.getVersion(), skill.getId(), 1, true, true, null, false));
        var scene = sessions.findById(active.getId()).orElseThrow(); var binding = skills.listBindings(11L, first.getId()).get(0);
        assertEquals(409, assertThrows(ResponseStatusException.class, () -> tx.execute(status ->
                runtime.apply(11L, first.getId(), new CompanionSessionToken(scene.getId(), scene.getVersion(), scene.getId()), roles.findById(first.getId()).orElseThrow().getVersion(), skill.getId(), 1, false, false, binding.version()+1, false))).getStatusCode().value());
        assertEquals(scene, sessions.findById(scene.getId()).orElseThrow());
        assertEquals(binding, skills.listBindings(11L, first.getId()).get(0));
    }

    @Test void noActiveApplyCannotOverwriteALaterRename() {
        tx.executeWithoutResult(status -> { var scene=sessions.findById(active.getId()).orElseThrow();scene.setStatus(TavernSession.Status.closed);sessions.saveAndFlush(scene); });
        var expected=new CompanionSessionToken(null,null,active.getId());Long roleVersion=first.getVersion();
        tx.executeWithoutResult(status -> {var role=roles.findById(first.getId()).orElseThrow();role.setName("Latest name");roles.saveAndFlush(role);});
        assertEquals(409,assertThrows(ResponseStatusException.class,()->tx.execute(status -> runtime.apply(11L,first.getId(),expected,roleVersion,skill.getId(),1,true,true,null,false))).getStatusCode().value());
        assertEquals("Latest name",roles.findById(first.getId()).orElseThrow().getName());assertTrue(skills.listBindings(11L,first.getId()).isEmpty());
        assertEquals(closed.getSkillSnapshot(),sessions.findById(closed.getId()).orElseThrow().getSkillSnapshot());
        var result=tx.execute(status -> runtime.apply(11L,first.getId(),expected,roles.findById(first.getId()).orElseThrow().getVersion(),skill.getId(),1,true,true,null,false));
        assertEquals("Persona",result.roleName());
    }

    @Test void noActiveApplyCannotCrossAnOpenedAndClosedGeneration() {
        tx.executeWithoutResult(status -> {var scene=sessions.findById(active.getId()).orElseThrow();scene.setStatus(TavernSession.Status.closed);sessions.saveAndFlush(scene);});
        var expected=new CompanionSessionToken(null,null,active.getId());
        tx.executeWithoutResult(status -> {var scene=new TavernSession();scene.setUserId(11L);scene.setRoleId(first.getId());scene.setStatus(TavernSession.Status.closed);runtime.freeze(scene,first);sessions.saveAndFlush(scene);});
        assertEquals(409,assertThrows(ResponseStatusException.class,()->tx.execute(status -> runtime.apply(11L,first.getId(),expected,first.getVersion(),skill.getId(),1,true,true,null,false))).getStatusCode().value());
        assertTrue(skills.listBindings(11L,first.getId()).isEmpty());assertEquals("First",roles.findById(first.getId()).orElseThrow().getName());
    }
}
