/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.security.skillauthorization;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Verifies the grant state machine of the in-process store. */
class SkillGrantStoreTest {

    private final SkillGrantStore store = new SkillGrantStore();

    @Test
    void aGrantActivatesOnlyForTheIdentityThatWasApproved() {
        SkillManifest approved = manifest("skill-a", "hash-a", "md-a", "tools");
        SkillGrant pending = store.createPendingGrant(new SkillGrantStore.ScopeKey("s1", "main"), approved, GrantDecision.LOCAL, "call-1", null);
        assertEquals(GrantStatus.PENDING_ACTIVATION, pending.getStatus());
        assertTrue(store.getActive("s1", "main").isEmpty());

        SkillManifest drifted = manifest("skill-a", "hash-a", "md-b", "tools");
        assertTrue(store.activatePending("s1", "main", "skill-a", drifted, "call-1").isEmpty());
        assertTrue(store.getGrant("s1", "main", "skill-a").isEmpty(), "a drifted identity drops the candidate");

        store.createPendingGrant(new SkillGrantStore.ScopeKey("s1", "main"), approved, GrantDecision.LOCAL, "call-1", null);
        assertTrue(store.activatePending("s1", "main", "skill-a", approved, "call-2").isEmpty(),
                "the approval recorded another tool call");
        store.createPendingGrant(new SkillGrantStore.ScopeKey("s1", "main"), approved, GrantDecision.LOCAL, "call-1", null);

        SkillGrant active = store.activatePending("s1", "main", "skill-a", approved, "call-1").orElseThrow();

        assertNotNull(active);
        assertEquals(GrantStatus.ACTIVE, active.getStatus());
        assertEquals(active.identity(), store.getActive("s1", "main").orElseThrow().identity());
    }

    @Test
    void aNewActivationRetiresThePreviousGrantByItsDecision() {
        SkillManifest session = manifest("session-skill", "h1", "m1", "tools");
        SkillManifest local = manifest("local-skill", "h2", "m2", "rules");
        SkillManifest third = manifest("third-skill", "h3", "m3", "tools");
        store.createPendingGrant(new SkillGrantStore.ScopeKey("s1", "main"), session, GrantDecision.SESSION, null, null);
        store.activatePending("s1", "main", "session-skill", session, null);
        store.createPendingGrant(new SkillGrantStore.ScopeKey("s1", "main"), local, GrantDecision.LOCAL, null, null);

        store.activatePending("s1", "main", "local-skill", local, null);

        assertEquals(GrantStatus.APPROVED_INACTIVE, store.getGrant("s1", "main", "session-skill").orElseThrow().getStatus(),
                "a session grant keeps only its approval record when superseded");
        assertEquals(GrantStatus.ACTIVE, store.getActive("s1", "main").orElseThrow().getStatus());
        assertEquals("local-skill", store.getActive("s1", "main").orElseThrow().getSkillName());

        store.createPendingGrant(new SkillGrantStore.ScopeKey("s1", "main"), third, GrantDecision.LOCAL, null, null);
        store.activatePending("s1", "main", "third-skill", third, null);

        assertTrue(store.getGrant("s1", "main", "local-skill").isEmpty(), "a local grant is deleted when superseded");
        assertEquals("third-skill", store.getActive("s1", "main").orElseThrow().getSkillName());
    }

    @Test
    void revokingRetiresOnlyTheNamedSkillAndSwitchesTheScopeOff() {
        SkillManifest first = manifest("first", "h1", "m1", "tools");
        SkillManifest second = manifest("second", "h2", "m2", "rules");
        store.createPendingGrant(new SkillGrantStore.ScopeKey("s1", "main"), first, GrantDecision.SESSION, null, null);
        store.activatePending("s1", "main", "first", first, null);
        store.createPendingGrant(new SkillGrantStore.ScopeKey("s1", "main"), second, GrantDecision.LOCAL, null, null);
        store.activatePending("s1", "main", "second", second, null);

        store.revokeGrants("s1", "main", "second", "skill_complete");

        assertEquals(GrantStatus.APPROVED_INACTIVE, store.getGrant("s1", "main", "first").orElseThrow().getStatus());
        assertTrue(store.getGrant("s1", "main", "second").isEmpty());
        // The scope stays switched off until a new activation, even though one grant is still approved.
        assertTrue(store.getActive("s1", "main").isEmpty());
        assertEquals(1, store.listGrants("s1", null).size());
    }

