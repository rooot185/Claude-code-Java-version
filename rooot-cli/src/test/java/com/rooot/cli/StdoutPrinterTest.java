package com.rooot.cli;

import static org.junit.jupiter.api.Assertions.assertTrue;

import com.rooot.common.protocol.JsonCodec;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

class StdoutPrinterTest {
    @Test
    void interleavedAgentTokensKeepTheirRunIdentity() {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        PrintStream output = new PrintStream(bytes, true, StandardCharsets.UTF_8);
        StdoutPrinter printer = new StdoutPrinter(output, output);
        printer.accept(JsonCodec.readTree("{\"type\":\"llm.token\",\"run_id\":\"parent\",\"token\":\"parent text\"}"));
        printer.accept(JsonCodec.readTree("{\"type\":\"llm.token\",\"run_id\":\"child\",\"token\":\"child text\"}"));
        printer.accept(JsonCodec.readTree("{\"type\":\"llm.token\",\"run_id\":\"parent\",\"token\":\"continued\"}"));
        String result = bytes.toString(StandardCharsets.UTF_8).replace("\r\n", "\n");
        assertTrue(result.contains("parent text\n[run child] child text"));
        assertTrue(result.contains("\n[run parent] continued"));
    }
}
