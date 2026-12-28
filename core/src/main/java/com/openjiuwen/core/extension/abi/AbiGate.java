/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.extension.abi;

import com.openjiuwen.core.extension.context.PluginContext;
import com.openjiuwen.core.extension.factory.ExtensionFactory;
import com.openjiuwen.core.events.ExtensionRegistrar;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Verifies at install time that a plugin implementation still matches the contract the platform offers.
 *
 * <p>The design document describes extracting signatures with {@code javap -p -s} and diffing them. This
 * implementation achieves the same guarantee more robustly by reflecting over the loaded
 * {@link ExtensionFactory} contract: a plugin whose implementation no longer satisfies the contract
 * would otherwise fail at first invocation with {@code AbstractMethodError} or {@code NoSuchMethodError}.
 * Converting that into an install-time rejection is the entire point of the gate.</p>
 *
 * <p>Checking is deliberately asymmetric. A missing abstract contract method is breaking. A default
 * method needs no override, and adding one never invalidates an existing plugin.</p>
 *
 * @since 2026-12-17
 */
public final class AbiGate {
    /**
     * Checks that an implementation class satisfies a platform contract.
     *
     * @param pluginId         the plugin being installed
     * @param factoryClass     the class named in the plugin descriptor
     * @param platformContract the contract the platform will call through
     * @return the check result
     */
    public AbiCheckResult check(String pluginId, Class<?> factoryClass, Class<?> platformContract) {
        Objects.requireNonNull(pluginId, "pluginId");
        Objects.requireNonNull(factoryClass, "factoryClass");
        Objects.requireNonNull(platformContract, "platformContract");

        List<AbiViolation> violations = new ArrayList<>();

        if (!platformContract.isAssignableFrom(factoryClass)) {
            violations.add(new AbiViolation(
                    platformContract.getName(),
                    factoryClass.getName(),
                    "implementation does not implement " + platformContract.getName()));
            // Every member check below would be noise once the type relationship itself is broken.
            return new AbiCheckResult(pluginId, violations);
        }

        for (Method contractMethod : platformContract.getMethods()) {
            if (contractMethod.isSynthetic() || Modifier.isStatic(contractMethod.getModifiers())) {
                continue;
            }
            // Default methods are inherited, so they need no override in the plugin.
            if (contractMethod.isDefault()) {
                continue;
            }
            if (Modifier.isAbstract(contractMethod.getModifiers())
                    && !hasConcreteImplementation(factoryClass, contractMethod)) {
                violations.add(new AbiViolation(
                        platformContract.getName(),
                        contractMethod.getName(),
                        "abstract contract method is not implemented by " + factoryClass.getName()));
            }
        }

        return new AbiCheckResult(pluginId, violations);
    }

    /**
     * Convenience overload for the standard extension contract.
     *
     * @param pluginId     the plugin being installed
     * @param factoryClass the class named in the descriptor
     * @return the check result against {@link ExtensionFactory}
     */
    public AbiCheckResult checkExtensionFactory(String pluginId, Class<?> factoryClass) {
        return check(pluginId, factoryClass, ExtensionFactory.class);
    }

    /**
     * Verifies the platform's own contract still declares the documented signature.
     *
     * <p>A guard against shipping a core build whose {@code create} method silently changed shape, which
     * would break every plugin at once.</p>
     *
     * @return the violations found on the platform contract, normally empty
     */
    public List<AbiViolation> checkPlatformContract() {
        List<AbiViolation> violations = new ArrayList<>();
        try {
            Method create = ExtensionFactory.class.getMethod(
                    "create", PluginContext.class, ExtensionRegistrar.class);
            if (Modifier.isStatic(create.getModifiers())) {
                violations.add(new AbiViolation(
                        ExtensionFactory.class.getName(),
                        "create",
                        "contract method must not be static"));
            }
        } catch (NoSuchMethodException missing) {
            violations.add(new AbiViolation(
                    ExtensionFactory.class.getName(),
                    "create",
                    "contract no longer declares create(PluginContext, ExtensionRegistrar)"));
        }
        return violations;
    }

    /**
     * Whether the implementation class provides a concrete override for an abstract contract method.
     *
     * @param candidate      the implementation class
     * @param contractMethod the abstract method declared by the contract
     * @return {@code true} when a non-abstract override exists
     */
    private static boolean hasConcreteImplementation(Class<?> candidate, Method contractMethod) {
        try {
            Method implementation = candidate.getMethod(
                    contractMethod.getName(), contractMethod.getParameterTypes());
            return !Modifier.isAbstract(implementation.getModifiers());
        } catch (NoSuchMethodException missing) {
            return false;
        }
    }
}
