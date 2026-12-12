package com.rooot.tui;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import tools.jackson.databind.JsonNode;

/**
 * 网络线程只更新状态，终端线程再把状态转成屏幕行。
 * 文本和工具调用都作为“块”保存，展开详情不会破坏原有的事件顺序。
 */
final class TuiState {
    private static final int MAX_BLOCKS = 5000;
    private static final int MAX_TOKEN_CHARS = 1024 * 1024;
    private final List<Block> blocks = new ArrayList<>();
    private final Map<String, Block> pendingTools = new LinkedHashMap<>();
    // 全局观察时多个 run 可交错输出，按 run 分别累积，不能把不同回答拼到一起。
    private final Map<String, Block> currentLlm = new LinkedHashMap<>();
    private final Map<String, JsonNode> approvals = new LinkedHashMap<>();
    private int approvalChoice;
    private boolean observing;
    private String selectedTool = "";
    private String status = "正在连接 Core…";
    private String contextStatus = "";
    private int scrollOffset;
    private boolean revealSelection;
    private View lastView = new View("", List.of(), List.of(), List.of());

    synchronized void observing(boolean value) { observing = value; }

    synchronized void clearConversation() {
        blocks.clear();
        pendingTools.clear();
        currentLlm.clear();
        approvals.clear();
        selectedTool = "";
        scrollOffset = 0;
        contextStatus = "";
    }

    synchronized void status(String value) {
        status = value;
    }

    synchronized void event(JsonNode event) {
        String type = text(event, "type");
        String runId = text(event, "run_id");
        if ("llm.token".equals(type)) {
            Block current = currentLlm.get(runId);
            if (current == null || current.text.length() >= MAX_TOKEN_CHARS) {
                if (observing && !runId.isEmpty()) addText("  [run " + runId + "]");
                current = Block.text("");
                currentLlm.put(runId, current);
                add(current);
            }
            current.text.append(text(event, "token"));
            return;
        }
        // 本 run 的非 token 事件表示流结束，此时才把 Markdown 原文转换为显示样式。
        Block complete = currentLlm.remove(runId);
        if (complete != null) complete.markdown = MarkdownRenderer.render(complete.text.toString());
        switch (type) {
            case "skill.invoked" -> addText("◆ Skill /" + text(event, "skill_name"));
            case "subagent.started" -> addText("  ↳ 子 Agent " + runId + " 开始：" + text(event, "description"));
            case "subagent.finished" -> addText("  ↳ 子 Agent " + runId + " 结束：" + text(event, "status"));
            case "run.started" -> addText("▶ run " + text(event, "run_id") + "  " + text(event, "goal"));
            case "step.started" -> addText("  step " + text(event, "step") + " planning…");
            case "step.finished" -> addText("  step " + text(event, "step") + " done");
            case "tool.call_started" -> {
                String key = toolKey(event);
                String name = text(event, "tool_name");
                // 全局观察时不同 run 的工具事件也可能交错，摘要应能看出来源。
                if (observing && !runId.isEmpty()) name += " [" + runId + "]";
                Block block = Block.tool(key, name, text(event, "params"));
                pendingTools.put(key, block);
                add(block);
                if (selectedTool.isEmpty()) selectedTool = key;
            }
            case "tool.call_finished", "tool.call_failed" -> {
                Block block = pendingTools.remove(toolKey(event));
                if (block != null) {
                    block.finished = true;
                    block.failed = "tool.call_failed".equals(type);
                    block.output = block.failed ? text(event, "error_message") : text(event, "output");
                    block.elapsed = text(event, "elapsed_ms");
                }
            }
            case "permission.requested" -> {
                if (!observing) {
                    approvals.put(text(event, "request_id"), event);
                    approvalChoice = 0;
                    addText("🔒 审批 " + text(event, "tool_name") + "\n" + wrap(text(event, "params"), 60));
                }
            }
            case "permission.resolved" -> {
                if (approvals.remove(text(event, "request_id")) != null)
                    addText("  审批结果: " + text(event, "decision"));
            }
            case "run.finished" -> {
                // 运行被取消时可能没有单独的 resolved 事件；不能留下无法回答的旧审批。
                boolean removed = approvals.values().removeIf(request -> runId.equals(text(request, "run_id")));
                if (removed) addText("  审批随运行结束");
                addText("■ run " + (observing ? runId + " " : "")
                        + text(event, "status") + "  " + text(event, "steps") + " steps");
            }
            case "llm.usage" -> addText("  usage in=" + text(event, "input_tokens") + " out=" + text(event, "output_tokens"));
            case "context.usage" -> {
                JsonNode known = event.get("known");
                if (known != null && known.asBoolean() && event.get("percentage") != null) {
                    contextStatus = "上下文 " + String.format(java.util.Locale.ROOT, "%.1f%%", event.get("percentage").asDouble())
                            + "（最近请求, " + text(event, "window_source") + "）";
                } else contextStatus = "上下文用量未知（" + text(event, "window_source") + "）";
            }
            case "context.compacted" -> {
                contextStatus = "压缩完成，待下次请求统计";
                addText("  上下文" + ("manual".equals(text(event, "mode")) ? "手动" : "自动") + "压缩完成");
            }
            case "context.compaction_failed" -> addText("  上下文压缩失败，保留原历史；后续请求仍可能超限");
            case "log.line" -> addText(text(event, "level") + " " + text(event, "message"));
            default -> { }
        }
    }

