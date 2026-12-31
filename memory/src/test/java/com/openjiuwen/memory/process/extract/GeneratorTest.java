package com.openjiuwen.memory.process.extract;

import com.openjiuwen.core.foundation.llm.Model;
import com.openjiuwen.core.foundation.llm.ModelInvokeOptions;
import com.openjiuwen.core.foundation.llm.schema.AssistantMessage;
import com.openjiuwen.core.foundation.llm.schema.BaseMessage;
import com.openjiuwen.core.memory.config.AgentMemoryConfig;
import com.openjiuwen.memory.manage.mem_model.BaseMemoryUnit;
import com.openjiuwen.memory.manage.mem_model.DataIdManager;
import com.openjiuwen.memory.manage.mem_model.FragmentMemoryUnit;
import com.openjiuwen.memory.manage.mem_model.MemoryType;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;

class GeneratorTest {

    @AfterEach
    void clearPromptCache() {
        com.openjiuwen.memory.prompt.PromptApplier.getInstance().clearCache();
    }

    @Test
    void genAllMemoryFiltersFragmentTypesByIndependentSwitches() {
        Model model = modelWithResponses(
                """
                        ```json
                        {
                          "has_key_information": true,
                          "variables": [],
                          "summary": "summary"
                        }
                        ```
                        """,
                """
                        ```json
                        {
                          "user_profile": ["profile"],
                          "semantic_memory": ["semantic"],
                          "episodic_memory": ["episodic"]
                        }
                        ```
                        """);

        AgentMemoryConfig config = AgentMemoryConfig.builder()
                .enableUserProfile(true)
                .enableSemanticMemory(false)
                .enableEpisodicMemory(true)
                .build();

        Map<String, List<BaseMemoryUnit>> memories = new Generator(new DataIdManager()).genAllMemory(Map.of(
                "scope_id", "scope-1",
                "user_id", "user-1",
                "messages", List.of(new BaseMessage("user", "I like Java")),
                "history_messages", List.of(),
                "config", config,
                "base_chat_model", model,
                "message_mem_id", "msg-1",
                "timestamp", "2026-05-11T00:00:00",
                "summary_max_token", 128,
                "forbidden_variables", ""
        )).toCompletableFuture().join();

        assertTrue(memories.containsKey(MemoryType.USER_PROFILE.getValue()));
        assertFalse(memories.containsKey(MemoryType.SEMANTIC_MEMORY.getValue()));
        assertTrue(memories.containsKey(MemoryType.EPISODIC_MEMORY.getValue()));
        assertTrue(memories.containsKey(MemoryType.SUMMARY.getValue()));
    }

    @Test
    void genAllMemoryAcceptsPythonFragmentItemShapes() {
        Model model = modelWithResponses(
                """
                        ```json
                        {
                          "has_key_information": true,
                          "variables": [],
                          "summary": ""
                        }
                        ```
                        """,
                """
                        ```json
                        {
                          "user_profile": [
                            "plain profile",
                            {"content": "content profile"},
                            {"other": "fallback profile"}
                          ]
                        }
                        ```
                        """);

        Map<String, List<BaseMemoryUnit>> memories = new Generator(new DataIdManager()).genAllMemory(Map.of(
                "scope_id", "scope-1",
                "user_id", "user-1",
                "messages", List.of(new BaseMessage("user", "I like Java")),
                "history_messages", List.of(),
                "config", AgentMemoryConfig.builder().enableSummaryMemory(false).build(),
                "base_chat_model", model,
                "message_mem_id", "msg-1",
                "timestamp", "2026-05-11T00:00:00",
                "summary_max_token", 128,
                "forbidden_variables", ""
        )).toCompletableFuture().join();

        List<String> contents = memories.get(MemoryType.USER_PROFILE.getValue()).stream()
                .map(unit -> ((FragmentMemoryUnit) unit).getContent())
                .toList();

        assertEquals(List.of("plain profile", "content profile", "{other=fallback profile}"), contents);
    }

    private static Model modelWithResponses(String... responses) {
        Model model = mock(Model.class);
        Deque<AssistantMessage> remaining = new ArrayDeque<>();
        for (String response : responses) {
            remaining.add(new AssistantMessage(response));
        }
        doAnswer(invocation -> CompletableFuture.completedFuture(remaining.removeFirst()))
                .when(model)
                .invoke(anyList(), any(ModelInvokeOptions.class));
        return model;
    }
}
