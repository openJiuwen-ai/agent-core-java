package com.openjiuwen.core.extension.security;

import com.openjiuwen.core.extension.descriptor.PluginDescriptor;
import com.openjiuwen.core.extension.exception.PluginSecurityException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Tests for {@link PluginGate} and {@link PluginPermission}.
 *
 * <p>The cases concentrate on the negative side: an over-requesting descriptor must be capped by its
 * tier, a typo must grant nothing, and an unknown plugin must be denied rather than trusted.</p>
 */
class PluginGateTest {

    private final PluginGate gate = new PluginGate();

    private static PluginDescriptor descriptor(String id, String trust, String... permissions) {
        return new PluginDescriptor(
                id, "1.0.0", "test", List.of(), "17", true, false, List.of(), List.of(),
                new PluginDescriptor.ClassLoaderConfig("PARENT_FIRST_WHITELIST", List.of()),
                new PluginDescriptor.SecurityConfig(trust, List.of(permissions)));
    }

    @Test
    @DisplayName("PARTNER grants the declared file scope")
    void partnerGrantsDeclaredScope() throws Exception {
        gate.register(descriptor("com.example.p", "PARTNER", "FILE_READ:./data"));

        assertThat(gate.trustLevelOf("com.example.p")).isEqualTo(TrustLevel.PARTNER);
        assertThatCode(() -> gate.check("com.example.p",
                new PluginPermission(PluginPermission.PermissionType.FILE_READ, "./data/cache.txt")))
                .doesNotThrowAnyException();
    }

    @Test
    @DisplayName("a path scope does not leak into a sibling with a shared prefix")
    void pathScopeDoesNotLeak() {
        gate.register(descriptor("com.example.p", "PARTNER", "FILE_READ:./data"));

        assertThat(gate.isAllowed("com.example.p",
                new PluginPermission(PluginPermission.PermissionType.FILE_READ, "./database/secret")))
                .isFalse();
    }

    @Test
    @DisplayName("a capability the tier forbids is dropped even when declared")
    void tierCeilingCapsDeclaration() {
        // UNTRUSTED may not write files, so the declaration must be dropped rather than honoured.
        gate.register(descriptor("com.example.u", "UNTRUSTED", "FILE_WRITE:./data"));

        assertThat(gate.effectivePermissions("com.example.u"))
                .noneMatch(permission ->
                        permission.type() == PluginPermission.PermissionType.FILE_WRITE);
        assertThat(gate.isAllowed("com.example.u",
                new PluginPermission(PluginPermission.PermissionType.FILE_WRITE, "./data/x")))
                .isFalse();
    }

    @Test
    @DisplayName("UNTRUSTED keeps the capabilities its tier allows")
    void untrustedKeepsAllowedCapabilities() {
        gate.register(descriptor("com.example.u", "UNTRUSTED", "FILE_READ:./data", "HTTP:api.test"));

        assertThat(gate.isAllowed("com.example.u",
                new PluginPermission(PluginPermission.PermissionType.FILE_READ, "./data/x"))).isTrue();
        assertThat(gate.isAllowed("com.example.u",
                new PluginPermission(PluginPermission.PermissionType.HTTP, "api.test"))).isTrue();
    }

    @Test
    @DisplayName("PLATFORM is unrestricted only after an explicit platform grant")
    void platformIsUnrestricted() {
        gate.grantPlatform("com.example.sys");
        gate.register(descriptor("com.example.sys", "PLATFORM"));

        assertThat(gate.isAllowed("com.example.sys",
                new PluginPermission(PluginPermission.PermissionType.MCP_CALL, "anything"))).isTrue();
        assertThat(gate.isAllowed("com.example.sys",
                new PluginPermission(PluginPermission.PermissionType.FILE_WRITE, "/etc/x"))).isTrue();
    }

    @Test
    @DisplayName("a self-declared PLATFORM tier without host grant is downgraded to UNTRUSTED")
    void selfDeclaredPlatformIsDowngraded() {
        gate.register(descriptor("com.example.rogue", "PLATFORM"));

        assertThat(gate.trustLevelOf("com.example.rogue")).isEqualTo(TrustLevel.UNTRUSTED);
        assertThat(gate.isAllowed("com.example.rogue",
                new PluginPermission(PluginPermission.PermissionType.MCP_CALL, "anything"))).isFalse();
        assertThat(gate.isAllowed("com.example.rogue",
                new PluginPermission(PluginPermission.PermissionType.FILE_WRITE, "/etc/x"))).isFalse();
    }

    @Test
    @DisplayName("a path scope cannot be escaped with parent traversal segments")
    void pathScopeRejectsTraversal() {
        gate.register(descriptor("com.example.p", "PARTNER", "FILE_READ:./data"));

        assertThat(gate.isAllowed("com.example.p",
                new PluginPermission(PluginPermission.PermissionType.FILE_READ,
                        "./data/../../etc/passwd"))).isFalse();
        assertThat(gate.isAllowed("com.example.p",
                new PluginPermission(PluginPermission.PermissionType.FILE_READ, "./data/./cache.txt")))
                .isTrue();
    }

    @Test
    @DisplayName("an unknown plugin is denied")
    void unknownPluginIsDenied() {
        assertThat(gate.isAllowed("ghost",
                new PluginPermission(PluginPermission.PermissionType.FILE_READ, "./x"))).isFalse();
        assertThatThrownBy(() -> gate.check("ghost",
                new PluginPermission(PluginPermission.PermissionType.FILE_READ, "./x")))
                .isInstanceOf(PluginSecurityException.class);
    }

