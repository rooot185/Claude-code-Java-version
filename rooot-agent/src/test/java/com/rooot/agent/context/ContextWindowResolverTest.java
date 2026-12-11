package com.rooot.agent.context;

import static org.junit.jupiter.api.Assertions.*;

import com.rooot.agent.config.AgentConfig;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

class ContextWindowResolverTest {
    @Test
    void respectsOverrideServiceAndFallbackWithoutLeakingCredentialsAcrossOrigins() throws Exception {
        AtomicInteger requests = new AtomicInteger();
        AtomicReference<String> authorization = new AtomicReference<>();
        AtomicReference<String> body = new AtomicReference<>("{\"data\":[{\"id\":\"model\",\"context_window\":1000}]}");
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/models", exchange -> {
            requests.incrementAndGet();
            authorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
            byte[] bytes = body.get().getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, bytes.length);
            try (var out = exchange.getResponseBody()) { out.write(bytes); }
        });
        HttpServer other = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        AtomicInteger leaked = new AtomicInteger();
        other.createContext("/models", exchange -> { leaked.incrementAndGet(); exchange.sendResponseHeaders(500, -1); exchange.close(); });
        server.start(); other.start();
        try {
            String base = "http://127.0.0.1:" + server.getAddress().getPort() + "/anthropic";
            var configured = new AgentConfig("test-secret", "model", base, 2, 777L, 90, null, null);
            var window = new ContextWindowResolver().resolve(configured);
            assertEquals(777, window.tokens());
            assertEquals("configured", window.source());
            assertEquals(0, requests.get());
            var config = new AgentConfig("test-secret", "model", base, 2, null, 90, null, null);
            var resolver = new ContextWindowResolver();
            assertEquals(new ContextWindowResolver.Window(1000, "service"), resolver.resolve(config));
            assertEquals("Bearer test-secret", authorization.get());
            assertEquals(new ContextWindowResolver.Window(1000, "service"), resolver.resolve(config));
            assertEquals(1, requests.get(), "缓存避免每轮请求模型列表");
            for (String bad : new String[] {"{}", "{\"data\":[{\"id\":\"model\"}]}",
                    "{\"data\":[{\"id\":\"model\",\"context_window\":-1}]}", "not-json"}) {
                body.set(bad);
                assertEquals(new ContextWindowResolver.Window(200_000, "fallback_estimate"),
                        new ContextWindowResolver().resolve(config));
            }
            int before = requests.get();
            String foreign = "http://127.0.0.1:" + other.getAddress().getPort() + "/models";
            var crossOrigin = new AgentConfig("test-secret", "model", base, 2, null, 90, foreign, null);
            assertEquals("fallback_estimate", new ContextWindowResolver().resolve(crossOrigin).source());
            assertEquals(before, requests.get());
            assertEquals(0, leaked.get());
            var known = new AgentConfig("test-secret", "deepseek-v4-pro", "https://api.deepseek.com/anthropic",
                    2, null, 90, foreign, null);
            assertEquals(new ContextWindowResolver.Window(1_048_576, "known_estimate"),
                    new ContextWindowResolver().resolve(known));
        } finally { server.stop(0); other.stop(0); }
    }

    @Test
    void doesNotFollowModelServiceRedirectsToAnotherOrigin() throws Exception {
        AtomicInteger leaked = new AtomicInteger();
        HttpServer other = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        other.createContext("/models", ex -> { leaked.incrementAndGet(); ex.sendResponseHeaders(500, -1); ex.close(); });
        other.start();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/models", ex -> {
            ex.getResponseHeaders().add("Location", "http://127.0.0.1:" + other.getAddress().getPort() + "/models");
            ex.sendResponseHeaders(302, -1); ex.close();
        });
        server.start();
        try {
            String base = "http://127.0.0.1:" + server.getAddress().getPort() + "/anthropic";
            assertEquals("fallback_estimate", new ContextWindowResolver().resolve(
                    new AgentConfig("test-secret", "model", base, 2)).source());
            assertEquals(0, leaked.get());
        } finally { server.stop(0); other.stop(0); }
    }

    @Test
    void stalledResponseBodyTimesOutAndUsesEstimatedWindow() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.setExecutor(workers);
            server.createContext("/models", ex -> {
                ex.sendResponseHeaders(200, 0);
                try (var out = ex.getResponseBody()) {
                    out.write("{\"data\":".getBytes(StandardCharsets.UTF_8)); out.flush();
                    try { release.await(8, TimeUnit.SECONDS); }
                    catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                }
            });
            server.start();
            try {
                String base = "http://127.0.0.1:" + server.getAddress().getPort() + "/anthropic";
                long started = System.nanoTime();
                assertEquals("fallback_estimate", new ContextWindowResolver().resolve(
                        new AgentConfig("test-secret", "model", base, 2)).source());
                assertTrue(TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - started) < 7);
            } finally { release.countDown(); server.stop(0); }
        }
    }
}
