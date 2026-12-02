/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package examples.workflow_agent.weather_agent_demo;

import com.openjiuwen.core.application.schema.WorkflowAgentConfig;
import com.openjiuwen.core.application.workflow.WorkflowAgent;
import com.openjiuwen.core.controller.schema.ControllerOutput;
import com.openjiuwen.core.foundation.llm.schema.ModelClientConfig;
import com.openjiuwen.core.foundation.llm.schema.ModelRequestConfig;
import com.openjiuwen.core.foundation.llm.schema.ProviderType;
import com.openjiuwen.core.foundation.llm.schema.SystemMessage;
import com.openjiuwen.core.foundation.llm.schema.UserMessage;
import com.openjiuwen.core.foundation.tool.service_api.RestfulApi;
import com.openjiuwen.core.foundation.tool.service_api.RestfulApiCard;
import com.openjiuwen.core.runner.Runner;
import com.openjiuwen.core.workflow.Workflow;
import com.openjiuwen.core.workflow.WorkflowCard;
import com.openjiuwen.core.workflow.WorkflowOutput;
import com.openjiuwen.core.workflow.component.End;
import com.openjiuwen.core.workflow.component.Start;
import com.openjiuwen.core.workflow.component.llm.FieldInfo;
import com.openjiuwen.core.workflow.component.llm.IntentDetectionCompConfig;
import com.openjiuwen.core.workflow.component.llm.IntentDetectionComponentImpl;
import com.openjiuwen.core.workflow.component.llm.LLMCompConfig;
import com.openjiuwen.core.workflow.component.llm.LLMComponent;
import com.openjiuwen.core.workflow.component.llm.QuestionerComponent;
import com.openjiuwen.core.workflow.component.llm.QuestionerConfig;
import com.openjiuwen.core.workflow.component.tool.ToolComponent;
import com.openjiuwen.core.workflow.component.tool.ToolComponentConfig;

import java.util.List;
import java.util.Map;

/**
 * 天气查询 WorkflowAgent 示例，与文档《构建WorkflowAgent.md》中的代码逐段对应。
 * <p>
 * 工作流：开始 → 意图识别 →（查询天气）大模型改写 → 提问器 → 天气插件 → 结束；
 * 默认分支：意图识别 → 结束。示例只执行一个固定的问题；输入里带了地点，提问器不会追问。
 * </p>
 * <p>
 * 大模型配置从环境变量读取：{@code OPENJIUWEN_API_BASE}（OpenAI 兼容接口地址，以 /v1 结尾）、
 * {@code OPENJIUWEN_API_KEY}、{@code OPENJIUWEN_MODEL_NAME}。天气插件访问
 * {@code http://localhost:8000/weather}，框架为这个地址内置了模拟实现，不需要真实的天气服务。
 * </p>
 *
 * @since 2026-11-28
 */
public final class WeatherAgentDemo {

    private WeatherAgentDemo() {
    }

    /**
     * 创建 WorkflowAgent、注册工作流，然后执行一次并打印工作流的结果。
     *
     * @param args 未使用
     */
    public static void main(String[] args) {
        WorkflowAgent agent = createAgent();
        agent.addWorkflows(List.of(createWorkflow()));
        try {
            Runner.start().toCompletableFuture().join();

            Map<String, Object> inputs = Map.of("conversation_id", "12345", "query", "上海今天天气如何");
            ControllerOutput output = (ControllerOutput) Runner.runAgent(agent, inputs, null, null);
            WorkflowOutput workflowOutput = (WorkflowOutput) output.getDataAsMap().get("output");
            System.out.println(workflowOutput.getResult());
        } finally {
            Runner.stop().toCompletableFuture().join();
        }
    }

    // ==================== 创建 WorkflowAgent ====================

    private static WorkflowAgent createAgent() {
        WorkflowAgentConfig config = WorkflowAgentConfig.builder()
                .id("weather_agent")
                .description("天气查询agent")
                .build();
        return new WorkflowAgent(config);
    }

    // ==================== 创建工作流 ====================