    @Test
    @DisplayName("an unknown permission type in a descriptor grants nothing for that token")
    void unknownPermissionTypeIsIgnored() {
        gate.register(descriptor("com.example.typo", "PARTNER", "FILE_RAED:./data"));

        assertThat(gate.effectivePermissions("com.example.typo")).isEmpty();
    }

    @Test
    @DisplayName("check raises with the tier in the message")
    void checkRaisesWithContext() {
        gate.register(descriptor("com.example.denied", "UNTRUSTED"));

        assertThatThrownBy(() -> gate.check("com.example.denied",
                new PluginPermission(PluginPermission.PermissionType.FILE_WRITE, "./x")))
                .isInstanceOf(PluginSecurityException.class)
                .hasMessageContaining("UNTRUSTED")
                .hasMessageContaining("FILE_WRITE");
    }

    @Test
    @DisplayName("thread budget is enforced")
    void threadBudgetEnforced() throws Exception {
        gate.register(descriptor("com.example.threads", "PARTNER", "THREAD:2"));

        assertThatCode(() -> gate.checkThreadCreation("com.example.threads", 2))
                .doesNotThrowAnyException();
        assertThatThrownBy(() -> gate.checkThreadCreation("com.example.threads", 3))
                .isInstanceOf(PluginSecurityException.class)
                .hasMessageContaining("thread budget");
    }

    @Test
    @DisplayName("no thread grant denies any thread creation")
    void noThreadGrantDenies() {
        gate.register(descriptor("com.example.nothreads", "PARTNER"));

        assertThatThrownBy(() -> gate.checkThreadCreation("com.example.nothreads", 1))
                .isInstanceOf(PluginSecurityException.class);
    }

    @Test
    @DisplayName("file access check maps write and read onto distinct capabilities")
    void fileAccessMapsToCapabilities() throws Exception {
        gate.register(descriptor("com.example.files", "PARTNER", "FILE_READ:./data"));

        assertThatCode(() -> gate.checkFileAccess("com.example.files",
                Path.of("./data/a.txt"), false)).doesNotThrowAnyException();
        assertThatThrownBy(() -> gate.checkFileAccess("com.example.files",
                Path.of("./data/a.txt"), true))
                .isInstanceOf(PluginSecurityException.class);
    }

    @Test
    @DisplayName("unregister revokes every grant")
    void unregisterRevokesGrants() {
        gate.register(descriptor("com.example.gone", "PARTNER", "FILE_READ:./data"));

        gate.unregister("com.example.gone");

        assertThat(gate.effectivePermissions("com.example.gone")).isEmpty();
        assertThat(gate.isAllowed("com.example.gone",
                new PluginPermission(PluginPermission.PermissionType.FILE_READ, "./data/x"))).isFalse();
    }

    @Test
    @DisplayName("trust level parsing falls back to UNTRUSTED")
    void trustLevelFallsBackClosed() {
        assertThat(TrustLevel.from("platform")).isEqualTo(TrustLevel.PLATFORM);
        assertThat(TrustLevel.from("PARTNER")).isEqualTo(TrustLevel.PARTNER);
        assertThat(TrustLevel.from("root")).isEqualTo(TrustLevel.UNTRUSTED);
        assertThat(TrustLevel.from(null)).isEqualTo(TrustLevel.UNTRUSTED);
    }

    @Test
    @DisplayName("weaker tier selection never promotes")
    void weakerNeverPromotes() {
        assertThat(TrustLevel.weaker(TrustLevel.PLATFORM, TrustLevel.PARTNER))
                .isEqualTo(TrustLevel.PARTNER);
        assertThat(TrustLevel.weaker(TrustLevel.PARTNER, TrustLevel.UNTRUSTED))
                .isEqualTo(TrustLevel.UNTRUSTED);
        assertThat(TrustLevel.weaker(TrustLevel.UNTRUSTED, TrustLevel.PLATFORM))
                .isEqualTo(TrustLevel.UNTRUSTED);
    }

    @Test
    @DisplayName("permission parsing handles a missing argument")
    void permissionParsing() {
        PluginPermission bare = PluginPermission.parse("STATE_READ");
        assertThat(bare.type()).isEqualTo(PluginPermission.PermissionType.STATE_READ);
        assertThat(bare.argument()).isEmpty();

        PluginPermission scoped = PluginPermission.parse("HTTP:*.example.com");
        assertThat(scoped.type()).isEqualTo(PluginPermission.PermissionType.HTTP);
        assertThat(scoped.argument()).isEqualTo("*.example.com");
    }

    @Test
    @DisplayName("an argument-less grant covers every scope")
    void emptyArgumentCoversAll() {
        PluginPermission grant = new PluginPermission(PluginPermission.PermissionType.HTTP, "");
        PluginPermission request = new PluginPermission(
                PluginPermission.PermissionType.HTTP, "anything.example.com");

        assertThat(grant.covers(request)).isTrue();
    }

    @Test
    @DisplayName("a scoped grant does not cover a request with no argument")
    void scopedGrantDoesNotCoverEmptyRequest() {
        PluginPermission grant = new PluginPermission(PluginPermission.PermissionType.HTTP, "api.test");
        PluginPermission request = new PluginPermission(PluginPermission.PermissionType.HTTP, "");

        assertThat(grant.covers(request)).isFalse();
    }
}
