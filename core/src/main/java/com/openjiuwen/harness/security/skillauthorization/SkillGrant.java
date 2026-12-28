/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.security.skillauthorization;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * One approved skill grant.
 *
 * <p>A grant is bound to the five-part {@link SkillIdentity} of the skill and stores only the overlay the user
 * approved ({@code overlaySnapshot}), never a composition result. Before activation the manifest identity and the
 * digests are checked again; a grant that does not match does not activate.</p>
 *
 * <p>Mirrors {@code SkillGrant} in {@code openjiuwen/harness/security/skill_authorization/models.py}.</p>
 *
 * @since 2026-12-26
 */
public final class SkillGrant {
    private final String skillName;
    private final String source;
    private final String version;
    private final String permissionsHash;
    private final String skillMdHash;
    private final Map<String, Object> overlaySnapshot;
    private final GrantDecision decision;
    private GrantStatus status;
    private final String approvalToolCallId;
    private final long createdAtMillis;
    private long updatedAtMillis;

    /**
     * Creates a grant stamped with the current time.
     *
     * @param skillName name of the skill
     * @param source source label of the skill
     * @param version version of the skill, or {@code null}
     * @param permissionsHash digest of the approved permission declaration
     * @param skillMdHash digest of the approved {@code SKILL.md} body
     * @param overlaySnapshot the approved, normalized permission overlay
     * @param decision scope of the approval
     * @param status lifecycle state of the grant
     * @param approvalToolCallId tool call that carried the approval, or {@code null}
     */
    public SkillGrant(String skillName, String source, String version, String permissionsHash, String skillMdHash,
            Map<String, Object> overlaySnapshot, GrantDecision decision, GrantStatus status,
            String approvalToolCallId) {
        this(skillName, source, version, permissionsHash, skillMdHash, overlaySnapshot, decision, status,
                approvalToolCallId, System.currentTimeMillis(), System.currentTimeMillis());
    }

    /**
     * Creates a grant with explicit timestamps, for a store that decodes persisted state.
     *
     * @param skillName name of the skill
     * @param source source label of the skill
     * @param version version of the skill, or {@code null}
     * @param permissionsHash digest of the approved permission declaration
     * @param skillMdHash digest of the approved {@code SKILL.md} body
     * @param overlaySnapshot the approved, normalized permission overlay
     * @param decision scope of the approval
     * @param status lifecycle state of the grant
     * @param approvalToolCallId tool call that carried the approval, or {@code null}
     * @param createdAtMillis creation time in epoch milliseconds
     * @param updatedAtMillis last update time in epoch milliseconds
     */
    public SkillGrant(String skillName, String source, String version, String permissionsHash, String skillMdHash,
            Map<String, Object> overlaySnapshot, GrantDecision decision, GrantStatus status,
            String approvalToolCallId, long createdAtMillis, long updatedAtMillis) {
        this.skillName = Objects.requireNonNull(skillName, "skillName");
        this.source = Objects.requireNonNull(source, "source");
        this.version = version;
        this.permissionsHash = Objects.requireNonNull(permissionsHash, "permissionsHash");
        this.skillMdHash = skillMdHash == null ? "" : skillMdHash;
        this.overlaySnapshot = overlaySnapshot == null ? new LinkedHashMap<>()
                : SkillJson.deepCopy(overlaySnapshot);
        this.decision = Objects.requireNonNull(decision, "decision");
        this.status = Objects.requireNonNull(status, "status");
        this.approvalToolCallId = approvalToolCallId;
        this.createdAtMillis = createdAtMillis;
        this.updatedAtMillis = updatedAtMillis;
    }

    /**
     * Returns name of the skill.
     *
     * @return name of the skill
     */
    public String getSkillName() {
        return skillName;
    }

    /**
     * Returns source label of the skill.
     *
     * @return source label of the skill
     */
    public String getSource() {
        return source;
    }

    /**
     * Returns version of the skill, or {@code null}.
     *
     * @return version of the skill, or {@code null}
     */
    public String getVersion() {
        return version;
    }

    /**
     * Returns digest of the approved permission declaration.
     *
     * @return digest of the approved permission declaration
     */
    public String getPermissionsHash() {
        return permissionsHash;
    }

    /**
     * Returns digest of the approved {@code SKILL.md} body.
     *
     * @return digest of the approved {@code SKILL.md} body
     */
    public String getSkillMdHash() {
        return skillMdHash;
    }

    /**
     * Returns the approved, normalized permission overlay.
     *
     * @return the approved, normalized permission overlay
     */
    public Map<String, Object> getOverlaySnapshot() {
        return overlaySnapshot;
    }

    /**
     * Returns scope of the approval.
     *
     * @return scope of the approval
     */
    public GrantDecision getDecision() {
        return decision;
    }

    /**
     * Returns lifecycle state of the grant.
     *
     * @return lifecycle state of the grant
     */
    public GrantStatus getStatus() {
        return status;
    }

    /**
     * Returns tool call that carried the approval, or {@code null}.
     *
     * @return tool call that carried the approval, or {@code null}
     */
    public String getApprovalToolCallId() {
        return approvalToolCallId;
    }

    /**
     * Returns creation time in epoch milliseconds.
     *
     * @return creation time in epoch milliseconds
     */
    public long getCreatedAtMillis() {
        return createdAtMillis;
    }

    /**
     * Returns last update time in epoch milliseconds.
     *
     * @return last update time in epoch milliseconds
     */
    public long getUpdatedAtMillis() {
        return updatedAtMillis;
    }

    /**
     * Returns the five-part identity of the skill this grant approves.
     *
     * @return the five-part identity of the skill this grant approves
     */
    public SkillIdentity identity() {
        return new SkillIdentity(skillName, source, version, permissionsHash, skillMdHash);
    }

    /**
     * Tells whether this grant was approved for exactly the skill the manifest describes.
     *
     * @param manifest manifest to compare with
     * @return {@code true} when the five identity parts are equal
     */
    public boolean matchesIdentity(SkillManifest manifest) {
        return identity().equals(manifest.identity());
    }

    /**
     * Moves the grant to a status and stamps the update time.
     *
     * @param next status to move to, or {@code null} to only stamp the time
     */
    public void touch(GrantStatus next) {
        if (next != null) {
            this.status = next;
        }
        this.updatedAtMillis = System.currentTimeMillis();
    }

    /**
     * Returns a deep copy; the copy shares no overlay container with this grant.
     *
     * @return a deep copy; the copy shares no overlay container with this grant
     */
    public SkillGrant copy() {
        return new SkillGrant(skillName, source, version, permissionsHash, skillMdHash, overlaySnapshot, decision,
                status, approvalToolCallId, createdAtMillis, updatedAtMillis);
    }

    @Override
    public String toString() {
        return "SkillGrant[" + identity() + ", decision=" + decision + ", status=" + status + "]";
    }
}
