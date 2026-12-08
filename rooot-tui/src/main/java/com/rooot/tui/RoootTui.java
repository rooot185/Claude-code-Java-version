package com.rooot.tui;

import com.googlecode.lanterna.TerminalSize;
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
        Path workspace = Path.of("").toAbsolutePath().normalize();
        try {
            for (int i = 0; i < args.length; i++) {
                if ("--replay".equals(args[i]) && i + 1 < args.length && replay == null) {
                    replay = args[++i];
                } else if ("--workspace".equals(args[i]) && i + 1 < args.length) {
                    workspace = Path.of(args[++i]).toAbsolutePath().normalize();
                } else {
                    error.println("Usage: rooot-tui [--replay <run_id>] [--workspace <目录>]");
                    return 1;
                }
            }
            RoootConfig config = ConfigLoader.load();
            show(config, replay, workspace);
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

    private static void show(RoootConfig config, String replay, Path workspace)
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
        AtomicBoolean stopping = new AtomicBoolean();
        AtomicReference<SocketClient> current = new AtomicReference<>();
        Thread network = Thread.ofVirtual().name("rooot-tui-connection").unstarted(
                () -> connectionLoop(config, replay, workspace, state, stopping, current));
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
            while (true) {
                screen.doResizeIfNecessary();
                TerminalSize size = screen.getTerminalSize();
                TuiState.View view = state.view(Math.max(0, size.getRows() - 1));
                // 没有新事件或窗口变化时不反复清屏，避免终端闪烁和无意义的输出。
                if (!view.equals(previousView) || size.getColumns() != previousWidth
                        || size.getRows() != previousHeight) {
                    render(screen, view);
                    previousView = view;
                    previousWidth = size.getColumns();
                    previousHeight = size.getRows();
                }
                KeyStroke key = screen.pollInput();
                if (key != null) {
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
                    if (key.getKeyType() == KeyType.EOF || (key.getCharacter() != null
                            && (key.getCharacter() == 'q' || key.getCharacter() == 'Q'))) {
                        break;
                    }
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
            SocketClient client = current.getAndSet(null);
            if (client != null) {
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
        while (!stopping.get()) {
            state.status("连接 Core 中 " + config.address());
            try (SocketClient client = SocketClient.connect(config.host(), config.port())) {
                current.set(client);
                client.onEvent(state::event);
                Map<String, Object> params = new LinkedHashMap<>();
                params.put("topics", List.of("run.*", "step.*", "tool.*", "llm.*", "log.*"));
                params.put("scope", "global");
                if (replay != null) {
                    params.put("replay_from_run", replay);
                    params.put("workspace", workspace.toString());
                }
                client.call("event.subscribe", params);
                state.status("已连接 " + config.address() + "  |  ↑↓ 滚动  Tab 选工具  Enter 展开  q 退出");
                client.disconnected().get();
            } catch (SocketClient.RemoteRpcException e) {
                state.status("订阅失败：" + e.getMessage());
            } catch (IOException | ExecutionException e) {
                state.status("连接断开，2 秒后重试");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            } finally {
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
        render(screen, state.view(Math.max(0, screen.getTerminalSize().getRows() - 1)));
    }

    /** Windows 终端可能发送单独的 CR；Lanterna 默认只把 LF 或 CR+NUL 识别成 Enter。 */
    static void configureEnterKey(InputDecoder decoder) {
        decoder.addProfile(() -> List.of(
                new BasicCharacterPattern(new KeyStroke(KeyType.Enter), '\r'),
                new BasicCharacterPattern(new KeyStroke(KeyType.Enter), '\r', '\n')));
    }

    private static void render(TerminalScreen screen, TuiState.View view) throws IOException {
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
        for (String line : view.lines()) {
            if (row >= height) {
                break;
            }
            graphics.putString(0, row++, line);
        }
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
