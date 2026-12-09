package com.rooot.tui;

import java.util.ArrayList;
import java.util.List;
import org.commonmark.node.*;
import org.commonmark.parser.Parser;

/** 把 CommonMark 语法树转成终端行及样式片段；原始消息仍由会话文件保存。 */
final class MarkdownRenderer {
    private static final Parser PARSER = Parser.builder().build();
    private final List<Line> lines = new ArrayList<>();
    private final List<Segment> current = new ArrayList<>();
    private boolean bold;
    private boolean code;
    private int listDepth;
    private int ordered;

    static List<Line> render(String raw) {
        MarkdownRenderer renderer = new MarkdownRenderer();
        renderer.visit(PARSER.parse(raw));
        renderer.finishLine();
        while (renderer.lines.size() > 1 && renderer.lines.getLast().text().isEmpty()) renderer.lines.removeLast();
        return List.copyOf(renderer.lines);
    }

    private void visit(Node node) {
        if (node instanceof Text text) { append(text.getLiteral()); return; }
        if (node instanceof SoftLineBreak || node instanceof HardLineBreak) { finishLine(); return; }
        if (node instanceof Code inline) {
            boolean before = code; code = true; append(inline.getLiteral()); code = before; return;
        }
        if (node instanceof FencedCodeBlock fenced) { codeBlock(fenced.getLiteral()); return; }
        if (node instanceof IndentedCodeBlock indented) { codeBlock(indented.getLiteral()); return; }
        boolean oldBold = bold;
        if (node instanceof StrongEmphasis || node instanceof Heading) bold = true;
        if (node instanceof BulletList || node instanceof OrderedList) {
            listDepth++;
            int oldOrdered = ordered;
            ordered = node instanceof OrderedList list ? list.getMarkerStartNumber() : 0;
            children(node);
            ordered = oldOrdered;
            listDepth--;
        } else if (node instanceof ListItem) {
            append("  ".repeat(Math.max(0, listDepth - 1)) + (ordered > 0 ? ordered++ + ". " : "• "));
            children(node);
            if (!current.isEmpty()) finishLine();
        } else {
            children(node);
            if ((node instanceof Paragraph || node instanceof Heading) && !current.isEmpty()) finishLine();
        }
        bold = oldBold;
    }

    private void children(Node node) {
        for (Node child = node.getFirstChild(); child != null; child = child.getNext()) visit(child);
    }
    private void codeBlock(String text) {
        boolean old = code; code = true;
        String[] parts = text.split("\\n", -1);
        for (int i = 0; i < parts.length; i++) {
            if (i == parts.length - 1 && parts[i].isEmpty()) break;
            append("    " + parts[i]); finishLine();
        }
        code = old;
    }
    private void append(String text) { if (!text.isEmpty()) current.add(new Segment(text, bold, code)); }
    private void finishLine() {
        String text = current.stream().map(Segment::text).reduce("", String::concat);
        lines.add(new Line(text, List.copyOf(current)));
        current.clear();
    }
    record Segment(String text, boolean bold, boolean code) { }
    record Line(String text, List<Segment> segments) { }
}
