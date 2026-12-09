package com.rooot.tui;

import static org.junit.jupiter.api.Assertions.*;

import com.googlecode.lanterna.TerminalSize;
import com.googlecode.lanterna.input.KeyStroke;
import com.googlecode.lanterna.input.KeyType;
import com.googlecode.lanterna.screen.TerminalScreen;
import com.googlecode.lanterna.terminal.virtual.DefaultVirtualTerminal;
import com.rooot.common.protocol.JsonCodec;
import java.util.Map;
import org.junit.jupiter.api.Test;

class TuiInteractionTest {
    @Test
    void inputModeKeepsQAsTextAndSupportsMultilineAndBusy() {
        TuiInput input = new TuiInput();
        assertTrue(input.key(new KeyStroke('i', false, false), true, true).consumed());
        assertTrue(input.editing());
        input.key(new KeyStroke('q', false, false), true, true);
        input.key(new KeyStroke('o', true, false), true, true);
        input.key(new KeyStroke('中', false, false), true, true);
        assertNull(input.key(new KeyStroke(KeyType.Enter), false, true).content());
        assertEquals("q\n中", input.key(new KeyStroke(KeyType.Enter), true, true).content());
        assertFalse(input.key(new KeyStroke(KeyType.Escape), true, true).quit());
        assertFalse(input.editing());
        assertTrue(input.key(new KeyStroke('q', false, false), true, true).quit());
        assertTrue(input.key(new KeyStroke('q', true, false), true, true).quit());
    }

    @Test
    void markdownStaysRawWhileStreamingThenRendersStyledTerminalCells() throws Exception {
        TuiState state = new TuiState();
        String markdown = "# 标题\n\n普通 **粗体**\n\n- 条目\n\n```java\nint x = 1;\n```";
        state.event(JsonCodec.readTree(JsonCodec.write(Map.of("type", "llm.token", "run_id", "r1", "token", markdown))));
        assertTrue(state.view(20).lines().contains("# 标题"));
        state.event(JsonCodec.readTree("{\"type\":\"llm.usage\",\"run_id\":\"r1\"}"));
        assertTrue(state.view(20).lines().contains("标题"));
        assertTrue(state.view(20).lines().contains("普通 粗体"));
        assertTrue(state.view(20).lines().contains("• 条目"));
        assertTrue(state.view(20).lines().contains("    int x = 1;"));
        DefaultVirtualTerminal terminal = new DefaultVirtualTerminal(new TerminalSize(80, 12));
        TerminalScreen screen = new TerminalScreen(terminal);
        screen.startScreen();
        try {
            RoootTui.render(screen, state);
            assertEquals('标', terminal.getCharacter(0, 1).getCharacter());
            assertTrue(terminal.getCharacter(0, 1).isBold());
            assertTrue(terminal.getCharacter(5, 2).isBold());
        } finally {
            screen.stopScreen();
        }
    }

    @Test
    void globalObserverKeepsInterleavedRunsInSeparateBlocks() {
        TuiState state = new TuiState();
        state.observing(true);
        state.event(JsonCodec.readTree("{\"type\":\"llm.token\",\"run_id\":\"r1\",\"token\":\"一\"}"));
        state.event(JsonCodec.readTree("{\"type\":\"llm.token\",\"run_id\":\"r2\",\"token\":\"二\"}"));
        state.event(JsonCodec.readTree("{\"type\":\"llm.token\",\"run_id\":\"r1\",\"token\":\"甲\"}"));
        assertTrue(state.view(20).lines().contains("一甲"));
        assertTrue(state.view(20).lines().contains("二"));
        assertTrue(state.view(20).lines().stream().anyMatch(line -> line.contains("r1")));
        assertTrue(state.view(20).lines().stream().anyMatch(line -> line.contains("r2")));
        state.event(JsonCodec.readTree("{\"type\":\"tool.call_started\",\"run_id\":\"r1\","
                + "\"tool_use_id\":\"t1\",\"tool_name\":\"read_file\",\"params\":{}}"));
        assertTrue(state.view(20).lines().stream().anyMatch(line -> line.contains("read_file [r1]")));
    }

    @Test
    void longerInputIsPreservedUntilItIsSent() {
        TuiInput input = new TuiInput();
        input.key(new KeyStroke('i', false, false), true, true);
        for (int i = 0; i < 4096; i++) input.key(new KeyStroke('中', false, false), true, true);
        assertEquals("中".repeat(4096), input.key(new KeyStroke(KeyType.Enter), true, true).content());
    }
}
