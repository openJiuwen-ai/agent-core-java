/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.extensions.tracerotel;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.core.session.AgentSession;
import com.openjiuwen.core.session.tracer.TracerHandlerRegistry;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.ModelCallInputs;
import com.openjiuwen.core.singleagent.schema.AgentCard;

import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanContext;
import io.opentelemetry.api.trace.TraceFlags;
import io.opentelemetry.api.trace.TraceState;
import io.opentelemetry.context.Scope;
import io.opentelemetry.sdk.trace.data.SpanData;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Outbound model requests carry the W3C trace context of the current LLM span through the advisory
 * header channel of the model call inputs.
 *
 * @since 0.1.19
 */
class OtelRailTraceContextTest {
    private static final String TRACE_ID = "4bf92f3577b34da6a3ce929d0e0e4736";

    private static final String SPAN_ID = "00f067aa0ba902b7";

    private static final String HANDLER_NAME = "otel-rail-trace-context-test";

    @BeforeEach
    void setUp() {
        ConftestOtel.clearExporter();
        TracerHandlerRegistry.clear();
    }

    @AfterEach
    void tearDown() {
        TracerHandlerRegistry.clear();
        ConftestOtel.clearExporter();
    }

    @Test
    void injectModelTraceHeaders_validCurrentSpan_addsTraceparentOfThatSpan() {
        AgentCallbackContext ctx = new AgentCallbackContext();
        ModelCallInputs inputs = new ModelCallInputs();
        ctx.setInputs(inputs);
        Span span = ConftestOtel.OTEL_TRACER.spanBuilder("llm.inject").startSpan();

        String traceparent;
        try (Scope scope = span.makeCurrent()) {
            OtelRail.injectModelTraceHeaders(ctx);
            traceparent = traceParentOf(Span.current().getSpanContext());
        } finally {
            span.end();
        }

        assertThat(inputs.getOptionalRequestHeaders()).containsEntry("traceparent", traceparent);
        assertThat(inputs.getRequestHeaders()).isEmpty();
    }

    @Test
    void injectModelTraceHeaders_explicitHeadersStayUntouched() {
        AgentCallbackContext ctx = new AgentCallbackContext();
        ModelCallInputs inputs = new ModelCallInputs();
        ctx.setInputs(inputs);
        inputs.mergeRequestHeaders(Map.of("TraceParent", "caller-supplied"));
        Span span = ConftestOtel.OTEL_TRACER.spanBuilder("llm.caller-header").startSpan();

        try (Scope scope = span.makeCurrent()) {
            OtelRail.injectModelTraceHeaders(ctx);
        } finally {
            span.end();
        }

        assertThat(inputs.getRequestHeaders()).containsExactly(Map.entry("TraceParent", "caller-supplied"));
        assertThat(inputs.getOptionalRequestHeaders()).containsKey("traceparent");
    }

    @Test
    void injectModelTraceHeaders_noCurrentSpan_addsNothing() {
        AgentCallbackContext ctx = new AgentCallbackContext();
        ModelCallInputs inputs = new ModelCallInputs();
        ctx.setInputs(inputs);

        OtelRail.injectModelTraceHeaders(ctx);

        assertThat(inputs.getOptionalRequestHeaders()).isEmpty();
    }

    @Test
    void injectModelTraceHeaders_unsampledSpanWithState_writesZeroFlagsAndTracestate() {
        AgentCallbackContext ctx = new AgentCallbackContext();
        ModelCallInputs inputs = new ModelCallInputs();
        ctx.setInputs(inputs);
        Span span = Span.wrap(SpanContext.create(TRACE_ID, SPAN_ID, TraceFlags.getDefault(),
                TraceState.builder().put("vendor", "value").build()));

        try (Scope scope = span.makeCurrent()) {
            OtelRail.injectModelTraceHeaders(ctx);
        }

        assertThat(inputs.getOptionalRequestHeaders())
                .containsEntry("traceparent", "00-" + TRACE_ID + "-" + SPAN_ID + "-00")
                .containsEntry("tracestate", "vendor=value");
    }

    @Test
    void beforeModelCall_llmSpanStarted_injectsTraceparentOfLlmSpan() {
        TracerHandlerRegistry.registerHandler(HANDLER_NAME, new OtelAgentHandler(ConftestOtel.OTEL_TRACER,
                OtelTracerConfig.builder().isRedactionEnabled(false).build()));
        AgentCallbackContext ctx = new AgentCallbackContext();
        ctx.setSession(new AgentSession("sess-otel-rail", Map.of(),
                AgentCard.builder().id("agent-otel-rail").name("agent-otel-rail").build()));
        ModelCallInputs inputs = new ModelCallInputs();
        ctx.setInputs(inputs);
        OtelRail rail = new OtelRail();

        rail.beforeModelCall(ctx);
        SpanContext current = Span.current().getSpanContext();
        String traceparent = inputs.getOptionalRequestHeaders().get("traceparent");
        rail.afterModelCall(ctx);

        List<SpanData> exported = ConftestOtel.EXPORTER.getFinishedSpanItems();
        assertThat(current.isValid()).isTrue();
        assertThat(traceparent).isEqualTo(traceParentOf(current));
        assertThat(exported).isNotEmpty();
        assertThat(exported.get(0).getTraceId()).isEqualTo(current.getTraceId());
        assertThat(exported.get(0).getSpanId()).isEqualTo(current.getSpanId());
    }

    private static String traceParentOf(SpanContext spanContext) {
        return String.format(Locale.ROOT, "00-%s-%s-%02x", spanContext.getTraceId(), spanContext.getSpanId(),
                spanContext.getTraceFlags().asByte());
    }
}