    @Test
    void droppingAPendingCandidateKeepsTheActiveGrant() {
        SkillManifest active = manifest("active", "h1", "m1", "tools");
        SkillManifest candidate = manifest("candidate", "h2", "m2", "tools");
        store.createPendingGrant(new SkillGrantStore.ScopeKey("s1", "main"), active, GrantDecision.LOCAL, null, null);
        store.activatePending("s1", "main", "active", active, null);
        store.createPendingGrant(new SkillGrantStore.ScopeKey("s1", "main"), candidate, GrantDecision.LOCAL, null, null);

        assertTrue(store.dropPending("s1", "main", "candidate", "load_failed"));
        assertFalse(store.dropPending("s1", "main", "active", "load_failed"), "an active grant is never dropped");

        assertEquals("active", store.getActive("s1", "main").orElseThrow().getSkillName());
    }

    @Test
    void aDeletedSessionCannotRebuildAuthorization() {
        SkillManifest manifest = manifest("skill", "h", "m", "tools");
        store.createPendingGrant(new SkillGrantStore.ScopeKey("gone", "main"), manifest, GrantDecision.LOCAL, null, null);

        store.clearSession("gone");

        assertTrue(store.getGrant("gone", "main", "skill").isEmpty());
        assertThrows(IllegalStateException.class,
                () -> store.createPendingGrant(new SkillGrantStore.ScopeKey("gone", "main"), manifest, GrantDecision.LOCAL, null, null));
        assertThrows(IllegalStateException.class, () -> store.enterSkillExecution("gone", "main", "skill"));
        assertTrue(store.retiredSessionMemoryBytes() > 0);
    }

    @Test
    void aLateAnswerToARevokedApprovalIsRefused() {
        SkillManifest manifest = manifest("skill", "h", "m", "tools");
        long generation = store.authorizationGeneration();

        assertThrows(IllegalStateException.class, () -> store.createPendingGrant(new SkillGrantStore.ScopeKey("s1", "main"), manifest,
                GrantDecision.LOCAL, null, generation + 1));
    }

    @Test
    void scopesAreIndependentAndExecutionWindowsAreTrackedSeparately() {
        SkillManifest manifest = manifest("skill", "h", "m", "tools");
        store.createPendingGrant(new SkillGrantStore.ScopeKey("s1", "main"), manifest, GrantDecision.LOCAL, null, null);
        store.activatePending("s1", "main", "skill", manifest, null);
        store.enterSkillExecution("s1", "child", "other-skill");

        assertTrue(store.getActive("s1", "main").isPresent());
        assertTrue(store.getActive("s1", "child").isEmpty(), "a child scope never sees the main agent's grant");
        assertEquals("other-skill", store.getActiveSkillExecution("s1", "child"));
        assertTrue(store.listGrants("s1", "child").isEmpty());

        store.clearScope("s1", "child");

        assertNull(store.getActiveSkillExecution("s1", "child"));
    }

    @Test
    void blankKeysAreRefused() {
        assertThrows(IllegalArgumentException.class, () -> store.getActive(" ", "main"));
        assertThrows(IllegalArgumentException.class, () -> store.enterSkillExecution("s1", "main", "  "));
        assertThrows(IllegalArgumentException.class, () -> store.listGrants("", null));
    }

    private static SkillManifest manifest(String name, String permissionsHash, String skillMdHash,
            String overlayKind) {
        return SkillManifest.builder()
                .skillName(name)
                .source("test")
                .version("1")
                .trust(SkillTrustLevel.OTHER)
                .permissionsHash(permissionsHash)
                .skillMdHash(skillMdHash)
                .overlay(new LinkedHashMap<>(Map.of(overlayKind, overlayKind.equals("tools")
                        ? Map.of("read_file", "allow") : List.of(Map.of("pattern", "ls *", "action", "allow")))))
                .build();
    }
}
