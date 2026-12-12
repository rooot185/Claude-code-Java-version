package com.rooot.tui;

import com.googlecode.lanterna.TerminalSize;
import com.googlecode.lanterna.TerminalTextUtils;
import com.googlecode.lanterna.SGR;
import com.googlecode.lanterna.TextColor;
import com.googlecode.lanterna.graphics.TextGraphics;
import com.googlecode.lanterna.input.KeyStroke;
import com.googlecode.lanterna.input.KeyType;
import com.googlecode.lanterna.input.BasicCharacterPattern;
import com.googlecode.lanterna.input.InputDecoder;
import com.googlecode.lanterna.input.MouseAction;
import com.googlecode.lanterna.input.MouseActionType;
import com.googlecode.lanterna.screen.TerminalScreen;
import com.googlecode.lanterna.terminal.MouseCaptureMode;
import com.googlecode.lanterna.terminal.ansi.ANSITerminal;
import com.rooot.common.config.ConfigException;
import com.rooot.common.config.ConfigLoader;
import com.rooot.common.config.RoootConfig;
import com.rooot.common.transport.SocketClient;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.jline.terminal.Attributes;
import org.jline.terminal.Terminal;
import org.jline.terminal.TerminalBuilder;

/** 独立的事件观察程序；不使用模型密钥，也不在这个进程运行 Agent。 */
public final class RoootTui {
    private RoootTui() { }

    public static void main(String[] args) {
        PrintStream error = new PrintStream(System.err, true, StandardCharsets.UTF_8);
        int result = run(args, error);
        if (result != 0) {
            System.exit(result);
        }
    }

    static int run(String[] args, PrintStream error) {
        String replay = null;
        boolean observe = false;
        Path workspace = Path.of("").toAbsolutePath().normalize();
        try {
            for (int i = 0; i < args.length; i++) {
                if ("--replay".equals(args[i]) && i + 1 < args.length && replay == null) {
                    replay = args[++i];
                } else if ("--workspace".equals(args[i]) && i + 1 < args.length) {
                    workspace = Path.of(args[++i]).toAbsolutePath().normalize();
                } else if ("--observe".equals(args[i])) {
                    observe = true;
                } else {
                    error.println("Usage: rooot-tui [--observe] [--replay <run_id>] [--workspace <目录>]");
                    return 1;
                }
            }
            RoootConfig config = ConfigLoader.load();
            show(config, replay, workspace, observe || replay != null);
            return 0;
        } catch (ConfigException | IllegalArgumentException e) {
            error.println("error: " + e.getMessage());
        } catch (IOException e) {
            error.println("error: 无法启动终端界面，请使用支持 UTF-8 的交互式终端");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            error.println("error: 终端界面已中断");
        }
        return 1;
    }

