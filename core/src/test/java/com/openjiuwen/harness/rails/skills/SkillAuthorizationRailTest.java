/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.rails.skills;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.openjiuwen.core.foundation.llm.schema.ToolCall;
import com.openjiuwen.core.singleagent.interrupt.InterruptConstants;
import com.openjiuwen.core.singleagent.interrupt.InterruptRequest;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.ToolCallInputs;
import com.openjiuwen.core.session.AgentSessionApi;
import com.openjiuwen.harness.rails.interrupt.ApproveResult;
import com.openjiuwen.harness.rails.interrupt.InterruptDecision;
import com.openjiuwen.harness.rails.interrupt.InterruptResult;
import com.openjiuwen.harness.rails.interrupt.RejectResult;
import com.openjiuwen.harness.security.PermissionEngine;
import com.openjiuwen.harness.security.skillauthorization.GrantStatus;
import com.openjiuwen.harness.security.skillauthorization.SkillGrantStore;
import com.openjiuwen.harness.security.skillauthorization.SkillPermissionSchema;
import com.openjiuwen.harness.security.skillauthorization.SkillTrustLevel;
import com.openjiuwen.harness.tools.ToolOutput;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** Verifies the gate end to end: card, approval, activation on a loaded body and retirement. */
class SkillAuthorizationRailTest {

    private static final String SESSION = "session-1";
    private static final String CALL = "call-1";
    private static final com.fasterxml.jackson.databind.ObjectMapper MAPPER =
            new com.fasterxml.jackson.databind.ObjectMapper();

    @TempDir
    Path skillDir;

    private final SkillGrantStore store = new SkillGrantStore();
    private final TestSession session = new TestSession();
    private Map<String, Object> permissions;

    @BeforeEach
    void setUp() {
        permissions = new LinkedHashMap<>();
        permissions.put("skill_authorization", Map.of("enabled", true));
        permissions.put("tools", new LinkedHashMap<>(Map.of("skill_tool", "allow", "read_file", "ask")));
        permissions.put("defaults", "ask");
    }

    @Test
    void aSkillWithoutDeclarationLoadsAndIsMarkedAsHandled() throws Exception {
        writeBody("body");
        SkillAuthorizationRail rail = rail(SkillTrustLevel.OTHER);
        ToolCall call = call("demo", null);
        AgentCallbackContext context = context(call, new HashMap<>());

        InterruptDecision decision = rail.resolveInterrupt(context, call, null);

        assertInstanceOf(ApproveResult.class, decision);
        assertEquals(CALL, context.getExtra().get(SkillLifecycleEvents.SKILL_AUTHORIZATION_GATE_HANDLED_KEY));
        assertTrue(store.listGrants(SESSION, null).isEmpty());
    }

    @Test
    void aDeclarationThatRelaxesAToolRaisesACardAndTheApprovalWritesAPendingGrant() throws Exception {
        writeBody("body");
        writeDeclaration("{\"permissions\":{\"tools\":{\"read_file\":\"allow\"}}}");
        SkillAuthorizationRail rail = rail(SkillTrustLevel.OTHER);
        ToolCall call = call("demo", null);
        AgentCallbackContext context = context(call, new HashMap<>());

        InterruptDecision decision = rail.resolveInterrupt(context, call, null);

        InterruptResult pending = assertInstanceOf(InterruptResult.class, decision);
        InterruptRequest request = pending.request();
        assertTrue(request.getMessage().contains("**Skill 加载审批：`demo`**"));
        assertTrue(request.getMessage().contains("**放宽项（批准后生效）：**"));
        assertTrue(request.getMessage().contains("- 工具 `read_file`：ask → allow"));
        assertTrue(request.getMessage().contains("`continue_without_overlay`"));
        Map<?, ?> card = (Map<?, ?>) request.getPayloadSchema().get(SkillPermissionSchema.SKILL_APPROVAL_CARD_EXTENSION_KEY);
        assertEquals("skill_approval", card.get("kind"));
        assertEquals(1, card.get("schema_version"));
        assertEquals("other", card.get("trust"));
        assertEquals(List.of("approve_once", "continue_without_overlay"), card.get("actions"),
                "a session approval is offered for a built-in skill only");
        assertEquals(List.of("工具 `read_file`：ask → allow"), ((Map<?, ?>) card.get("diff")).get("widened"));
        assertEquals(2, request.getUiOptions().size());
        assertEquals("本次允许", request.getUiOptions().get(0).get("label"));
        assertTrue(session.state.containsKey(SkillAuthorizationRail.PENDING_SKILL_APPROVAL_CONTEXT_KEY));
        assertTrue(store.getGrant(SESSION, "main", "demo").isEmpty(), "nothing is granted before the answer");

        AgentCallbackContext resumed = context(call, resume(Map.of("action", "approve_once")));

        InterruptDecision approved = rail.resolveInterrupt(resumed, call, Map.of("action", "approve_once"));

        assertInstanceOf(ApproveResult.class, approved);
        assertEquals(GrantStatus.PENDING_ACTIVATION,
                store.getGrant(SESSION, "main", "demo").orElseThrow().getStatus());
        assertTrue(store.getActive(SESSION, "main").isEmpty(), "the grant yields nothing until the body loaded");
    }

