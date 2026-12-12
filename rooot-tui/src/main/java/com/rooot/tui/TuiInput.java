package com.rooot.tui;

import com.googlecode.lanterna.input.KeyStroke;
import com.googlecode.lanterna.input.KeyType;
import java.util.List;

/** 与屏幕绘制分开的输入状态机，便于用普通按键对象测试两种模式。 */
final class TuiInput {
    private static final int MAX_CHARS = 65536;
    private final StringBuilder text = new StringBuilder();
    private boolean editing;
    private volatile List<String> skills = List.of();

    void skills(List<String> names) { skills = List.copyOf(names); }

    Result key(KeyStroke key, boolean canSend, boolean interactive) {
        Character character = key.getCharacter();
        if (key.getKeyType() == KeyType.EOF || (key.isCtrlDown() && character != null
                && Character.toLowerCase(character) == 'q')) return new Result(true, true, null);
        if (!editing) {
            if (character != null && !key.isCtrlDown() && (character == 'q' || character == 'Q'))
                return new Result(true, true, null);
            if (interactive && character != null && !key.isCtrlDown() && (character == 'i' || character == 'I')) {
                editing = true;
                return new Result(true, false, null);
            }
            return new Result(false, false, null);
        }
        if (key.getKeyType() == KeyType.Escape) { editing = false; return new Result(true, false, null); }
        if (key.getKeyType() == KeyType.Tab && text.toString().startsWith("/") && text.indexOf(" ") < 0) {
            String prefix = text.substring(1);
            List<String> matches = skills.stream().filter(name -> name.startsWith(prefix)).toList();
            if (matches.size() == 1) {
                text.setLength(0);
                text.append('/').append(matches.getFirst()).append(' ');
            }
            return new Result(true, false, null);
        }
        if (key.getKeyType() == KeyType.Enter) {
            if (!canSend || text.toString().isBlank()) return new Result(true, false, null);
            String content = text.toString();
            text.setLength(0);
            return new Result(true, false, content);
        }
        if (key.getKeyType() == KeyType.Backspace && !text.isEmpty()) {
            int index = text.offsetByCodePoints(text.length(), -1);
            text.delete(index, text.length());
        } else if (key.isCtrlDown() && character != null && Character.toLowerCase(character) == 'o') {
            if (text.length() < MAX_CHARS) text.append('\n');
        } else if (key.getKeyType() == KeyType.Character && character != null && !key.isCtrlDown()
                && text.length() < MAX_CHARS) {
            text.append(character);
        }
        return new Result(true, false, null);
    }

    String footer(boolean busy, boolean interactive) {
        if (!interactive) return "观察模式 | q 退出 | Tab 选择工具";
        if (!editing) return "浏览 | i 输入 | q 退出 | Tab 选工具 | Enter 展开";
        return (busy ? "等待本轮结束 | " : "输入 | Enter 发送 | Ctrl+O 换行 | Esc 浏览 | ")
                + "> " + text.toString().replace("\n", " ↵ ");
    }
    boolean editing() { return editing; }
    record Result(boolean consumed, boolean quit, String content) { }
}
