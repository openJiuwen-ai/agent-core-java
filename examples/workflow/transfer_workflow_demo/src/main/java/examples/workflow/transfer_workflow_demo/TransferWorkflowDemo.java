/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package examples.workflow.transfer_workflow_demo;

import com.openjiuwen.core.foundation.llm.schema.ModelClientConfig;
import com.openjiuwen.core.foundation.llm.schema.ModelRequestConfig;
import com.openjiuwen.core.foundation.llm.schema.ProviderType;
import com.openjiuwen.core.session.WorkflowSession;
import com.openjiuwen.core.session.interaction.InteractiveInput;
import com.openjiuwen.core.session.stream.OutputSchema;
import com.openjiuwen.core.session.stream.StreamMode;
import com.openjiuwen.core.workflow.Workflow;
import com.openjiuwen.core.workflow.WorkflowCard;
import com.openjiuwen.core.workflow.WorkflowChunk;
import com.openjiuwen.core.workflow.WorkflowExecutionState;
import com.openjiuwen.core.workflow.WorkflowOutput;
import com.openjiuwen.core.workflow.WorkflowSessions;
import com.openjiuwen.core.workflow.component.End;
import com.openjiuwen.core.workflow.component.Start;
import com.openjiuwen.core.workflow.component.llm.FieldInfo;
import com.openjiuwen.core.workflow.component.llm.LLMCompConfig;
import com.openjiuwen.core.workflow.component.llm.LLMComponent;
import com.openjiuwen.core.workflow.component.llm.QuestionerComponent;
import com.openjiuwen.core.workflow.component.llm.QuestionerConfig;

import java.util.Iterator;
import java.util.List;
import java.util.Map;

/**
 * 转账服务 Workflow 示例，与文档《构建工作流.md》中的代码逐段对应。
 * <p>
 * 第一条工作流为 开始 → 提问器 → 结束：输入“我要转账”没有转账金额，提问器追问后工作流返回
 * {@code INPUT_REQUIRED}，示例用固定的回复“2000元”恢复执行并输出结果。
 * 第二条工作流为 开始 → 大模型组件 → 结束，以流式方式输出模型的回答。
 * </p>
 * <p>
 * 大模型配置从环境变量读取：{@code OPENJIUWEN_API_BASE}（OpenAI 兼容接口地址，以 /v1 结尾）、
 * {@code OPENJIUWEN_API_KEY}、{@code OPENJIUWEN_MODEL_NAME}。
 * </p>
 *
 * @since 2026-11-30
 */
public final class TransferWorkflowDemo {

    private TransferWorkflowDemo() {
    }

    /**
     * 依次执行 invoke 示例和 stream 示例。
     *
     * @param args 未使用
     */
    public static void main(String[] args) {
        ModelClientConfig clientConfig = createModelClientConfig();
        ModelRequestConfig requestConfig = createModelRequestConfig();

        runInvokeExample(clientConfig, requestConfig);
        runStreamExample(clientConfig, requestConfig);
    }

