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
    private Block currentLlm;
    private String selectedTool = "";
    private String status = "正在连接 Core…";
    private int scrollOffset;
    private boolean revealSelection;
    private View lastView = new View("", List.of(), List.of());

    synchronized void status(String value) {
        status = value;
    }

    synchronized void event(JsonNode event) {
        String type = text(event, "type");
        if ("llm.token".equals(type)) {
            if (currentLlm == null || currentLlm.text.length() >= MAX_TOKEN_CHARS) {
                currentLlm = Block.text("");
                add(currentLlm);
            }
            currentLlm.text.append(text(event, "token"));
            return;
        }
        // 非 token 事件表示当前连续文本结束；下次模型输出会创建新的块。
        currentLlm = null;
        switch (type) {
            case "run.started" -> addText("▶ run " + text(event, "run_id") + "  " + text(event, "goal"));
            case "step.started" -> addText("  step " + text(event, "step") + " planning…");
            case "step.finished" -> addText("  step " + text(event, "step") + " done");
            case "tool.call_started" -> {
                String key = toolKey(event);
                Block block = Block.tool(key, text(event, "tool_name"), text(event, "params"));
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
            case "run.finished" -> addText("■ run " + text(event, "status") + "  " + text(event, "steps") + " steps");
            case "llm.usage" -> addText("  usage in=" + text(event, "input_tokens") + " out=" + text(event, "output_tokens"));
            case "log.line" -> addText(text(event, "level") + " " + text(event, "message"));
            default -> { }
        }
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
        for (Line line : all.subList(start, end)) {
            lines.add(line.text());
            ids.add(line.toolId());
        }
        lastView = new View(status, List.copyOf(lines), List.copyOf(ids));
        return lastView;
    }

    private List<Line> flatten() {
        List<Line> result = new ArrayList<>();
        for (Block block : blocks) {
            if (!block.tool) {
                addLines(result, block.text.toString(), "");
                continue;
            }
            String selected = block.id.equals(selectedTool) ? ">" : " ";
            String disclosure = block.expanded ? "▾" : "▸";
            String state = !block.finished ? "…" : block.failed ? "✗" : "✓";
            String params = preview(block.params, 70);
            result.add(new Line(selected + " " + disclosure + " tool " + block.name + " " + state
                    + (block.elapsed.isEmpty() ? "" : " " + block.elapsed + "ms") + " " + params, block.id));
            if (block.expanded) {
                addLines(result, "    参数: " + block.params, block.id);
                addLines(result, "    输出: " + block.output, block.id);
            }
        }
        return result;
    }

    private static void addLines(List<Line> result, String text, String id) {
        for (String line : text.split("\\R", -1)) result.add(new Line(line, id));
    }

    private void addText(String value) { add(Block.text(value)); }

    private void add(Block block) {
        blocks.add(block);
        if (blocks.size() > MAX_BLOCKS) {
            Block removed = blocks.removeFirst();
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

    private record Line(String text, String toolId) { }
    record View(String status, List<String> lines, List<String> toolIds) { }
}
