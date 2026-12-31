本章节示例演示了如何基于openJiuwen平台，从创建预置组件到编排工作流，最终构建并执行一个完整的天气查询WorkflowAgent。通过本示例，可以了解到如下信息：

- 如何创建组件，具体包括以下openJiuwen的预置组件：开始组件、结束组件、大模型组件、插件组件、意图识别组件、提问器组件。
- 如何创建Workflow流程图。
- 如何创建和执行`WorkflowAgent`。

文中的代码均摘自示例类 `WeatherAgentDemo`，它位于独立的Maven工程 `examples/workflow_agent/weather_agent_demo/` 中。

# 应用设计流程

WorkflowAgent是一种专注于多步骤、任务导向的流程自动化Agent，通过严格遵循用户预定义的任务流程高效地执行复杂任务。用户可预先设定清晰的任务步骤、执行条件及角色分工，将任务拆解为多个可执行的子任务或工具，并通过组件间的拓扑连接与数据传递，逐步推进整个工作流，最终输出预期结果。其侧重于基于预设流程实现任务的规范化与高效化执行，适用于任务结构清晰、可分解为多个步骤的场景。

在本样例中，创建了一个天气查询工作流，确保能够按照预设的流程准确高效的查询到天气信息：

- 开始组件定义了工作流的输入参数规范。
- 意图识别组件判断用户请求的意图是否为查天气，如果是查天气意图，则路由到天气查询分支进行处理，否则路由到默认分支结束流程。
- 大模型组件用于对用户原始输入的query进行改写，自动补充当前日期信息和把地名转换为英文，方便提问器组件提取日期和地名信息。
- 提问器组件用于从改写后的query中提取日期和地名信息。
- 插件组件用于使用提问器提取的日期和地名作为入参，调用天气插件进行天气查询。
- 结束组件定义了工作流的输出结果格式。

![WorkflowAgent](../images/WorkflowAgent.png)

# 前提条件

