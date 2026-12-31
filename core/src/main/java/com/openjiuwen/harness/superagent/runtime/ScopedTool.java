/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.superagent.runtime;

import com.openjiuwen.core.foundation.tool.Tool;
import com.openjiuwen.core.foundation.tool.ToolCard;

import java.util.Iterator;
import java.util.Map;

/**
 * Registers one tool instance under a resource id of its own.
 *
 * <p>The resource manager is process-wide and keys tools by card id: a registration whose id
 * is already present reuses the existing instance. A tool that belongs to one worker or one
 * service would therefore resolve to the instance of whichever worker or service registered
 * first. This wrapper puts an owner-specific scope in front of the resource id; the model
 * still sees the original name, description and parameters.</p>
 *
 * @since 0.1.19
 */
final class ScopedTool extends Tool {
    private final Tool delegate;

    /**
     * Wrap a tool for one owner.
     *
     * @param scope owner-specific prefix of the resource id, for example a service and worker key
     * @param delegate tool that executes the calls
     */
    ScopedTool(String scope, Tool delegate) {
        super(scopedCard(scope, delegate.getCard()));
        this.delegate = delegate;
    }

    @Override
    public Object invoke(Map<String, Object> inputs, Map<String, Object> kwargs) throws Exception {
        return delegate.invoke(inputs, kwargs);
    }

    @Override
    public Iterator<Object> stream(Map<String, Object> inputs, Map<String, Object> kwargs) throws Exception {
        return delegate.stream(inputs, kwargs);
    }

    private static ToolCard scopedCard(String scope, ToolCard source) {
        ToolCard card = new ToolCard(scope + "." + source.getId(), source.getName(), source.getDescription(),
                source.getInputParams(), source.getProperties());
        card.setParallelSafe(source.isParallelSafe());
        card.setStateless(source.isStateless());
        card.setIdempotent(source.isIdempotent());
        return card;
    }
}