    synchronized JsonNode approval() { return approvals.isEmpty() ? null : approvals.values().iterator().next(); }
    synchronized void moveApproval(int delta) { approvalChoice = Math.floorMod(approvalChoice + delta, 4); }
    synchronized String approvalDecision() {
        return List.of("allow_once", "always_allow", "deny_once", "always_deny").get(approvalChoice);
    }
    synchronized String approvalFooter() {
        return "审批 y允许一次 a始终允许 n拒绝一次 d始终拒绝 | 当前:"
                + List.of("允许一次", "始终允许", "拒绝一次", "始终拒绝").get(approvalChoice)
                + " ↑↓ Enter";
    }
    private static String wrap(String value, int width) {
        StringBuilder result = new StringBuilder();
        for (int offset = 0; offset < value.length(); offset += width) {
            if (offset > 0) result.append('\n');
            result.append(value, offset, Math.min(offset + width, value.length()));
        }
        return result.toString();
    }

    synchronized void scroll(int delta) {
        int size = flatten().size();
        scrollOffset = Math.max(0, Math.min(size, scrollOffset + delta));
        revealSelection = false;
    }

    /** Tab / Shift+Tab 在工具调用之间移动；下一次绘制时让选中项进入视野。 */
    synchronized void selectTool(boolean backwards) {
        List<String> ids = blocks.stream().filter(block -> block.tool).map(block -> block.id).toList();
        if (ids.isEmpty()) return;
        int index = ids.indexOf(selectedTool);
        int next = index < 0 ? 0 : Math.floorMod(index + (backwards ? -1 : 1), ids.size());
        selectedTool = ids.get(next);
        revealSelection = true;
    }

    synchronized void toggleSelected() {
        for (Block block : blocks) {
            if (block.tool && block.id.equals(selectedTool)) {
                block.expanded = !block.expanded;
                revealSelection = true;
                return;
            }
        }
    }

    /** 行号相对于内容区，不包含第一行状态栏。 */
    synchronized void toggleRow(int row) {
        if (row < 0 || row >= lastView.toolIds().size()) return;
        String id = lastView.toolIds().get(row);
        if (!id.isEmpty()) {
            selectedTool = id;
            toggleSelected();
        }
    }