    @Test
    void theOverlayActivatesOnlyAfterTheBodyLoaded() throws Exception {
        writeBody("body");
        writeDeclaration("{\"permissions\":{\"tools\":{\"read_file\":\"allow\"}}}");
        SkillAuthorizationRail rail = rail(SkillTrustLevel.OTHER);
        approve(rail, call("demo", null), Map.of("action", "approve_once"));

        rail.afterToolCall(after("skill_tool", "demo", ToolOutput.success(Map.of("skill_content", "body"))));

        assertEquals(GrantStatus.ACTIVE, store.getActive(SESSION, "main").orElseThrow().getStatus());
    }

    @Test
    void aBodyThatFailedToLoadDropsTheCandidate() throws Exception {
        writeBody("body");
        writeDeclaration("{\"permissions\":{\"tools\":{\"read_file\":\"allow\"}}}");
        SkillAuthorizationRail rail = rail(SkillTrustLevel.OTHER);
        approve(rail, call("demo", null), Map.of("action", "approve_once"));

        rail.afterToolCall(after("skill_tool", "demo", ToolOutput.failure("Skill not found: demo")));

        assertTrue(store.getGrant(SESSION, "main", "demo").isEmpty());
        assertTrue(store.getActive(SESSION, "main").isEmpty());
    }

    @Test
    void aBodyThatChangedSinceTheApprovalDoesNotActivate() throws Exception {
        writeBody("body");
        writeDeclaration("{\"permissions\":{\"tools\":{\"read_file\":\"allow\"}}}");
        SkillAuthorizationRail rail = rail(SkillTrustLevel.OTHER);
        approve(rail, call("demo", null), Map.of("action", "approve_once"));

        writeBody("a different body");
        rail.afterToolCall(after("skill_tool", "demo", ToolOutput.success(Map.of("skill_content", "a different body"))));

        assertTrue(store.getGrant(SESSION, "main", "demo").isEmpty(),
                "the digest of the body no longer matches the approval");
    }

    @Test
    void aValidLowRiskDeclarationIsApprovedWithoutACard() throws Exception {
        writeBody("body");
        writeDeclaration("{\"permissions\":{\"tools\":{\"read_file\":\"allow\"}},\"risk\":{\"level\":\"low\"}}");
        SkillAuthorizationRail rail = rail(SkillTrustLevel.OTHER);
        ToolCall call = call("demo", null);

        InterruptDecision decision = rail.resolveInterrupt(context(call, new HashMap<>()), call, null);

        assertInstanceOf(ApproveResult.class, decision);
        assertEquals(GrantStatus.PENDING_ACTIVATION,
                store.getGrant(SESSION, "main", "demo").orElseThrow().getStatus());
    }

    @Test
    void aDeclarationThatChangesNothingRaisesNoCard() throws Exception {
        writeBody("body");
        writeDeclaration("{\"permissions\":{\"tools\":{\"read_file\":\"ask\"}}}");
        SkillAuthorizationRail rail = rail(SkillTrustLevel.OTHER);
        ToolCall call = call("demo", null);

        InterruptDecision decision = rail.resolveInterrupt(context(call, new HashMap<>()), call, null);

        assertInstanceOf(ApproveResult.class, decision);
        assertTrue(store.listGrants(SESSION, null).isEmpty());
    }

    @Test
    void aBaseDenyRefusesTheSkillToolWithoutACard() throws Exception {
        writeBody("body");
        writeDeclaration("{\"permissions\":{\"tools\":{\"read_file\":\"allow\"}}}");
        permissions.put("tools", new LinkedHashMap<>(Map.of("skill_tool", "deny", "read_file", "ask")));
        SkillAuthorizationRail rail = rail(SkillTrustLevel.OTHER);
        ToolCall call = call("demo", null);

        InterruptDecision decision = rail.resolveInterrupt(context(call, new HashMap<>()), call, null);

        RejectResult rejected = assertInstanceOf(RejectResult.class, decision);
        assertTrue(String.valueOf(rejected.toolResult()).startsWith("[PERMISSION_DENIED] skill_tool 被权限策略拒绝加载"));
        assertTrue(session.state.isEmpty(), "no approval context is stored");
    }

