/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package examples.react_agent.weather_react_agent_demo;

import com.openjiuwen.core.foundation.llm.schema.ModelClientConfig;
import com.openjiuwen.core.foundation.llm.schema.ModelRequestConfig;
import com.openjiuwen.core.foundation.llm.schema.ProviderType;
import com.openjiuwen.core.foundation.tool.service_api.RestfulApi;
import com.openjiuwen.core.foundation.tool.service_api.RestfulApiCard;
import com.openjiuwen.core.runner.Runner;
import com.openjiuwen.core.session.AgentSessionApi;
import com.openjiuwen.core.singleagent.agents.ReActAgent;
import com.openjiuwen.core.singleagent.agents.ReActAgentConfig;
import com.openjiuwen.core.singleagent.schema.AgentCard;

import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;

/**
 * 天气查询 ReActAgent 示例，与文档《构建ReActAgent.md》中的代码逐段对应。
 * <p>
 * 示例注册一个天气查询插件，由 ReActAgent 决定是否调用插件，再结合插件的返回生成回答。
 * 插件访问 {@code http://localhost:8000/weather}，框架为这个地址内置了模拟实现，不需要真实的天气服务。
 * </p>
 * <p>
 * 大模型配置从环境变量读取：{@code OPENJIUWEN_API_BASE}（OpenAI 兼容接口地址，以 /v1 结尾）、
 * {@code OPENJIUWEN_API_KEY}、{@code OPENJIUWEN_MODEL_NAME}。
 * </p>
 *
 * @since 2026-11-30
 */
public final class WeatherReActAgentDemo {

    private WeatherReActAgentDemo() {
    }

    /**
     * 创建 ReActAgent，注册天气查询插件，然后执行一次并打印结果。
     *
     * @param args 未使用
     */
    public static void main(String[] args) {
        ReActAgent reactAgent = new ReActAgent(createAgentCard()).configure(createReActConfig());

        RestfulApi tool = createWeatherTool();
        Runner.resourceMgr().addTool(tool);
        reactAgent.getAbilityManager().add(tool.getCard());

        Object result = reactAgent.invoke(Map.of("query", "查询杭州的天气"), (AgentSessionApi) null);
        System.out.println("ReActAgent 最终输出结果：" + result);
    }

    private static AgentCard createAgentCard() {
        return AgentCard.builder()
                .id("react_agent_123")
                .description("AI助手")
                .build();
    }

    private static ReActAgentConfig createReActConfig() {
        ReActAgentConfig reactConfig = new ReActAgentConfig();
        reactConfig.setModelConfigObj(createModelRequestConfig());
        reactConfig.setModelClientConfig(createModelClientConfig());
        reactConfig.setPromptTemplate(createPromptTemplate());
        return reactConfig;
    }

    private static List<Map<String, String>> createPromptTemplate() {
        String systemPrompt = "你是一个AI助手，在适当的时候调用合适的工具，帮助我完成任务！\n"  // 人设&任务目标
                + "今天的日期为：" + buildCurrentDate() + "\n"                       // 当前日期
                + "注意：1. 如果用户请求中未指定具体时间，则默认为今天。";                // 约束限制
        return List.of(Map.of("role", "system", "content", systemPrompt));
    }

    private static String buildCurrentDate() {
        return LocalDate.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd"));
    }

    private static RestfulApi createWeatherTool() {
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
        return new RestfulApi(weatherCard);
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
                .temperature(0.8)
                .topP(0.9)
                .build();
    }

    private static String requireEnv(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) {
            throw new IllegalStateException("缺少环境变量 " + name + "，请按文档《构建ReActAgent.md》设置模型配置");
        }
        return value.trim();
    }
}
