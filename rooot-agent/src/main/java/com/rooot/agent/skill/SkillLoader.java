package com.rooot.agent.skill;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

/** 查找 Skill，并把 Markdown 文件头和提示词正文分开。 */
public final class SkillLoader {
    private static final Pattern FRONTMATTER = Pattern.compile("\\A---\\s*\\R(.*?)\\R---\\s*\\R", Pattern.DOTALL);
    private static final Map<String, Skill> BUILTINS = Map.of(
            "review", new Skill("review", "审查代码", "请审查以下目标并报告问题：\n$ARGUMENTS",
                    Set.of("read_file", "list_dir", "bash")),
            "orchestrate", new Skill("orchestrate", "协调子任务", "你是协调者。依次委派 planner 制定计划、executor 执行、reviewer 审查。向每个子任务提供完整上下文并汇总结果：\n$ARGUMENTS",
                    Set.of("spawn_agent", "agent_result", "task_create", "task_get", "task_list", "task_update")),
            "init", new Skill("init", "了解项目", "请分析项目并将结构、技术栈和常用命令写入 .rooot/context.md：\n$ARGUMENTS",
                    Set.of("read_file", "list_dir", "write_file", "bash")),
            "summarize", new Skill("summarize", "总结会话", "请总结当前会话的目标、完成情况和遗留问题，并通过 note_save 保存为 session_summary：\n$ARGUMENTS",
                    Set.of("note_save")));

    private final Path workspace;
    private final Path userHome;

    public SkillLoader(Path workspace, Path userHome) {
        this.workspace = workspace;
        this.userHome = userHome;
    }

    /** 项目级优先于用户级，再回退到程序内建定义。 */
    public Skill resolve(String name) throws IOException {
        if (name == null || !name.matches("[a-zA-Z0-9_-]+")) return null;
        for (Path root : roots()) {
            for (Path file : List.of(root.resolve(name + ".md"), root.resolve(name).resolve("SKILL.md"))) {
                if (Files.isRegularFile(file)) return parse(name, Files.readString(file, StandardCharsets.UTF_8));
            }
        }
        return BUILTINS.get(name);
    }

    private List<Path> roots() {
        if (userHome == null) return List.of(workspace.resolve(".rooot/skills"));
        return List.of(workspace.resolve(".rooot/skills"), userHome.resolve(".rooot/skills"));
    }

    /** 补全只需要名称，实际调用时仍重新加载文件，避免缓存旧权限。 */
    public List<String> listNames() throws IOException {
        Set<String> names = new TreeSet<>(BUILTINS.keySet());
        for (Path root : roots()) {
            if (!Files.isDirectory(root)) continue;
            try (var entries = Files.list(root)) {
                entries.forEach(path -> {
                    String name = path.getFileName().toString();
                    if (Files.isRegularFile(path) && name.endsWith(".md")) name = name.substring(0, name.length() - 3);
                    else if (!(Files.isDirectory(path) && Files.isRegularFile(path.resolve("SKILL.md")))) return;
                    if (name.matches("[a-zA-Z0-9_-]+")) names.add(name);
                });
            }
        }
        return List.copyOf(names);
    }

    private Skill parse(String name, String text) throws IOException {
        Matcher match = FRONTMATTER.matcher(text);
        if (!match.find()) return new Skill(name, "", text.strip(), Set.of());
        try {
            // SafeConstructor 只读取普通 YAML 数据，避免把配置反序列化为任意 Java 对象。
            Object loaded = new Yaml(new SafeConstructor(new LoaderOptions())).load(match.group(1));
            if (!(loaded instanceof Map<?, ?> values)) throw new IOException("Skill 文件头必须是 YAML 对象");
            Object description = values.get("description");
            Object rawTools = values.get("allowed_tools");
            Set<String> tools = Set.of();
            if (rawTools != null) {
                if (!(rawTools instanceof List<?> list) || list.stream().anyMatch(item -> !(item instanceof String))) {
                    throw new IOException("allowed_tools 必须是字符串列表");
                }
                tools = Set.copyOf(list.stream().map(String.class::cast).toList());
            }
            return new Skill(name, description instanceof String value ? value : "", text.substring(match.end()).strip(), tools);
        } catch (RuntimeException e) {
            throw new IOException("无法解析 Skill 文件", e);
        }
    }

    public record Skill(String name, String description, String prompt, Set<String> allowedTools) {
        public String render(String arguments) {
            return prompt.replace("$ARGUMENTS", arguments);
        }
    }
}