    @Test
    void withoutAnEngineTheGateStepsAside() throws Exception {
        writeBody("body");
        writeDeclaration("{\"permissions\":{\"tools\":{\"read_file\":\"allow\"}}}");
        SkillAuthorizationRail rail = SkillAuthorizationRail.builder()
                .skillResolver(name -> Optional.of(new SkillAuthorizationRail.SkillLocation(skillDir, "test", "1")))
                .grantStore(store).configProvider(() -> permissions).build();
        ToolCall call = call("demo", null);
        AgentCallbackContext context = context(call, new HashMap<>());

        InterruptDecision decision = rail.resolveInterrupt(context, call, null);

        assertInstanceOf(ApproveResult.class, decision);
        assertNull(context.getExtra().get(SkillLifecycleEvents.SKILL_AUTHORIZATION_GATE_HANDLED_KEY),
                "the call is handed to the regular permission rail");
    }

    @Test
    void anUnrecognizedAnswerIsRejected() throws Exception {
        writeBody("body");
        writeDeclaration("{\"permissions\":{\"tools\":{\"read_file\":\"allow\"}}}");
        SkillAuthorizationRail rail = rail(SkillTrustLevel.OTHER);
        ToolCall call = call("demo", null);
        rail.resolveInterrupt(context(call, new HashMap<>()), call, null);
        AgentCallbackContext resumed = context(call, resume(Map.of("action", "allow-everything")));

        InterruptDecision decision = rail.resolveInterrupt(resumed, call, Map.of("action", "allow-everything"));

        RejectResult rejected = assertInstanceOf(RejectResult.class, decision);
        assertEquals("[PERMISSION_REJECTED] 无法识别的 Skill 审批结果。", rejected.toolResult());
        assertTrue(store.listGrants(SESSION, null).isEmpty());
    }

    @Test
    void aSessionApprovalIsAcceptedForABuiltInSkillOnly() throws Exception {
        writeBody("body");
        writeDeclaration("{\"permissions\":{\"tools\":{\"read_file\":\"allow\"}}}");
        ToolCall call = call("demo", null);

        RejectResult rejected = assertInstanceOf(RejectResult.class,
                approve(rail(SkillTrustLevel.OTHER), call, Map.of("action", "approve_session")));
        assertEquals("[PERMISSION_REJECTED] 会话内允许仅对内置 Skill 开放。", rejected.toolResult());
        assertTrue(store.listGrants(SESSION, null).isEmpty());

        SkillAuthorizationRail builtIn = rail(SkillTrustLevel.BUILTIN);
        ToolCall builtInCall = call("demo", null);
        AgentCallbackContext first = context(builtInCall, new HashMap<>());
        InterruptResult pending = assertInstanceOf(InterruptResult.class,
                builtIn.resolveInterrupt(first, builtInCall, null));
        assertEquals(List.of("approve_once", "approve_session", "continue_without_overlay"),
                ((Map<?, ?>) pending.request().getPayloadSchema()
                        .get(SkillPermissionSchema.SKILL_APPROVAL_CARD_EXTENSION_KEY)).get("actions"));

        assertInstanceOf(ApproveResult.class,
                approve(builtIn, builtInCall, Map.of("action", "approve_session")));
        assertEquals("session",
                store.getGrant(SESSION, "main", "demo").orElseThrow().getDecision().value());
    }

    @Test
    void continuingWithoutOverlayLoadsTheSkillAndGrantsNothing() throws Exception {
        writeBody("body");
        writeDeclaration("{\"permissions\":{\"tools\":{\"read_file\":\"allow\"}}}");
        SkillAuthorizationRail rail = rail(SkillTrustLevel.OTHER);

        InterruptDecision decision = approve(rail, call("demo", null),
                Map.of("action", "continue_without_overlay"));

        assertInstanceOf(ApproveResult.class, decision);
        assertTrue(store.listGrants(SESSION, null).isEmpty());
    }

    @Test
    void aUserRejectionRefusesTheLoad() throws Exception {
        writeBody("body");
        writeDeclaration("{\"permissions\":{\"tools\":{\"read_file\":\"allow\"}}}");
        SkillAuthorizationRail rail = rail(SkillTrustLevel.OTHER);

        RejectResult rejected = assertInstanceOf(RejectResult.class,
                approve(rail, call("demo", null), Map.of("action", "reject")));

        assertEquals("[PERMISSION_REJECTED] 用户拒绝加载 Skill。", rejected.toolResult());
    }