    synchronized View view(int height) {
        List<Line> all = flatten();
        int visible = Math.max(0, height);
        int end = Math.max(0, all.size() - scrollOffset);
        int start = Math.max(0, end - visible);
        if (revealSelection && visible > 0) {
            int selected = -1;
            for (int i = 0; i < all.size(); i++) {
                if (all.get(i).toolId().equals(selectedTool)) {
                    selected = i;
                    break;
                }
            }
            if (selected >= 0 && selected < start) {
                start = selected;
                end = Math.min(all.size(), start + visible);
            } else if (selected >= end) {
                end = selected + 1;
                start = Math.max(0, end - visible);
            }
            scrollOffset = all.size() - end;
            revealSelection = false;
        }
        List<String> lines = new ArrayList<>();
        List<String> ids = new ArrayList<>();
        List<List<MarkdownRenderer.Segment>> styles = new ArrayList<>();
        for (Line line : all.subList(start, end)) {
            lines.add(line.text());
            ids.add(line.toolId());
            styles.add(line.segments());
        }
        lastView = new View(status + (contextStatus.isEmpty() ? "" : " | " + contextStatus),
                List.copyOf(lines), List.copyOf(ids), List.copyOf(styles));
        return lastView;
    }

    private List<Line> flatten() {
        List<Line> result = new ArrayList<>();
        for (Block block : blocks) {
            if (!block.tool) {
                if (block.markdown == null) {
                    addLines(result, block.text.toString(), "");
                } else {
                    for (MarkdownRenderer.Line line : block.markdown)
                        result.add(new Line(line.text(), "", line.segments()));
                }
                continue;
            }
            String selected = block.id.equals(selectedTool) ? ">" : " ";
            String disclosure = block.expanded ? "▾" : "▸";
            String state = !block.finished ? "…" : block.failed ? "✗" : "✓";
            String params = preview(block.params, 70);
            result.add(new Line(selected + " " + disclosure + " tool " + block.name + " " + state
                    + (block.elapsed.isEmpty() ? "" : " " + block.elapsed + "ms") + " " + params, block.id, List.of()));
            if (block.expanded) {
                addLines(result, "    参数: " + block.params, block.id);
                addLines(result, "    输出: " + block.output, block.id);
            }
        }
        return result;
    }

    private static void addLines(List<Line> result, String text, String id) {
        for (String line : text.split("\\R", -1)) result.add(new Line(line, id, List.of()));
    }

    private void addText(String value) { add(Block.text(value)); }

    private void add(Block block) {
        blocks.add(block);
        if (blocks.size() > MAX_BLOCKS) {
            Block removed = blocks.removeFirst();
            currentLlm.values().removeIf(candidate -> candidate == removed);
            if (removed.tool) pendingTools.remove(removed.id);
            if (removed.id.equals(selectedTool)) selectedTool = "";
        }
    }

    private static String preview(String value, int limit) {
        String oneLine = value.replace('\n', ' ').replace('\r', ' ');
        return oneLine.length() <= limit ? oneLine : oneLine.substring(0, limit) + "…";
    }

    private static String toolKey(JsonNode event) {
        return text(event, "run_id") + ":" + text(event, "tool_use_id");
    }

    private static String text(JsonNode event, String field) {
        JsonNode value = event.get(field);
        if (value == null || value.isNull()) return "";
        return value.isString() ? value.stringValue() : value.toString();
    }

    private static final class Block {
        final boolean tool;
        final String id;
        final String name;
        final String params;
        final StringBuilder text = new StringBuilder();
        String output = "";
        String elapsed = "";
        boolean finished;
        boolean failed;
        boolean expanded;
        List<MarkdownRenderer.Line> markdown;

        private Block(boolean tool, String id, String name, String params) {
            this.tool = tool;
            this.id = id;
            this.name = name;
            this.params = params;
        }

        static Block text(String text) {
            Block block = new Block(false, "", "", "");
            block.text.append(text);
            return block;
        }

        static Block tool(String id, String name, String params) {
            return new Block(true, id, name, params);
        }
    }

    private record Line(String text, String toolId, List<MarkdownRenderer.Segment> segments) { }
    record View(String status, List<String> lines, List<String> toolIds,
                List<List<MarkdownRenderer.Segment>> styles) { }
}
