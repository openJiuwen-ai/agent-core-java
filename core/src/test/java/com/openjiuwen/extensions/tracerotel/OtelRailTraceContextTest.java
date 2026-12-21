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
import java.util.Map;

/**
 * Outbound model requests carry the W3C trace context of the current LLM span.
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
            SpanContext current = Span.current().getSpanContext();
            traceparent = "00-" + current.getTraceId() + "-" + current.getSpanId() + "-01";
        } finally {
            span.end();
        }

        assertThat(inputs.getRequestHeaders()).containsEntry("traceparent", traceparent);
    }

    @Test
    void injectModelTraceHeaders_callerHeaderPresent_keepsCallerValue() {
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

        assertThat(inputs.getRequestHeaders()).hasSize(1).containsEntry("TraceParent", "caller-supplied");
    }

    @Test
    void injectModelTraceHeaders_noCurrentSpan_addsNothing() {
        AgentCallbackContext ctx = new AgentCallbackContext();
        ModelCallInputs inputs = new ModelCallInputs();
        ctx.setInputs(inputs);

        OtelRail.injectModelTraceHeaders(ctx);

        assertThat(inputs.getRequestHeaders()).isEmpty();
    }

    @Test
    void traceContextHeaders_unsampledSpanWithState_writesZeroFlagsAndTracestate() {
        SpanContext spanContext = SpanContext.create(TRACE_ID, SPAN_ID, TraceFlags.getDefault(),
                TraceState.builder().put("vendor", "value").build());

        Map<String, String> headers = OtelRail.traceContextHeaders(spanContext);

        assertThat(headers).containsEntry("traceparent", "00-" + TRACE_ID + "-" + SPAN_ID + "-00")
                .containsEntry("tracestate", "vendor=value");
    }

    @Test
    void traceContextHeaders_invalidContext_returnsEmpty() {
        assertThat(OtelRail.traceContextHeaders(SpanContext.getInvalid())).isEmpty();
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
        String traceparent = inputs.getRequestHeaders().get("traceparent");
        rail.afterModelCall(ctx);

        List<SpanData> exported = ConftestOtel.EXPORTER.getFinishedSpanItems();
        assertThat(current.isValid()).isTrue();
        assertThat(traceparent).isEqualTo("00-" + current.getTraceId() + "-" + current.getSpanId() + "-01");
        assertThat(exported).isNotEmpty();
        assertThat(exported.get(0).getTraceId()).isEqualTo(current.getTraceId());
        assertThat(exported.get(0).getSpanId()).isEqualTo(current.getSpanId());
    }
}
