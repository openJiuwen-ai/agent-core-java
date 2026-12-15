/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package examples.agent_teams.minimal_team_demo;

import com.openjiuwen.agentteams.LeaderTeammateAgentTeam;
import com.openjiuwen.agentteams.monitor.MemberInfo;
import com.openjiuwen.agentteams.monitor.MessageInfo;
import com.openjiuwen.agentteams.monitor.TeamMonitor;
import com.openjiuwen.agentteams.schema.blueprint.TeamAgentSpec;
import com.openjiuwen.agentteams.schema.team.ModelPoolEntry;
import com.openjiuwen.agentteams.schema.team.TeamMemberSpec;
import com.openjiuwen.agentteams.schema.team.TeamRole;
import com.openjiuwen.core.runner.Runner;
import com.openjiuwen.core.session.stream.OutputSchema;

import java.util.Iterator;
import java.util.List;
import java.util.Map;

/**
 * 最小团队示例，与文档《AgentTeams.md》中的代码逐段对应。
 * <p>
 * 团队由 team_leader 和 researcher 两个成员组成，全部在当前进程内运行。第一轮把问题分派给 researcher，
 * 流在 team_leader 本轮结束时关闭；researcher 的回答稍后通过 send_message 进入团队存储，用 TeamMonitor 读取。
 * 等 team_leader 空闲后，第二轮让它转述 researcher 的回答。
 * </p>
 * <p>
 * 大模型配置从环境变量读取：{@code OPENJIUWEN_API_BASE}（OpenAI 兼容接口地址，以 /v1 结尾）、
 * {@code OPENJIUWEN_API_KEY}、{@code OPENJIUWEN_MODEL_NAME}。
 * </p>
 *
 * @since 2026-12-01
 */
public final class MinimalTeamDemo {

    private static final String LEADER = "team_leader";
    private static final String RESEARCHER = "researcher";
    private static final String SESSION = "demo_session";
    private static final long WAIT_SECONDS = 300;

    private MinimalTeamDemo() {
    }

    /**
     * 创建团队，分派问题，读取 researcher 的回复，再让 team_leader 转述。
     *
     * @param args 未使用
     * @throws InterruptedException 等待过程中被中断
     */
    public static void main(String[] args) throws InterruptedException {
        LeaderTeammateAgentTeam team = LeaderTeammateAgentTeam.fromSpec(createTeamSpec());
        Runner.start();
        try {
            // 第一轮只分派：流在 team_leader 本轮结束时关闭，这时 researcher 通常还没回复
            printStream(team.stream(Map.of("query", "请用 send_message 让 researcher 用两句话说明什么是多智能体协作，"
                    + "并让它把回答也用 send_message 汇报给你。消息发出即可，不用等它回复。"), SESSION));

            // researcher 的回复只进团队存储，用 TeamMonitor 轮询（团队存储在第一次 stream() 时才创建）
            TeamMonitor monitor = TeamMonitor.createMonitor(team.agent());
            List<MessageInfo> replies = waitForReply(monitor);
            if (replies.isEmpty()) {
                System.out.println("等待 " + WAIT_SECONDS + " 秒仍未收到 " + RESEARCHER + " 的回复，退出。");
                return;
            }
            System.out.println("[" + RESEARCHER + "] " + replies.get(replies.size() - 1).getContent());

            // team_leader 收到回复后会自己处理一轮（输出不进任何流），等它空闲再发起下一轮
            waitUntilIdle(monitor);
            printStream(team.stream(Map.of("query",
                    RESEARCHER + " 刚才发给你的回答是什么？请把它那两句话原样转述给我。"), SESSION));
        } finally {
            team.destroyTeam(true);
            Runner.stop();
        }
    }

    private static TeamAgentSpec createTeamSpec() {
        return TeamAgentSpec.builder()
                .name("demo_team")
                .description("最小团队示例：由 team_leader 分派问题，researcher 调研后汇报")
                .lifecycle("persistent")
                .teamMode("predefined")
                .spawnMode("inprocess")
                .storage("memory")
                .language("cn")
                .members(List.of(
                        TeamMemberSpec.builder().name(LEADER).role(TeamRole.LEADER)
                                .description("项目管理专家，负责拆解任务、分派给队友并汇总结果").build(),
                        TeamMemberSpec.builder().name(RESEARCHER).role(TeamRole.MEMBER)
                                .description("调研员，负责解答概念性问题。不需要读写文件或执行命令，"
                                        + "收到问题后直接用 send_message 把答案发给 team_leader").build()))
                .modelPool(List.of(ModelPoolEntry.builder()
                        .provider("openai")
                        .modelName(requireEnv("OPENJIUWEN_MODEL_NAME"))
                        .apiKey(requireEnv("OPENJIUWEN_API_KEY"))
                        .apiBaseUrl(requireEnv("OPENJIUWEN_API_BASE"))
                        .build()))
                .build();
    }

    /**
     * 消费一次流式输出：打印工具调用，流结束后打印最终回答。
     *
     * @param stream team.stream 返回的迭代器
     */
    private static void printStream(Iterator<Object> stream) {
        StringBuilder answer = new StringBuilder();
        while (stream.hasNext()) {
            OutputSchema chunk = (OutputSchema) stream.next();
            if (!(chunk.getPayload() instanceof Map<?, ?> payload)) {
                continue;
            }
            if ("tool_call".equals(String.valueOf(chunk.getType()))) {
                System.out.println("[" + LEADER + "] 调用工具 " + payload.get("tool_name")
                        + "，参数：" + truncate(String.valueOf(payload.get("arguments"))));
            } else if ("llm_output".equals(String.valueOf(chunk.getType())) && payload.get("content") != null) {
                answer.append(payload.get("content"));
            }
        }
        System.out.println("[" + LEADER + "] 最终回答：" + answer);
    }

    /**
     * 轮询团队存储，直到出现 researcher 发给 team_leader 的消息。
     *
     * @param monitor 团队监控
     * @return 收到的消息，超时则返回空列表
     * @throws InterruptedException 等待过程中被中断
     */
    private static List<MessageInfo> waitForReply(TeamMonitor monitor) throws InterruptedException {
        long deadline = System.currentTimeMillis() + WAIT_SECONDS * 1000;
        while (System.currentTimeMillis() < deadline) {
            // 参数依次是收件人、发件人
            List<MessageInfo> replies = monitor.getMessages(LEADER, RESEARCHER);
            if (!replies.isEmpty()) {
                return replies;
            }
            Thread.sleep(1000);
        }
        return List.of();
    }

    /**
     * 等 team_leader 连续两次轮询都处于 ready 状态。
     *
     * @param monitor 团队监控
     * @throws InterruptedException 等待过程中被中断
     */
    private static void waitUntilIdle(TeamMonitor monitor) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 60_000;
        int idleCount = 0;
        while (idleCount < 2 && System.currentTimeMillis() < deadline) {
            MemberInfo leader = monitor.getMember(LEADER);
            idleCount = leader != null && "ready".equals(leader.getStatus()) ? idleCount + 1 : 0;
            Thread.sleep(1000);
        }
    }

    private static String truncate(String text) {
        return text.length() > 120 ? text.substring(0, 120) + "…" : text;
    }

    private static String requireEnv(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) {
            throw new IllegalStateException("缺少环境变量 " + name + "，请按文档《AgentTeams.md》设置模型配置");
        }
        return value.trim();
    }
}
