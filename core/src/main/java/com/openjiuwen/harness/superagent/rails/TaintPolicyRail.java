/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.superagent.rails;

import com.openjiuwen.harness.superagent.security.CapabilityProfile;
import com.openjiuwen.harness.superagent.security.Taint;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.AgentRail;

/**
 * Enforces trust-derived capability limits for one worker.
 *
 * <p>Tool-level enforcement needs the tool name, which the rail callback does
 * not carry. The rail therefore owns the policy and exposes {@link #check} for
 * tool wrappers and host adapters; the hooks only keep the taint current when a
 * task reads external content.</p>
 *
 * @since 0.1.17
 */
public final class TaintPolicyRail extends AgentRail {
    /** Rail priority: runs before business rails so checks cannot be skipped. */
    public static final int RAIL_PRIORITY = 150;

    private volatile Taint taint;

    public TaintPolicyRail(Taint taint) {
        this.taint = taint == null ? Taint.untrusted() : taint;
        setPriority(RAIL_PRIORITY);
    }

    /** Capability categories checked by this rail. */
    public enum ToolCapability {
        READ,
        WRITE,
        EGRESS,
        CREDENTIAL
    }

    public Taint taint() {
        return taint;
    }

    /**
     * Current capability profile derived from the taint.
     *
     * @return capability profile for the current trust level
     */
    public CapabilityProfile profile() {
        return CapabilityProfile.forTrust(taint.level());
    }

    /**
     * Lower trust after reading external content; never raises it.
     */
    public void observeExternalContent() {
        taint = taint.combine(com.openjiuwen.harness.superagent.trigger.TrustLevel.UNTRUSTED_EXTERNAL);
    }

    /**
     * Check one capability.
     *
     * @param capability requested capability
     * @throws SecurityException when the profile does not allow it
     */
    public void check(ToolCapability capability) {
        CapabilityProfile profile = profile();
        boolean isAllowed = switch (capability) {
            case READ -> profile.canRead();
            case WRITE -> profile.canWrite();
            case EGRESS -> profile.canEgress();
            case CREDENTIAL -> profile.canUseCredentials();
        };
        if (!isAllowed) {
            throw new SecurityException("CAPABILITY_DENIED:" + capability.name()
                    + ":trust=" + taint.level().name());
        }
    }

    @Override
    public void beforeInvoke(AgentCallbackContext context) {
        check(ToolCapability.READ);
    }
}
