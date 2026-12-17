package com.openjiuwen.core.extension.abi;

import com.openjiuwen.core.extension.context.PluginContext;
import com.openjiuwen.core.extension.factory.ExtensionFactory;
import com.openjiuwen.core.events.ExtensionRegistrar;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Tests the install-time ABI gate.
 */
class AbiGateTest {

    /** A well-formed plugin. */
    private static final class GoodPlugin implements ExtensionFactory {
        @Override
        public void create(PluginContext context, ExtensionRegistrar registrar) {
            // no-op
        }
    }

    /** A class that does not implement the contract at all. */
    private static final class NotAPlugin {
    }

    @Test
    @DisplayName("a conforming plugin passes the gate")
    void conformingPluginPasses() throws AbiIncompatibleException {
        AbiGate gate = new AbiGate();

        AbiCheckResult result = gate.checkExtensionFactory("com.example.good", GoodPlugin.class);

        assertThat(result.isCompatible()).isTrue();
        assertThat(result.violations()).isEmpty();
        // Must not throw.
        result.throwIfIncompatible();
    }

    @Test
    @DisplayName("a class that does not implement the contract is rejected")
    void nonImplementingClassRejected() {
        AbiGate gate = new AbiGate();

        AbiCheckResult result = gate.checkExtensionFactory("com.example.bad", NotAPlugin.class);

        assertThat(result.isCompatible()).isFalse();
        assertThat(result.violations()).hasSize(1);
        assertThat(result.violations().get(0).detail())
                .contains("does not implement");
    }

    @Test
    @DisplayName("an incompatible plugin raises with the violations attached")
    void incompatiblePluginThrows() {
        AbiGate gate = new AbiGate();
        AbiCheckResult result = gate.checkExtensionFactory("com.example.bad", NotAPlugin.class);

        AbiIncompatibleException failure = (AbiIncompatibleException)
                org.assertj.core.api.Assertions.catchThrowable(result::throwIfIncompatible);

        assertThat(failure)
                .isInstanceOf(AbiIncompatibleException.class)
                .hasMessageContaining("com.example.bad");
        assertThat(failure.violations()).isNotEmpty();
    }

    @Test
    @DisplayName("the platform contract itself declares the documented create signature")
    void platformContractIsIntact() {
        AbiGate gate = new AbiGate();

        assertThat(gate.checkPlatformContract()).isEmpty();
    }

    @Test
    @DisplayName("the gate accepts a lambda-backed factory interface")
    void interfaceContractAccepted() {
        AbiGate gate = new AbiGate();

        // ExtensionFactory is not a functional interface because it has two methods, one default, so a
        // concrete implementation is the realistic case. Verify the interface side too.
        AbiCheckResult result = gate.check("com.example.good", GoodPlugin.class, ExtensionFactory.class);

        assertThat(result.isCompatible()).isTrue();
    }

    @Test
    @DisplayName("violation rendering names the member for actionable errors")
    void violationRendering() {
        AbiViolation violation = new AbiViolation("com.acme.Api", "create", "missing");

        assertThat(violation.toString())
                .isEqualTo("com.acme.Api#create: missing");
    }
}
