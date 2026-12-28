/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.security.skillauthorization;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * The validated identity and permission declaration of a skill, the product of reading
 * {@code skill_permissions.json}.
 *
 * <p>When {@link #isAuthorizable()} is {@code false} the declaration is invalid: {@link #errors()} says why and the
 * overlay is treated as empty, so the skill runs under its base permissions (fail closed). The overlay itself does
 * not take part in equality, as in the Python dataclass.</p>
 *
 * <p>Mirrors {@code SkillManifest} in {@code openjiuwen/harness/security/skill_authorization/models.py}.</p>
 */
public record SkillManifest(String skillName, String source, String version, SkillTrustLevel trust,
        String permissionsHash, String skillMdHash, boolean isAuthorizable, List<String> errors, String riskLevel,
        String riskStatus, Map<String, Object> overlay) {
    private static final String RISK_MISSING = "missing";

    public SkillManifest {
        Objects.requireNonNull(skillName, "skillName");
        Objects.requireNonNull(source, "source");
        Objects.requireNonNull(trust, "trust");
        permissionsHash = permissionsHash == null ? "" : permissionsHash;
        skillMdHash = skillMdHash == null ? "" : skillMdHash;
        errors = errors == null ? List.of() : List.copyOf(errors);
        riskStatus = riskStatus == null ? RISK_MISSING : riskStatus;
        overlay = overlay == null ? new LinkedHashMap<>() : SkillJson.deepCopy(overlay);
    }

    /**
     * Returns a builder for a manifest.
     *
     * @return a builder for a manifest
     */
    public static Builder builder() {
        return new Builder();
    }

    /**
     * Returns the five-part identity of the skill this manifest describes.
     *
     * @return the five-part identity of the skill this manifest describes
     */
    public SkillIdentity identity() {
        return new SkillIdentity(skillName, source, version, permissionsHash, skillMdHash);
    }

    @Override
    public boolean equals(Object other) {
        // The overlay is excluded on purpose: two manifests are the same skill when their identity is equal.
        if (this == other) {
            return true;
        }
        if (!(other instanceof SkillManifest that)) {
            return false;
        }
        return isAuthorizable == that.isAuthorizable
                && riskStatus.equals(that.riskStatus)
                && identity().equals(that.identity())
                && trust == that.trust
                && Objects.equals(riskLevel, that.riskLevel)
                && errors.equals(that.errors);
    }

    @Override
    public int hashCode() {
        return Objects.hash(identity(), trust, isAuthorizable, riskLevel, riskStatus, errors);
    }

    @Override
    public String toString() {
        return "SkillManifest[" + identity() + ", trust=" + trust + ", authorizable=" + isAuthorizable
                + ", riskLevel=" + riskLevel + ", riskStatus=" + riskStatus + "]";
    }

    /**
     * Builder of a {@link SkillManifest}.
     */
    public static final class Builder {
        private String skillName = "";
        private String source = "";
        private String version;
        private SkillTrustLevel trust = SkillTrustLevel.OTHER;
        private String permissionsHash = "";
        private String skillMdHash = "";
        private boolean isAuthorizable = true;
        private List<String> errors = List.of();
        private String riskLevel;
        private String riskStatus = RISK_MISSING;
        private Map<String, Object> overlay = new LinkedHashMap<>();

        private Builder() {
        }

        /**
         * Sets the skill name.
         *
         * @param value skill name; defaults to an empty text
         * @return this builder
         */
        public Builder skillName(String value) {
            this.skillName = value;
            return this;
        }

        /**
         * Sets the source label.
         *
         * @param value source label; defaults to an empty text
         * @return this builder
         */
        public Builder source(String value) {
            this.source = value;
            return this;
        }

        /**
         * Sets the version.
         *
         * @param value version, or {@code null} for a local skill without one
         * @return this builder
         */
        public Builder version(String value) {
            this.version = value;
            return this;
        }

        /**
         * Sets the trust marker.
         *
         * @param value trust marker; defaults to {@link SkillTrustLevel#OTHER}
         * @return this builder
         */
        public Builder trust(SkillTrustLevel value) {
            this.trust = value;
            return this;
        }

        /**
         * Sets the digest of the permission declaration.
         *
         * @param value digest of the permission declaration
         * @return this builder
         */
        public Builder permissionsHash(String value) {
            this.permissionsHash = value;
            return this;
        }

        /**
         * Sets the digest of the SKILL.md body.
         *
         * @param value digest of the {@code SKILL.md} body
         * @return this builder
         */
        public Builder skillMdHash(String value) {
            this.skillMdHash = value;
            return this;
        }

        /**
         * Sets whether the declaration may be authorized.
         *
         * @param isAuthorizable whether the declaration may be authorized
         * @return this builder
         */
        public Builder authorizable(boolean isAuthorizable) {
            this.isAuthorizable = isAuthorizable;
            return this;
        }

        /**
         * Sets the reasons the declaration is not authorizable.
         *
         * @param value reasons the declaration is not authorizable
         * @return this builder
         */
        public Builder errors(List<String> value) {
            this.errors = value;
            return this;
        }

        /**
         * Sets the risk level.
         *
         * @param value risk level declared by the skill, or {@code null}
         * @return this builder
         */
        public Builder riskLevel(String value) {
            this.riskLevel = value;
            return this;
        }

        /**
         * Sets the risk status.
         *
         * @param value {@code valid}, {@code invalid} or {@code missing}
         * @return this builder
         */
        public Builder riskStatus(String value) {
            this.riskStatus = value;
            return this;
        }

        /**
         * Sets the permission overlay.
         *
         * @param value normalized permission overlay
         * @return this builder
         */
        public Builder overlay(Map<String, Object> value) {
            this.overlay = value;
            return this;
        }

        /**
         * Returns the manifest.
         *
         * @return the manifest
         */
        public SkillManifest build() {
            return new SkillManifest(skillName, source, version, trust, permissionsHash, skillMdHash, isAuthorizable,
                    errors, riskLevel, riskStatus, overlay);
        }
    }
}
