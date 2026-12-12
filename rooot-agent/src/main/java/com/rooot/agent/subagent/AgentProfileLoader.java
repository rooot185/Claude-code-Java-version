package com.rooot.agent.subagent;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

/** 加载子 Agent 的角色。项目级定义覆盖用户级和内建定义。 */
public final class AgentProfileLoader {
    private static final Map<String, Profile> BUILTINS = Map.of(
            "general", new Profile("你是通用助手，请完成给定的独立子任务。", Set.of("read_file", "list_dir", "write_file", "bash", "task_create", "task_get", "task_list", "task_update", "spawn_agent", "agent_result")),
            "planner", new Profile("你负责分析目标、读取上下文并制定可执行计划。", Set.of("read_file", "list_dir", "task_create", "task_update")),
            "executor", new Profile("你负责按计划执行，并报告结果和遇到的问题。", Set.of("read_file", "list_dir", "write_file", "bash", "task_list", "task_update")),
            "reviewer", new Profile("你负责审查实际结果，报告问题和风险。", Set.of("read_file", "list_dir", "bash")));

    public Profile load(Path workspace, Path home, String name) throws IOException {
        if (name == null || !name.matches("[a-zA-Z0-9_-]+")) return null;
        List<Path> roots = home == null ? List.of(workspace.resolve(".rooot/agents"))
                : List.of(workspace.resolve(".rooot/agents"), home.resolve(".rooot/agents"));
        for (Path root : roots) {
            Path file = root.resolve(name + ".yaml");
            if (!Files.isRegularFile(file)) continue;
            try {
                Object data = new Yaml(new SafeConstructor(new LoaderOptions())).load(Files.readString(file));
                if (!(data instanceof Map<?, ?> map) || !(map.get("system_prompt") instanceof String prompt)
                        || !(map.get("allowed_tools") instanceof List<?> tools)
                        || tools.stream().anyMatch(item -> !(item instanceof String))) {
                    throw new IOException("角色配置需要 system_prompt 和 allowed_tools 字符串列表");
                }
                return new Profile(prompt, Set.copyOf(tools.stream().map(String.class::cast).toList()));
            } catch (RuntimeException e) {
                throw new IOException("无法解析角色配置", e);
            }
        }
        return BUILTINS.get(name);
    }

    public record Profile(String prompt, Set<String> allowedTools) { }
}