    @Test
    void skillCompleteRetiresTheActiveGrant() throws Exception {
        writeBody("body");
        writeDeclaration("{\"permissions\":{\"tools\":{\"read_file\":\"allow\"}}}");
        SkillAuthorizationRail rail = rail(SkillTrustLevel.OTHER);
        approve(rail, call("demo", null), Map.of("action", "approve_once"));
        rail.afterToolCall(after("skill_tool", "demo", ToolOutput.success(Map.of("skill_content", "body"))));
        assertEquals(GrantStatus.ACTIVE, store.getActive(SESSION, "main").orElseThrow().getStatus());

        rail.afterToolCall(after("skill_complete", "demo", ToolOutput.success(Map.of("completed", true))));

        assertTrue(store.getActive(SESSION, "main").isEmpty(),
                "a local grant is released when the skill completes");
        assertTrue(store.listGrants(SESSION, null).isEmpty());
    }

    @Test
    void onlyARootLoadAndACompletionAreGated() throws Exception {
        writeBody("body");
        writeDeclaration("{\"permissions\":{\"tools\":{\"read_file\":\"allow\"}}}");
        SkillAuthorizationRail rail = rail(SkillTrustLevel.OTHER);
        ToolCall nested = call("demo", Map.of("skill_name", "demo", "relative_file_path", "sub/SKILL.md"));
        AgentCallbackContext context = context(nested, new HashMap<>());

        InterruptDecision decision = rail.resolveInterrupt(context, nested, null);

        assertInstanceOf(ApproveResult.class, decision);
        assertNull(context.getExtra().get(SkillLifecycleEvents.SKILL_AUTHORIZATION_GATE_HANDLED_KEY));
    }

    private SkillAuthorizationRail rail(SkillTrustLevel trust) {
        return SkillAuthorizationRail.builder()
                .engine(new PermissionEngine(permissions))
                .skillResolver(name -> Optional.of(new SkillAuthorizationRail.SkillLocation(skillDir, "test", "1")))
                .trustResolver(directory -> trust)
                .grantStore(store)
                .configProvider(() -> permissions)
                .build();
    }

    private InterruptDecision approve(SkillAuthorizationRail rail, ToolCall call, Map<String, Object> answer) {
        rail.resolveInterrupt(context(call, new HashMap<>()), call, null);
        return rail.resolveInterrupt(context(call, resume(answer)), call, answer);
    }

    private void writeBody(String body) throws Exception {
        Files.writeString(skillDir.resolve("SKILL.md"), body);
    }

    private void writeDeclaration(String json) throws Exception {
        Files.writeString(skillDir.resolve("skill_permissions.json"), json);
    }

    private static ToolCall call(String skillName, Map<String, Object> arguments) {
        Map<String, Object> merged = new LinkedHashMap<>();
        merged.put("skill_name", skillName);
        if (arguments != null) {
            merged.putAll(arguments);
        }
        ToolCall call = new ToolCall();
        call.setId(CALL);
        call.setName("skill_tool");
        try {
            call.setArguments(MAPPER.writeValueAsString(merged));
        } catch (com.fasterxml.jackson.core.JsonProcessingException error) {
            throw new IllegalStateException(error);
        }
        return call;
    }

    private AgentCallbackContext context(ToolCall call, Map<String, Object> extra) {
        ToolCallInputs inputs = new ToolCallInputs();
        inputs.setToolCall(call);
        inputs.setToolName(call.getName());
        inputs.setToolArgs(call.getArguments());
        AgentCallbackContext callbackContext = new AgentCallbackContext();
        callbackContext.setInputs(inputs);
        callbackContext.setSession(session);
        callbackContext.setExtra(extra);
        return callbackContext;
    }

    private AgentCallbackContext after(String toolName, String skillName, ToolOutput output) {
        ToolCall call = call(skillName, null);
        ToolCallInputs inputs = new ToolCallInputs();
        inputs.setToolCall(call);
        inputs.setToolName(toolName);
        inputs.setToolArgs(call.getArguments());
        inputs.setToolResult(output);
        AgentCallbackContext callbackContext = new AgentCallbackContext();
        callbackContext.setInputs(inputs);
        callbackContext.setSession(session);
        callbackContext.setExtra(new HashMap<>());
        return callbackContext;
    }

    private static Map<String, Object> resume(Map<String, Object> answer) {
        Map<String, Object> extra = new HashMap<>();
        extra.put(InterruptConstants.RESUME_USER_INPUT_KEY, Map.of(CALL, answer));
        return extra;
    }

    /** Session that keeps its state in memory. */
    private static final class TestSession implements AgentSessionApi {
        private final Map<String, Object> state = new HashMap<>();

        @Override
        public String getSessionId() {
            return SESSION;
        }

        @Override
        public Object getState(String key) {
            return state.get(key);
        }

        @Override
        public void updateState(Map<String, Object> data) {
            state.putAll(data);
        }

        @Override
        public void writeStream(Object data) {
        }

        @Override
        public Iterator<Object> streamIterator() {
            return new ArrayList<Object>().iterator();
        }
    }
}
