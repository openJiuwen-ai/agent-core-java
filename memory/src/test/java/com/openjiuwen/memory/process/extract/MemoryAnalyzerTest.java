package com.openjiuwen.memory.process.extract;

import com.openjiuwen.core.common.schema.Param;
import com.openjiuwen.core.foundation.llm.Model;
import com.openjiuwen.core.foundation.llm.ModelInvokeOptions;
import com.openjiuwen.core.foundation.llm.schema.AssistantMessage;
import com.openjiuwen.core.foundation.llm.schema.BaseMessage;
import com.openjiuwen.core.memory.config.AgentMemoryConfig;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;
import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

class MemoryAnalyzerTest {

    private static final String ANALYZER_RESPONSE = """
            ```json
            {
              "has_key_information": true,
              "variables": [],
              "summary": "summary"
            }
            ```
            """;

    @AfterEach
    void clearPromptCache() {
        com.openjiuwen.memory.prompt.PromptApplier.getInstance().clearCache();
    }

    @Test
    void analyzeInjectsForbiddenVariablesIntoPrompt() {
        Model model = modelWithResponse(ANALYZER_RESPONSE);

        AgentMemoryConfig config = AgentMemoryConfig.builder()
                .memVariables(List.of(Param.string("nickname", "user nickname", false)))
                .build();

        MemoryAnalyzerResult result = MemoryAnalyzer.analyze(
                List.of(new BaseMessage("user", "My name is XiaoWang")),
                List.of(new BaseMessage("assistant", "hello")),
                model,
                config,
                128,
                null,
                "PHONE_NUMBER,ID_NUMBER"
        ).toCompletableFuture().join();

        assertNotNull(result);
        ArgumentCaptor<List<BaseMessage>> inputCaptor = ArgumentCaptor.forClass(List.class);
        verify(model).invoke(inputCaptor.capture(), any(ModelInvokeOptions.class));
        String prompt = inputCaptor.getValue().get(0).getContentAsString();
        assertTrue(prompt.contains("PHONE_NUMBER,ID_NUMBER"));
        assertTrue(prompt.contains("nickname"));
        assertTrue(prompt.contains("variable_key"));
    }

    @Test
    void analyzePreservesWhitespaceForbiddenVariablesAsProvided() {
        Model model = modelWithResponse(ANALYZER_RESPONSE);

        MemoryAnalyzerResult result = MemoryAnalyzer.analyze(
                List.of(new BaseMessage("user", "hello")),
                null,
                model,
                AgentMemoryConfig.builder().build(),
                64,
                null,
                "  "
        ).toCompletableFuture().join();

        assertNotNull(result);
        ArgumentCaptor<List<BaseMessage>> inputCaptor = ArgumentCaptor.forClass(List.class);
        verify(model).invoke(inputCaptor.capture(), any(ModelInvokeOptions.class));
        String prompt = inputCaptor.getValue().get(0).getContentAsString();
        assertFalse(prompt.contains("None"));
    }

    @Test
    void analyzeParsesReturnedVariables() {
        Model model = modelWithResponse(
                """
                        ```json
                        {
                          "has_key_information": true,
                          "variables": [
                            {"variable_key": "nickname", "variable_value": "XiaoWang"}
                          ],
                          "summary": "User nickname is XiaoWang"
                        }
                        ```
                        """);

        MemoryAnalyzerResult result = MemoryAnalyzer.analyze(
                List.of(new BaseMessage("user", "My name is XiaoWang")),
                null,
                model,
                AgentMemoryConfig.builder()
                        .memVariables(List.of(Param.string("nickname", "user nickname", false)))
                        .build(),
                64,
                null,
                null
        ).toCompletableFuture().join();

        assertEquals(1, result.getVariables().size());
        assertEquals("nickname", result.getVariables().get(0).getVariableKey());
        assertEquals("XiaoWang", result.getVariables().get(0).getVariableValue());
        assertEquals("User nickname is XiaoWang", result.getSummary());
    }

    private static Model modelWithResponse(String response) {
        Model model = mock(Model.class);
        doReturn(CompletableFuture.completedFuture(new AssistantMessage(response)))
                .when(model)
                .invoke(anyList(), any(ModelInvokeOptions.class));
        return model;
    }
}