    private static void show(RoootConfig config, String replay, Path workspace, boolean observe)
            throws IOException, InterruptedException {
        TerminalBuilder builder = TerminalBuilder.builder().system(true).provider("jni");
        // Windows Terminal/ConPTY 支持 ANSI；测试宿主可能错误地把 TERM 设置为 dumb。
        if (System.getProperty("os.name").toLowerCase().contains("win")
                && (System.getenv("TERM") == null || "dumb".equals(System.getenv("TERM")))) {
            builder.type("xterm-256color");
        }
        Terminal terminal = builder.build();
        if ("dumb".equals(terminal.getType())) {
            terminal.close();
            throw new IOException("需要交互式终端");
        }
        Attributes previous = terminal.enterRawMode();
        JLineBridge bridge = new JLineBridge(terminal);
        TerminalScreen screen = new TerminalScreen(bridge);
        TuiState state = new TuiState();
        state.observing(observe);
        TuiInput input = new TuiInput();
        AtomicBoolean stopping = new AtomicBoolean();
        AtomicBoolean busy = new AtomicBoolean();
        AtomicReference<SocketClient> current = new AtomicReference<>();
        AtomicReference<String> currentSession = new AtomicReference<>();
        AtomicReference<Thread> sending = new AtomicReference<>();
        Thread network = Thread.ofVirtual().name("rooot-tui-connection").unstarted(
                () -> connectionLoop(config, replay, workspace, state, input, stopping, current, currentSession, observe));
        Terminal.SignalHandler oldResize = terminal.handle(Terminal.Signal.WINCH, signal -> bridge.resized());
        boolean started = false;
        try {
            // 支持鼠标的终端可点击工具块；键盘操作始终可用。
            bridge.setMouseCaptureMode(MouseCaptureMode.CLICK_RELEASE);
            screen.startScreen();
            started = true;
            screen.setCursorPosition(null);
            network.start();
            TuiState.View previousView = null;
            int previousWidth = -1;
            int previousHeight = -1;
            String previousFooter = null;
            while (true) {
                screen.doResizeIfNecessary();
                TerminalSize size = screen.getTerminalSize();
                TuiState.View view = state.view(Math.max(0, size.getRows() - 2));
                String footer = state.approval() == null ? input.footer(busy.get(), !observe) : state.approvalFooter();
                // 没有新事件或窗口变化时不反复清屏，避免终端闪烁和无意义的输出。
                if (!view.equals(previousView) || size.getColumns() != previousWidth
                        || size.getRows() != previousHeight || !footer.equals(previousFooter)) {
                    render(screen, view, footer);
                    previousView = view;
                    previousWidth = size.getColumns();
                    previousHeight = size.getRows();
                    previousFooter = footer;
                }
                KeyStroke key = screen.pollInput();
                if (key != null) {
                    var approval = state.approval();
                    if (approval != null && !(key instanceof MouseAction)) {
                        if (key.isCtrlDown() && key.getCharacter() != null && Character.toLowerCase(key.getCharacter()) == 'q') break;
                        if (key.getKeyType() == KeyType.ArrowUp) { state.moveApproval(-1); continue; }
                        if (key.getKeyType() == KeyType.ArrowDown) { state.moveApproval(1); continue; }
                        Character ch = key.getCharacter();
                        String decision = ch == null ? null : switch (Character.toLowerCase(ch)) {
                            case 'y' -> "allow_once"; case 'a' -> "always_allow";
                            case 'n' -> "deny_once"; case 'd' -> "always_deny"; default -> null;
                        };
                        if (decision == null && key.getKeyType() == KeyType.Enter) decision = state.approvalDecision();
                        if (decision != null) {
                            String selected = decision;
                            SocketClient target = current.get();
                            String session = currentSession.get();
                            if (target != null && session != null) Thread.ofVirtual().start(() -> {
                                try { target.call("permission.respond", Map.of("session_id", session,
                                        "request_id", approval.get("request_id").stringValue(), "decision", selected)); }
                                catch (IOException e) { state.status("审批未提交：" + e.getMessage()); }
                            });
                            continue;
                        }
                    }
                    if (key instanceof MouseAction mouse) {
                        if (mouse.getActionType() == MouseActionType.CLICK_DOWN && mouse.getButton() == 1) {
                            state.toggleRow(mouse.getPosition().getRow() - 1);
                        } else if (mouse.getActionType() == MouseActionType.SCROLL_UP) {
                            state.scroll(3);
                        } else if (mouse.getActionType() == MouseActionType.SCROLL_DOWN) {
                            state.scroll(-3);
                        }
                        continue;
                    }
                    TuiInput.Result action = input.key(key,
                            !busy.get() && current.get() != null && currentSession.get() != null, !observe);
                    if (action.quit()) break;
                    if (action.content() != null) {
                        SocketClient client = current.get();
                        String session = currentSession.get();
                        String command = action.content().strip();
                        boolean compact = command.equals("/compact") || command.startsWith("/compact ");
                        String focus = compact ? command.substring("/compact".length()).strip() : "";
                        String method = compact ? "session.compact" : "session.send_message";
                        Map<String, Object> request = compact ? Map.of("session_id", session, "focus", focus)
                                : Map.of("session_id", session, "content", action.content());
                        busy.set(true);
                        Thread worker = Thread.ofVirtual().name("rooot-tui-send").unstarted(() -> {
                            try {
                                client.callUntilComplete(method, request);
                            } catch (IOException e) {
                                state.status("发送失败：" + e.getMessage());
                            } finally {
                                busy.set(false);
                            }
                        });
                        sending.set(worker);
                        worker.start();
                    }
                    if (action.consumed()) continue;
                    switch (key.getKeyType()) {
                        case ArrowUp -> state.scroll(1);
                        case ArrowDown -> state.scroll(-1);
                        case PageUp -> state.scroll(10);
                        case PageDown -> state.scroll(-10);
                        case Tab -> state.selectTool(false);
                        case ReverseTab -> state.selectTool(true);
                        case Enter -> state.toggleSelected();
                        default -> { }
                    }
                }
                Thread.sleep(100);
            }
        } finally {
            stopping.set(true);
            // 退出时先断开连接，让 Core 拒绝尚在等待的审批，避免 join 等待整轮造成死锁。
            if (busy.get() && current.get() != null) current.get().close();
            // 如本轮仍在运行，断线也会唤醒客户端等待；已完成的历史仍保留。
            Thread active = sending.get();
            if (active != null) {
                try { active.join(); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            }
            SocketClient client = current.getAndSet(null);
            if (client != null) {
                String session = currentSession.getAndSet(null);
                if (session != null && !client.disconnected().isDone()) {
                    try { client.call("session.close", Map.of("session_id", session)); }
                    catch (IOException ignored) { /* Core 断开时无法继续关闭远端会话。 */ }
                }
                client.close();
            }
            network.interrupt();
            try {
                if (started) {
                    try {
                        bridge.setMouseCaptureMode(null);
                    } finally {
                        screen.stopScreen();
                    }
                }
            } finally {
                terminal.handle(Terminal.Signal.WINCH, oldResize);
                terminal.setAttributes(previous);
                terminal.close();
            }
        }
    }

    static void connectionLoop(RoootConfig config, String replay, Path workspace, TuiState state,
                               AtomicBoolean stopping, AtomicReference<SocketClient> current) {
        connectionLoop(config, replay, workspace, state, stopping, current, new AtomicReference<>(), true);
    }

    static void connectionLoop(RoootConfig config, String replay, Path workspace, TuiState state,
                               AtomicBoolean stopping, AtomicReference<SocketClient> current,
                               AtomicReference<String> currentSession, boolean observe) {
        connectionLoop(config, replay, workspace, state, null, stopping, current, currentSession, observe);
    }

    static void connectionLoop(RoootConfig config, String replay, Path workspace, TuiState state, TuiInput input,
                               AtomicBoolean stopping, AtomicReference<SocketClient> current,
                               AtomicReference<String> currentSession, boolean observe) {
        while (!stopping.get()) {
            state.status("连接 Core 中 " + config.address());
            try (SocketClient client = SocketClient.connect(config.host(), config.port())) {
                current.set(client);
                client.onEvent(state::event);
                String session = null;
                if (!observe) {
                    state.clearConversation();
                    session = client.call("session.create", Map.of("workspace", workspace.toString()))
                            .get("session_id").stringValue();
                    if (input != null) {
                        try {
                            var names = client.call("skill.list", Map.of("workspace", workspace.toString())).get("skills");
                            List<String> skills = new ArrayList<>();
                            if (names != null && names.isArray()) names.forEach(name -> skills.add(name.stringValue()));
                            input.skills(skills);
                        } catch (SocketClient.RemoteRpcException e) {
                            // 连接旧版 Core 时仍可对话，只关闭 Skill 补全。
                            input.skills(List.of());
                        }
                    }
                }
                Map<String, Object> params = new LinkedHashMap<>();
                params.put("topics", List.of("session.*", "run.*", "step.*", "tool.*", "llm.*", "context.*", "log.*", "permission.*", "skill.*", "subagent.*"));
                params.put("scope", observe ? "global" : "session:" + session);
                if (replay != null) {
                    params.put("replay_from_run", replay);
                    params.put("workspace", workspace.toString());
                }
                client.call("event.subscribe", params);
                currentSession.set(session);
                state.status("已连接 " + config.address() + (session == null ? " | 全局观察" : " | " + session));
                client.disconnected().get();
            } catch (SocketClient.RemoteRpcException e) {
                state.status("订阅失败：" + e.getMessage());
            } catch (IOException | ExecutionException e) {
                state.status("连接断开，2 秒后重试");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            } finally {
                currentSession.set(null);
                current.set(null);
            }
            if (!stopping.get()) {
                try {
                    Thread.sleep(2000);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
    }

    static void render(TerminalScreen screen, TuiState state) throws IOException {
        render(screen, state.view(Math.max(0, screen.getTerminalSize().getRows() - 2)), "");
    }

    /** Windows 终端可能发送单独的 CR；Lanterna 默认只把 LF 或 CR+NUL 识别成 Enter。 */
    static void configureEnterKey(InputDecoder decoder) {
        decoder.addProfile(() -> List.of(
                new BasicCharacterPattern(new KeyStroke(KeyType.Enter), '\r'),
                new BasicCharacterPattern(new KeyStroke(KeyType.Enter), '\r', '\n')));
    }

    private static void render(TerminalScreen screen, TuiState.View view, String footer) throws IOException {
        TerminalSize size = screen.getTerminalSize();
        int width = size.getColumns();
        int height = size.getRows();
        screen.clear();
        TextGraphics graphics = screen.newTextGraphics();
        graphics.setBackgroundColor(TextColor.ANSI.BLUE);
        graphics.setForegroundColor(TextColor.ANSI.WHITE);
        graphics.putString(0, 0, " ".repeat(Math.max(0, width)));
        graphics.putString(0, 0, view.status());
        graphics.setBackgroundColor(TextColor.ANSI.DEFAULT);
        graphics.setForegroundColor(TextColor.ANSI.DEFAULT);
        int row = 1;
        for (int index = 0; index < view.lines().size(); index++) {
            if (row >= height - 1) {
                break;
            }
            List<MarkdownRenderer.Segment> segments = view.styles().get(index);
            if (segments.isEmpty()) {
                graphics.putString(0, row, view.lines().get(index));
            } else {
                int column = 0;
                for (MarkdownRenderer.Segment segment : segments) {
                    if (segment.bold()) graphics.enableModifiers(SGR.BOLD); else graphics.disableModifiers(SGR.BOLD);
                    graphics.setForegroundColor(segment.code() ? TextColor.ANSI.CYAN : TextColor.ANSI.DEFAULT);
                    graphics.putString(column, row, segment.text());
                    column += TerminalTextUtils.getColumnWidth(segment.text());
                }
                graphics.disableModifiers(SGR.BOLD);
                graphics.setForegroundColor(TextColor.ANSI.DEFAULT);
            }
            row++;
        }
        if (height > 1) graphics.putString(0, height - 1, footer);
        screen.refresh();
    }

    /** Lanterna 负责画字符；JLine 负责 Windows 原生终端的输入、模式和尺寸。 */
    private static final class JLineBridge extends ANSITerminal {
        private final Terminal terminal;

        private JLineBridge(Terminal terminal) {
            super(terminal.input(), terminal.output(), StandardCharsets.UTF_8);
            this.terminal = terminal;
            configureEnterKey(getInputDecoder());
        }

        @Override
        protected TerminalSize findTerminalSize() {
            var size = terminal.getSize();
            return new TerminalSize(size.getColumns() > 0 ? size.getColumns() : 80,
                    size.getRows() > 0 ? size.getRows() : 24);
        }

        private void resized() {
            var size = terminal.getSize();
            if (size.getColumns() > 0 && size.getRows() > 0) {
                onResized(size.getColumns(), size.getRows());
            }
        }
    }
}