    private static Workflow createWorkflow() {
        WorkflowCard card = WorkflowCard.builder()
                .id("weather_workflow")
                .name("天气查询工作流")
                .version("1.0")
                .description("根据用户输入查询天气信息")
                .build();
        Workflow workflow = new Workflow(card);

        workflow.setStartComp("start", createStartComponent(), Map.of("query", "${query}"));
        workflow.addWorkflowComp("intent", createIntentDetectionComponent(), Map.of("query", "${start.query}"));
        workflow.addWorkflowComp("llm", createLLMComponent(), Map.of("query", "${start.query}"));
        workflow.addWorkflowComp("questioner", createQuestionerComponent(), Map.of("query", "${llm.query}"));
        workflow.addWorkflowComp("plugin", createPluginComponent(), Map.of(
                "location", "${questioner.location}",
                "date", "${questioner.date}"));
        // 查询天气分支和默认分支都连到结束组件；默认分支不经过插件组件，结束组件收不到 weather
        workflow.setEndComp("end", createEndComponent(), Map.of("weather", "${plugin.data}"));

        workflow.addConnection("start", "intent");
        workflow.addConnection("llm", "questioner");
        workflow.addConnection("questioner", "plugin");
        workflow.addConnection("plugin", "end");
        return workflow;
    }

    // ==================== 创建组件 ====================

    private static Start createStartComponent() {
        return new Start();
    }

    /**
     * 一个 Workflow 只能有一个结束组件，所以两个分支都连到这里。
     * 不配置 responseTemplate 时，结束组件把收到的非空输入原样作为工作流结果输出。
     */
    private static End createEndComponent() {
        return new End();
    }

    /** 改写用户输入：补上日期、把地名转成英文，方便提问器提取。 */
    private static LLMComponent createLLMComponent() {
        LLMCompConfig config = new LLMCompConfig();
        config.setModelClientConfig(createModelClientConfig());
        config.setModelConfig(createModelRequestConfig());
        config.setSystemPromptTemplate(new SystemMessage("你是一个查询改写助手。"));
        config.setUserPromptTemplate(new UserMessage(
                "请改写下面的查询：补上当前日期，并把地名转成英文，只输出改写结果。查询：{{query}}"));
        config.setResponseFormat(Map.of("type", "text"));
        config.setOutputConfig(Map.of("query", Map.of("type", "string", "required", true)));
        return new LLMComponent(config);
    }

    private static IntentDetectionComponentImpl createIntentDetectionComponent() {
        IntentDetectionCompConfig config = new IntentDetectionCompConfig();
        config.setUserPrompt("请判断用户的意图是否为查询天气");
        config.setCategoryNameList(List.of("查询某地天气"));
        config.setModelClientConfig(createModelClientConfig());
        config.setModelConfig(createModelRequestConfig());

        IntentDetectionComponentImpl component = new IntentDetectionComponentImpl(config);
        component.addBranch("${intent.classification_id} == 0", List.of("end"), "默认分支");
        component.addBranch("${intent.classification_id} == 1", List.of("llm"), "查询天气分支");
        return component;
    }

    private static QuestionerComponent createQuestionerComponent() {
        List<FieldInfo> keyFields = List.of(
                FieldInfo.builder().fieldName("location").description("地点").cnFieldName("地点")
                        .required(true).build(),
                FieldInfo.builder().fieldName("date").description("时间").cnFieldName("时间")
                        .required(true).defaultValue("today").build());
        QuestionerConfig config = new QuestionerConfig();
        config.setModelClientConfig(createModelClientConfig());
        config.setModelConfig(createModelRequestConfig());
        config.setExtractFieldsFromResponse(true);
        config.setFieldNames(keyFields);
        config.setWithChatHistory(false);
        return new QuestionerComponent(config);
    }

    private static ToolComponent createPluginComponent() {
        RestfulApiCard weatherCard = RestfulApiCard.builder()
                .name("WeatherReporter")
                .description("天气查询插件")
                .url("http://localhost:8000/weather")
                .method("GET")
                .inputParams(Map.of(
                        "type", "object",
                        "properties", Map.of(
                                "location", Map.of("type", "string", "description", "天气查询的地点，必须为英文"),
                                "date", Map.of("type", "string", "description", "天气查询的时间，格式为YYYY-MM-DD")),
                        "required", List.of("location", "date")))
                .build();
        return new ToolComponent(new ToolComponentConfig()).bindTool(new RestfulApi(weatherCard));
    }

    // ==================== 模型与外部服务配置 ====================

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
            throw new IllegalStateException("缺少环境变量 " + name + "，请按文档《构建WorkflowAgent.md》设置模型配置");
        }
        return value.trim();
    }
}