JDK 版本应为 JDK 17 或更高版本。Maven 版本建议 3.9+。此外，还需要一个可以访问的 OpenAI 兼容大模型服务，其接口地址、API Key 和模型名通过环境变量传入，见[模型配置](#模型配置)。

# 添加 Maven 依赖

在 `pom.xml` 中添加 openJiuwen Java SDK 依赖：

```xml
<properties>
    <agent-core.version>0.1.17</agent-core.version>
</properties>

<dependencyManagement>
    <dependencies>
        <dependency>
            <groupId>com.openjiuwen</groupId>
            <artifactId>agent-core-java</artifactId>
            <version>${agent-core.version}</version>
            <type>pom</type>
            <scope>import</scope>
        </dependency>
    </dependencies>
</dependencyManagement>

<dependencies>
    <dependency>
        <groupId>com.openjiuwen</groupId>
        <artifactId>agent-core-java</artifactId>
        <version>${agent-core.version}</version>
    </dependency>
    <dependency>
        <groupId>ch.qos.logback</groupId>
        <artifactId>logback-classic</artifactId>
    </dependency>
</dependencies>
```

> **说明**
> `agent-core-java` 是 openJiuwen 的 Java SDK，`0.1.17` 是 Maven 中央仓库的已发布版本。`dependencyManagement` 中导入的是 SDK 的 BOM，用来统一管理 SDK 依赖的第三方库版本。SDK 只依赖 `slf4j-api`，不带日志实现，另加 `logback-classic` 作为日志实现，版本同样由 BOM 管理；示例工程用 `src/main/resources/logback.xml` 将日志级别设为 `INFO`。

# 创建Workflow流程

创建Workflow的整体流程如下：首先通过`Workflow`初始化工作流，指定`WorkflowCard`配置参数。接着定义各组件并将组件注册到工作流，并设置组件间的连接，从而完成整个工作流的创建。本示例设计的天气查询Workflow如下：用户输入 → 意图识别 → query改写 → 参数提取 → 调用天气API → 返回结果。下面的代码都是示例类`WeatherAgentDemo`中的静态方法。

## 初始化工作流

初始化工作流，指定`WorkflowCard`配置参数。示例代码如下：

```java
import com.openjiuwen.core.workflow.Workflow;
import com.openjiuwen.core.workflow.WorkflowCard;

WorkflowCard card = WorkflowCard.builder()
        .id("weather_workflow")
        .name("天气查询工作流")
        .version("1.0")
        .description("根据用户输入查询天气信息")
        .build();
Workflow workflow = new Workflow(card);
```

> **说明**
> 这段代码位于`createWorkflow()`方法的开头，该方法的完整代码见[编排组件到工作流](#编排组件到工作流)。

## 注册组件到工作流

根据任务需求创建核心组件实例，配置各组件的输入/输出规则，并将组件注册到工作流。本教程主要使用以下openJiuwen的预置组件：开始组件、结束组件、大模型组件、插件组件、意图识别组件、提问器组件。

### 开始组件

通过`Start`创建开始组件对象。开始组件作为工作流的开端，定义了工作流的输入参数规范。在本例中，开始组件的入参为固定输入参数`query`，类型为字符串，并且参数值引用自工作流的输入。示例代码如下：

```java
import com.openjiuwen.core.workflow.component.Start;

private static Start createStartComponent() {
    return new Start();
}
```

> **说明**
> 开始组件的输入参数`query`在注册到工作流时定义，见[编排组件到工作流](#编排组件到工作流)，其值引用自WorkflowAgent的输入，执行WorkflowAgent时输入中必须带有`query`字段。后续组件通过`${start.query}`引用开始组件输出的`query`。

### 结束组件

通过`End`创建结束组件对象。结束组件作为工作流的终止，定义了工作流的输出结果格式。示例代码如下：

```java
import com.openjiuwen.core.workflow.component.End;

private static End createEndComponent() {
    return new End();
}
```

> **说明**
> 一个Workflow只能有一个结束组件，查询天气分支和默认分支都连到这一个结束组件。本示例未配置`responseTemplate`，结束组件将收到的非空输入原样作为工作流结果输出，格式见[创建和执行WorkflowAgent](#创建和执行workflowagent)；配置`responseTemplate`后，输出为按模板渲染的内容。

### 大模型组件

通过`LLMComponent`创建大模型组件，用于智能改写用户的输入内容，使得后续组件能够更精确地处理和提取关键信息。示例代码如下：

```java
import com.openjiuwen.core.foundation.llm.schema.SystemMessage;
import com.openjiuwen.core.foundation.llm.schema.UserMessage;
import com.openjiuwen.core.workflow.component.llm.LLMCompConfig;
import com.openjiuwen.core.workflow.component.llm.LLMComponent;

import java.util.Map;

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
```

> **说明**
> 提示词模板中的`{{query}}`引用组件的输入`query`，`outputConfig`声明组件的输出字段`query`，后续组件通过`${llm.query}`引用。模型配置方法见[模型配置](#模型配置)。

### 意图识别组件

通过`IntentDetectionComponentImpl`构造意图识别组件，用于判断用户意图。`categoryNameList`列出要识别的意图类别，`classification_id`为 1 表示属于第一个类别，为 0 表示不属于任何类别。示例代码如下：

```java
import com.openjiuwen.core.workflow.component.llm.IntentDetectionCompConfig;
import com.openjiuwen.core.workflow.component.llm.IntentDetectionComponentImpl;

import java.util.List;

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
```

> **说明**
> `addBranch(条件, 目标节点, 分支名)`表示条件成立时跳转到目标节点：`classification_id == 1`时跳转到`llm`，`classification_id == 0`时跳转到`end`。通过`addBranch`指定目标节点后，不需要再用`addConnection`为意图识别组件连线。

### 提问器组件

通过`QuestionerComponent`创建提问器组件，用于从输入中提取结构化的参数信息。示例代码如下：

```java
import com.openjiuwen.core.workflow.component.llm.FieldInfo;
import com.openjiuwen.core.workflow.component.llm.QuestionerComponent;
import com.openjiuwen.core.workflow.component.llm.QuestionerConfig;

import java.util.List;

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
```

> **说明**
> `fieldNames`声明要提取的字段，`location`为必填，`date`为必填且默认值为`today`。输入中缺少必填信息时，工作流暂停并向用户追问，处理方法见《[人机交互](../高阶用法/人机交互.md)》。本示例的输入包含地点，不会触发追问。

### 插件组件

通过`ToolComponent`创建插件组件，将天气查询API封装为可调用的工具。`RestfulApiCard`描述接口的地址、请求方法和入参，`RestfulApi`负责发起调用，通过`bindTool`绑定到组件上。示例代码如下：

```java
import com.openjiuwen.core.foundation.tool.service_api.RestfulApi;
import com.openjiuwen.core.foundation.tool.service_api.RestfulApiCard;
import com.openjiuwen.core.workflow.component.tool.ToolComponent;
import com.openjiuwen.core.workflow.component.tool.ToolComponentConfig;

import java.util.List;
import java.util.Map;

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
```

> **说明**
> `inputParams`按 JSON Schema 格式描述接口入参，`location`和`date`与注册组件时的输入映射一一对应。接口返回后，组件输出中的`data`字段为响应内容，结束组件通过`${plugin.data}`引用。框架为 `http://localhost:8000/weather` 内置了模拟实现：连接被拒或返回 404 时由 `RestfulApi.localWeatherFixtureResponse` 返回固定的天气数据，本示例不依赖真实的天气服务。

### 模型配置

意图识别组件、大模型组件和提问器组件都需要调用大模型，共用下面的模型客户端配置和请求配置。`createModelClientConfig()`指定模型服务提供方、接口地址和 API Key，`createModelRequestConfig()`指定模型名称，两者的参数均通过`requireEnv()`从环境变量读取。示例代码如下：

```java
import com.openjiuwen.core.foundation.llm.schema.ModelClientConfig;
import com.openjiuwen.core.foundation.llm.schema.ModelRequestConfig;
import com.openjiuwen.core.foundation.llm.schema.ProviderType;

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
```

运行示例前需要设置以下环境变量：

| 环境变量 | 含义 |
|------|------|
| `OPENJIUWEN_API_BASE` | OpenAI 兼容接口的地址，以 `/v1` 结尾，不要拼上 `/chat/completions` |
| `OPENJIUWEN_API_KEY` | 访问模型服务的 API Key |
| `OPENJIUWEN_MODEL_NAME` | 模型名称 |

> **说明**
> Linux、macOS 下执行`export OPENJIUWEN_API_BASE=...`设置环境变量，Windows CMD 下执行`set OPENJIUWEN_API_BASE=...`；在 IDE 中运行时，将这三个变量添加到运行配置中。变量未设置时，`requireEnv()`抛出`IllegalStateException`并提示缺少的变量名。

## 编排组件到工作流

将各个组件注册到工作流中，并定义组件之间的输入输出数据流和连接关系。示例代码如下：

```java
import com.openjiuwen.core.workflow.Workflow;
import com.openjiuwen.core.workflow.WorkflowCard;

import java.util.Map;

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
```

> **说明**
> 注册组件时，第 3 个参数为组件的输入映射：`${query}`取工作流的输入，`${节点id.输出字段}`取其它组件的输出。组件之间的执行顺序由`addConnection`决定；意图识别组件的两个分支已通过`addBranch`指定目标节点，不需要再连线。

# 创建和执行WorkflowAgent

完成工作流编排后，通过`WorkflowAgentConfig.builder()`配置并创建`WorkflowAgent`。示例代码如下：

```java
import com.openjiuwen.core.application.schema.WorkflowAgentConfig;
import com.openjiuwen.core.application.workflow.WorkflowAgent;

private static WorkflowAgent createAgent() {
    WorkflowAgentConfig config = WorkflowAgentConfig.builder()
            .id("weather_agent")
            .description("天气查询agent")
            .build();
    return new WorkflowAgent(config);
}
```

> **说明**
> 只注册一个工作流时，WorkflowAgent直接执行该工作流。注册多个工作流时，WorkflowAgent先调用大模型选择要执行的工作流，需要配置agent级别的模型和提示词，详见《[WorkflowAgent支持多工作流跳转](../高阶用法/WorkflowAgent支持多工作流跳转.md)》。

创建 WorkflowAgent 后，通过`addWorkflows`注册上述工作流，并启动`Runner`执行。`main`方法如下：

```java
import com.openjiuwen.core.controller.schema.ControllerOutput;
import com.openjiuwen.core.runner.Runner;
import com.openjiuwen.core.workflow.WorkflowOutput;

import java.util.List;
import java.util.Map;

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
```

> **说明**
> `inputs`中的`conversation_id`标识一次会话，`query`为用户的问题。`runAgent`的后两个参数分别为会话对象和模型上下文，本示例传`null`，由框架按`conversation_id`管理会话状态。工作流执行完成时，返回值中的`output`为`WorkflowOutput`，其`result`为结束组件的输出，形如`{output={weather=…}}`，`weather`为插件组件返回的天气数据；走默认分支时结果为`{output={}}`。

`examples/workflow_agent/weather_agent_demo/`中的`WeatherAgentDemo`为上述代码组成的完整类。设置环境变量后，在该目录下执行`mvn -q compile exec:java`运行示例（首次运行需要联网下载依赖），也可以在IDE中直接运行`WeatherAgentDemo`的`main`方法。

在自己的工程中用命令行运行时，需在 `pom.xml` 中配置 exec-maven-plugin 的 `mainClass`，或执行`mvn -q compile exec:java -Dexec.mainClass=<主类全名>`；JDK 17 下还需将 `project.build.sourceEncoding` 设为 `UTF-8`。

最终输出结果为：

```
{output={weather={location=Shanghai, temperature=18℃ - 26℃, condition=晴}}}
```

> **说明**
> 运行时输出的框架`INFO`日志、`ConnectorPoolManager`信息为日志提示，不影响结果。`location`为大模型将"上海"改写成的英文地名，使用其他模型时可能不同。
