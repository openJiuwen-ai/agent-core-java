package com.openjiuwen.core.events;

import com.openjiuwen.core.events.EventHandler;
import com.openjiuwen.core.events.EventTypes;
import com.openjiuwen.core.events.HandlerDeclaration;
import com.openjiuwen.core.events.HandlerLevel;
import com.openjiuwen.core.events.SimpleEvent;
import com.openjiuwen.core.events.dto.ToolCallInput;
import com.openjiuwen.core.events.dto.ToolCallOutput;
import com.openjiuwen.core.events.patterns.ToolNamePattern;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Tests for the prepare-stage staging buffer, whose contract is that nothing becomes dispatchable until
 * the platform publishes the drained batch.
 */
class DefaultExtensionRegistrarTest {

    private static final EventHandler<Object, Object> NOOP = (input, output) -> output;

    @Test
    @DisplayName("registering does not touch the bus; publishing the drained batch does")
    void declarationsStayStagedUntilPublished() {
        EventBusImpl bus = new EventBusImpl();
        DefaultExtensionRegistrar registrar = new DefaultExtensionRegistrar("com.example.plugin");

        registrar.register(EventTypes.TOOL_CALL, NOOP, new ToolNamePattern("t"), HandlerLevel.USER);
        registrar.register(EventTypes.PROMPT_SECTION, NOOP);

        // Two declarations staged, but the bus knows nothing about them yet.
        assertThat(registrar.size()).isEqualTo(2);
        assertThat(bus.size()).isZero();

        List<String> ids = bus.registerEventHandlers(registrar.drain());

        assertThat(ids).hasSize(2);
        assertThat(bus.size()).isEqualTo(2);
        // Draining empties the buffer so a retry cannot double publish.
        assertThat(registrar.size()).isZero();
    }

    @Test
    @DisplayName("the two-argument register defaults to USER with no pattern")
    void defaultRegisterUsesUserLevel() {
        DefaultExtensionRegistrar registrar = new DefaultExtensionRegistrar("com.example.plugin");
        registrar.register(EventTypes.TOOL_CALL, NOOP);

        HandlerDeclaration declaration = registrar.getDeclarations().get(0);
        assertThat(declaration.level()).isEqualTo(HandlerLevel.USER);
        assertThat(declaration.matchPattern()).isNull();
        assertThat(declaration.eventType()).isEqualTo(EventTypes.TOOL_CALL);
    }

    @Test
    @DisplayName("a plugin may not register at CORE")
    void pluginCannotRegisterCore() {
        DefaultExtensionRegistrar registrar = new DefaultExtensionRegistrar("com.example.plugin");

        assertThatThrownBy(() ->
                registrar.register(EventTypes.TOOL_CALL, NOOP, null, HandlerLevel.CORE))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("may not register at level CORE");
    }

    @Test
    @DisplayName("clear rolls back a failed prepare")
    void clearRollsBack() {
        DefaultExtensionRegistrar registrar = new DefaultExtensionRegistrar("com.example.plugin");
        registrar.register(EventTypes.TOOL_CALL, NOOP);
        assertThat(registrar.size()).isEqualTo(1);

        registrar.clear();

        assertThat(registrar.size()).isZero();
        assertThat(registrar.getDeclarations()).isEmpty();
    }

    @Test
    @DisplayName("getDeclarations returns an immutable snapshot")
    void declarationsSnapshotIsImmutable() {
        DefaultExtensionRegistrar registrar = new DefaultExtensionRegistrar("com.example.plugin");
        registrar.register(EventTypes.TOOL_CALL, NOOP);

        List<HandlerDeclaration> snapshot = registrar.getDeclarations();
        assertThatThrownBy(() -> snapshot.add(
                new HandlerDeclaration(EventTypes.TOOL_CALL, NOOP)))
                .isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    @DisplayName("isEmpty reports true for a plugin that declared nothing")
    void isEmptyReportsTrueForEmptyPrepare() {
        DefaultExtensionRegistrar registrar = new DefaultExtensionRegistrar("com.example.plugin");
        assertThat(registrar.isEmpty()).isTrue();
    }

    @Test
    @DisplayName("a plugin id is required")
    void pluginIdIsRequired() {
        assertThatThrownBy(() -> new DefaultExtensionRegistrar(null))
                .isInstanceOf(NullPointerException.class);
    }

    @Test
    @DisplayName("a handler's own level override wins over the registration level")
    void handlerOverrideWinsOverRegistrationLevel() {
        EventBusImpl bus = new EventBusImpl();
        DefaultExtensionRegistrar registrar = new DefaultExtensionRegistrar("com.example.plugin");

        // Registered as USER but insists on BUILTIN, so it must sort after a real USER handler.
        EventHandler<ToolCallInput, ToolCallOutput> selfDowngrading = new EventHandler<>() {
            @Override
            public ToolCallOutput handle(ToolCallInput input, ToolCallOutput output) {
                return null;
            }

            @Override
            public java.util.Optional<HandlerLevel> overrideLevel() {
                return java.util.Optional.of(HandlerLevel.BUILTIN);
            }
        };
        registrar.register(EventTypes.TOOL_CALL, selfDowngrading, null, HandlerLevel.USER);
        bus.registerEventHandlers(registrar.drain());

        assertThat(bus.getHandlers(EventTypes.TOOL_CALL).get(0).level())
                .isEqualTo(HandlerLevel.BUILTIN);
    }

    @Test
    @DisplayName("declaration constructors supply sensible defaults")
    void declarationDefaults() {
        HandlerDeclaration twoArg = new HandlerDeclaration(EventTypes.TOOL_CALL, NOOP);
        assertThat(twoArg.level()).isEqualTo(HandlerLevel.USER);
        assertThat(twoArg.matchPattern()).isNull();

        HandlerDeclaration threeArg =
                new HandlerDeclaration(EventTypes.TOOL_CALL, NOOP, HandlerLevel.BUILTIN);
        assertThat(threeArg.level()).isEqualTo(HandlerLevel.BUILTIN);

        HandlerDeclaration repatterned = threeArg.withPattern(new ToolNamePattern("x"));
        assertThat(repatterned.matchPattern()).isNotNull();
        assertThat(repatterned.level()).isEqualTo(HandlerLevel.BUILTIN);
    }

    @Test
    @DisplayName("an event carries its input through withOutput without mutating the original")
    void withOutputReturnsNewEvent() {
        SimpleEvent<ToolCallInput, ToolCallOutput> original = SimpleEvent.patternAware(
                EventTypes.TOOL_CALL,
                new ToolCallInput("t", Map.of(), "c"),
                ToolCallInput.class,
                ToolCallOutput.class);

        ToolCallOutput produced = ToolCallOutput.success("out");
        var updated = original.withOutput(produced);

        assertThat(original.output()).isNull();
        assertThat(updated.output()).isSameAs(produced);
        assertThat(updated.eventType()).isEqualTo(original.eventType());
    }
}