    /**
     * Step 1 到 Step 5：创建工作流，执行 invoke(...)，在提问器要求补充金额时恢复执行。
     */
    private static void runInvokeExample(ModelClientConfig clientConfig, ModelRequestConfig requestConfig) {
        Map<String, Object> inputSchema = Map.of(
                "type", "object",
                "properties", Map.of(
                        "query", Map.of(
                                "type", "string",
                                "description", "用户输入"
                        )
                ),
                "required", List.of("query")
        );

        WorkflowCard card = WorkflowCard.builder()
                .id("transfer_flow")
                .name("转账服务")
                .version("1.0")
                .description("补齐转账金额并返回最终结果")
                .inputParams(inputSchema)
                .build();

        Workflow workflow = new Workflow(card);
        workflow.setStartComp(
                "start",
                new Start(),
                Map.of("query", "${query}"),
                null
        );

        QuestionerConfig questionerConfig = new QuestionerConfig();
        questionerConfig.setModelClientConfig(clientConfig);
        questionerConfig.setModelConfig(requestConfig);
        questionerConfig.setQuestionContent("请补充转账金额，必须是数字或带货币单位的金额描述。");
        questionerConfig.setExtractFieldsFromResponse(true);
        questionerConfig.setFieldNames(List.of(
                FieldInfo.builder()
                        .fieldName("amount")
                        .description("转账金额，必须是数字或带货币单位的金额描述。")
                        .required(true)
                        .build()
        ));
        questionerConfig.setWithChatHistory(false);
        questionerConfig.setMaxResponse(10);

        workflow.addWorkflowComp(
                "questioner",
                new QuestionerComponent(questionerConfig),
                Map.of("query", "${start.query}"),
                null
        );

        workflow.setEndComp(
                "end",
                new End(Map.of(
                        "responseTemplate", "转账服务完成，记录的转账金额为 {{amount}}。"
                )),
                Map.of("amount", "${questioner.amount}"),
                null
        );

        workflow.addConnection("start", "questioner");
        workflow.addConnection("questioner", "end");

        WorkflowSession session = WorkflowSessions.createWorkflowSession("conversation-001");

        WorkflowOutput output = workflow.invoke(
                Map.of("query", "我要转账"),
                session,
                null
        );

        if (WorkflowExecutionState.INPUT_REQUIRED.equals(output.getState())) {
            InteractiveInput reply = new InteractiveInput();
            reply.update("questioner", "2000元");

            output = workflow.invoke(reply, session, null);
        }

        if (WorkflowExecutionState.COMPLETED.equals(output.getState())) {
            System.out.println(output.getResult());
        }
    }

    /**
     * Step 6：带大模型组件的流式工作流，执行 stream(...) 并打印输出帧。
     */
    private static void runStreamExample(ModelClientConfig clientConfig, ModelRequestConfig requestConfig) {
        LLMCompConfig llmConfig = new LLMCompConfig();
        llmConfig.setModelClientConfig(clientConfig);
        llmConfig.setModelConfig(requestConfig);
        llmConfig.setTemplateContent(List.of(
                Map.of("role", "system", "content", "你是一个简洁的助手。"),
                Map.of("role", "user", "content", "{{query}}")
        ));
        llmConfig.setResponseFormat(Map.of("type", "text"));
        llmConfig.setOutputConfig(Map.of(
                "answer", Map.of(
                        "type", "string",
                        "description", "模型回答",
                        "required", true
                )
        ));

        Workflow streamWorkflow = new Workflow();
        streamWorkflow.setStartComp("start", new Start(), Map.of("query", "${query}"), null);
        streamWorkflow.addWorkflowComp(
                "llm",
                new LLMComponent(llmConfig),
                Map.of("query", "${start.query}"),
                null
        );

        streamWorkflow.setEndComp(
                "end",
                new End(Map.of("responseTemplate", "{{answer}}")),
                null,
                null,
                Map.of("answer", "${llm.answer}"),
                null,
                "streaming"
        );

        streamWorkflow.addConnection("start", "llm");
        streamWorkflow.addStreamConnection("llm", "end");

        Iterator<WorkflowChunk> chunks = streamWorkflow.stream(
                Map.of("query", "请用一句话介绍什么是工作流"),
                WorkflowSessions.createWorkflowSession(),
                null,
                List.of(StreamMode.OUTPUT)
        );

        while (chunks.hasNext()) {
            WorkflowChunk chunk = chunks.next();
            if (chunk instanceof OutputSchema output) {
                System.out.println(output.getPayload());
            }
        }
    }

    // ==================== 模型配置 ====================

    private static ModelClientConfig createModelClientConfig() {
        return ModelClientConfig.builder()
                .clientProvider(ProviderType.OPEN_AI)
                .apiBase(requireEnv("OPENJIUWEN_API_BASE"))
                .apiKey(requireEnv("OPENJIUWEN_API_KEY"))
                .build();
    }

    private static ModelRequestConfig createModelRequestConfig() {
        return ModelRequestConfig.builder()
                .modelName(requireEnv("OPENJIUWEN_MODEL_NAME"))
                .build();
    }

    private static String requireEnv(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) {
            throw new IllegalStateException("缺少环境变量 " + name + "，请按文档《构建工作流.md》设置模型配置");
        }
        return value.trim();
    }
}
