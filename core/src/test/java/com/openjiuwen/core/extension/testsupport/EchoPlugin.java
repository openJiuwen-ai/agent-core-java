package com.openjiuwen.core.extension.testsupport;

import com.openjiuwen.core.extension.context.PluginContext;
import com.openjiuwen.core.events.EventHandler;
import com.openjiuwen.core.events.EventTypes;
import com.openjiuwen.core.events.HandlerLevel;
import com.openjiuwen.core.events.dto.ToolCallInput;
import com.openjiuwen.core.events.dto.ToolCallOutput;
import com.openjiuwen.core.extension.factory.ExtensionFactory;
import com.openjiuwen.core.events.ExtensionRegistrar;

/**
 * Minimal plugin used by the packaging tests.
 *
 * <p>Reachable from the test classpath, so the generated jar can reference it without shipping bytecode
 * that the tests would otherwise have to generate.</p>
 */
public final class EchoPlugin implements ExtensionFactory {

    /** Marker returned for the echo tool so assertions can prove the plugin actually ran. */
    public static final String TOOL_NAME = "echo";

    @Override
    public void create(PluginContext context, ExtensionRegistrar registrar) {
        EventHandler<ToolCallInput, ToolCallOutput> handler = (input, previous) ->
                ToolCallOutput.success("echo:" + input.toolName());
        registrar.register(EventTypes.TOOL_CALL, handler, null, HandlerLevel.USER);
    }
}
