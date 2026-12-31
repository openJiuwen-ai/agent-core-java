package com.example.searchplugin;

import com.openjiuwen.core.events.EventTypes;
import com.openjiuwen.core.events.ExtensionEventBus;
import com.openjiuwen.core.events.SimpleEvent;
import com.openjiuwen.core.events.dto.PromptSectionInput;
import com.openjiuwen.core.events.dto.ToolCallInput;
import com.openjiuwen.core.events.dto.ToolCallOutput;
import com.openjiuwen.core.extension.descriptor.PluginDescriptor;
import com.openjiuwen.core.extension.model.PluginState;
import com.openjiuwen.core.extension.service.PluginService;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

/**
 * 插件示例运行入口：演示 install → enable → dispatch → disable → uninstall 全生命周期。
 *
 * <p>运行方式：{@code mvn -q compile exec:java}
 *
 * <p>流程说明：
 * <ol>
 *   <li>用 Maven 把本工程打成 jar（插件类 + META-INF/jiuwen-plugin.yaml）</li>
 *   <li>{@link PluginService} 创建插件运行时（插件主目录指向 target/plugin-home）</li>
 *   <li>install 该 jar → enable → 通过 EventBus 派发 tool.call / prompt.section 验证插件生效</li>
 *   <li>disable → uninstall，验证 handler 撤出与 onDestroy 回调</li>
 * </ol>
 */
public final class PluginDemoMain {

    private PluginDemoMain() {
    }

    public static void main(String[] args) throws Exception {
        Path workDir = Path.of(System.getProperty("demo.workdir", "target"));
        Path pluginHome = workDir.resolve("plugin-home");
        Files.createDirectories(pluginHome);

        // ---- 0. 准备插件 jar：把本工程的 classes + 描述符打成 zip
        Path pluginJar = buildPluginJar(workDir);

        // ---- 1. 创建插件运行时（门面入口）
        try (PluginService runtime = PluginService.create(pluginHome, "demo-1.0.0")) {
            var manager = runtime.manager();
            ExtensionEventBus bus = runtime.eventBus();

            // ---- 2. 安装
            PluginDescriptor descriptor = manager.install(pluginJar);
            System.out.println("[demo] installed : id=" + descriptor.id()
                    + " version=" + descriptor.version()
                    + " state=" + manager.getState(descriptor.id()));
            dumpHandlers(bus, "after install");

            // ---- 3. 启用：声明批量发布到总线，插件对 dispatch 可见
            manager.enable(descriptor.id());
            System.out.println("[demo] enabled   : state=" + manager.getState(descriptor.id()));
            dumpHandlers(bus, "after enable");

            // ---- 4. 派发 tool.call：插件注册的 search 工具被执行
            ToolCallOutput tool = bus.dispatch(SimpleEvent.patternAware(
                    EventTypes.TOOL_CALL,
                    new ToolCallInput("search", Map.of("query", "插件化改造"), "demo-call-1"),
                    ToolCallInput.class,
                    ToolCallOutput.class));
            System.out.println("[demo] tool.call : " + tool.result());

            // ---- 5. 派发 prompt.section：插件贡献的片段被渲染
            String section = bus.dispatch(SimpleEvent.patternAware(
                    EventTypes.PROMPT_SECTION,
                    new PromptSectionInput("search_hint"),
                    PromptSectionInput.class,
                    String.class));
            System.out.println("[demo] section   : " + section);

            // ---- 6. 快照
            System.out.println("[demo] snapshot  : " + runtime.snapshot());

            // ---- 7. 停用：handler 从总线撤出
            manager.disable(descriptor.id());
            dumpHandlers(bus, "after disable");
            ToolCallOutput afterDisable = bus.dispatch(SimpleEvent.patternAware(
                    EventTypes.TOOL_CALL,
                    new ToolCallInput("search", Map.of("query", "x"), "demo-call-2"),
                    ToolCallInput.class,
                    ToolCallOutput.class));
            System.out.println("[demo] after disable, tool.call -> " + afterDisable);

            // ---- 8. 卸载：等待在飞调用排空后销毁
            var removed = manager.uninstall(descriptor.id());
            System.out.println("[demo] uninstalled: drained=" + removed.isDrained()
                    + " state=" + manager.getState(descriptor.id()));
            System.out.println("[demo] onDestroy 回调见上方 [SearchPlugin] onDestroy 日志"
                    + "（插件类由插件类加载器加载，与宿主隔离）");
        }

        System.out.println("[demo] DONE");
    }

    /** 打 zip：classes + META-INF/jiuwen-plugin.yaml（安装器接受 zip/jar）。 */
    private static Path buildPluginJar(Path workDir) throws Exception {
        Path classes = workDir.resolve("classes");
        Path target = workDir.resolve("searchplugin-1.0.0.zip");
        try (var zip = new java.util.zip.ZipOutputStream(Files.newOutputStream(target))) {
            Files.walk(classes).filter(Files::isRegularFile).forEach(file -> {
                String entryName = classes.relativize(file).toString().replace('\\', '/');
                try {
                    zip.putNextEntry(new java.util.zip.ZipEntry(entryName));
                    Files.copy(file, zip);
                    zip.closeEntry();
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            });
        }
        System.out.println("[demo] plugin jar built: " + target);
        return target;
    }

    /** 打印总线上当前的 handler 数量，便于观察插件启用/停用前后的变化。 */
    private static void dumpHandlers(ExtensionEventBus bus, String phase) {
        System.out.println("[demo] handlers@" + phase + ": " + bus.getHandlers("*").size() + " 个");
    }
}
