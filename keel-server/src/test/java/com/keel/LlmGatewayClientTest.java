package com.keel;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.*;

import static org.junit.jupiter.api.Assertions.*;

class LlmGatewayClientTest {
    @Test void appliesConfiguredTokenLimitAndOnlySendsExplicitReasoningEffort() throws Exception {
        var json = new ObjectMapper();
        var received = new AtomicReference<JsonNode>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try (exchange) {
                received.set(json.readTree(exchange.getRequestBody()));
                byte[] reply = "{\"choices\":[{\"message\":{\"content\":\"ok\"}}]}".getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, reply.length);
                exchange.getResponseBody().write(reply);
            }
        });
        server.start();
        try {
            var limits = new RunLimits(100, 4096, 8192, 1024, 1024);
            String url = "http://127.0.0.1:" + server.getAddress().getPort();
            for (String effort : List.of("", "none")) {
                var model = new LlmGatewayClient(url, "", "test", "", effort, true, null, json, limits);
                assertEquals("ok", model.complete(List.of(), List.of()).content());
                assertEquals(8192, received.get().path("max_tokens").asInt());
                assertEquals(0.0, received.get().path("temperature").asDouble(), 1e-9);
                assertEquals(!effort.isEmpty(), received.get().has("reasoning_effort"));
                assertEquals(effort, received.get().path("reasoning_effort").asText());
            }
            var warm = new LlmGatewayClient(url, "", "test", "", "medium", 0.7, true, null, json, limits);
            assertEquals("ok", warm.complete(List.of(), List.of()).content());
            assertEquals(0.7, received.get().path("temperature").asDouble(), 1e-9);
            assertEquals("medium", received.get().path("reasoning_effort").asText());
        } finally {
            server.stop(0);
        }
    }

    @Test void jsonResponsesAreValidatedWithAndWithoutStreaming() throws Exception {
        var reply = new AtomicReference<String>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        server.createContext("/", exchange -> {
            try (exchange) {
                exchange.getRequestBody().readAllBytes();
                byte[] body = reply.get().getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type","application/json");
                exchange.sendResponseHeaders(200,body.length);
                exchange.getResponseBody().write(body);
            }
        });
        server.start();
        try {
            var limits = new RunLimits(100,4096,100,100,1024);
            String url = "http://127.0.0.1:"+server.getAddress().getPort();
            var json = new ObjectMapper();
            var model = new LlmGatewayClient(url,"","test","","",true,null,json,limits);
            var disabled = new LlmGatewayClient(url,"","test","","",false,null,json,limits);
            String text = """
                    {"choices":[{"finish_reason":%s,"message":{"content":"文字"}}]}
                    """;
            String tools = """
                    {"choices":[{"finish_reason":"%s","message":{"content":null,
                    "tool_calls":[{"id":"a","function":{"name":"find","arguments":"{}"}}]}}]}
                    """;
            String call = tools.formatted("tool_calls");
            for (String invalid : List.of(text.formatted("\"length\""),text.formatted("\"content_filter\""),
                    text.formatted("\"tool_calls\""),text.formatted("\"unknown\""),text.formatted("null"),
                    text.formatted("42"),text.formatted("\"\""),tools.formatted("stop"),tools.formatted("length"),
                    call.replace(",\"arguments\":\"{}\"",""),call.replace("\"id\":\"a\",",""),
                    "{\"error\":{\"message\":\"secret\"},\"choices\":[{\"message\":{\"content\":\"partial\"}}]}")) {
                reply.set(invalid);
                var ex = assertThrows(GlobalErrors.BizException.class,() -> model.complete(List.of(),List.of()));
                assertEquals("INCOMPLETE_OUTPUT",ex.code());
                assertFalse(ex.getMessage().contains("secret"));
                for (var client : List.of(model,disabled)) {
                    var fallback = assertThrows(GlobalErrors.BizException.class,
                            () -> client.stream(List.of(),List.of(),chunk -> fail("Unexpected preview")));
                    assertEquals(ex.code(),fallback.code());
                }
            }
            reply.set(text.formatted("\"stop\""));
            assertEquals("文字",model.complete(List.of(),List.of()).content());
            reply.set(call);
            assertEquals("find",model.complete(List.of(),List.of()).toolCalls().get(0).name());
        } finally { server.stop(0); }
    }

    @Test void invalidLimitsFailAtStartup() {
        assertThrows(IllegalArgumentException.class, () -> new RunLimits(100, 1024, 0, 100, 1024));
    }

    @Test void interruptCancelsAStalledStreamAfterTheFirstChunk() throws Exception {
        var first = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        server.createContext("/", exchange -> {
            try (exchange) {
                exchange.getRequestBody().readAllBytes();
                exchange.getResponseHeaders().add("Content-Type","text/event-stream");
                exchange.sendResponseHeaders(200,0);
                var body = exchange.getResponseBody();
                body.write("data: {\"choices\":[{\"delta\":{\"content\":\"first\"}}]}\n\n".getBytes(StandardCharsets.UTF_8));
                body.flush();
                try { release.await(10,TimeUnit.SECONDS); }
                catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
            }
        });
        server.start();
        try {
            var model = new LlmGatewayClient("http://127.0.0.1:"+server.getAddress().getPort(),
                    "","test","","",true,null,new ObjectMapper(),new RunLimits(100,4096,100,100,1024));
            var task = new FutureTask<>(() -> model.stream(List.of(),List.of(),chunk -> first.countDown()));
            var worker = new Thread(task);
            worker.start();
            assertTrue(first.await(3,TimeUnit.SECONDS));
            worker.interrupt();
            assertThrows(ExecutionException.class,() -> task.get(2,TimeUnit.SECONDS));
        } finally {
            release.countDown();
            server.stop(0);
        }
    }

    @Test void non200GatewayResponseThrowsStatusWithoutExposingBody() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try (exchange) {
                exchange.getRequestBody().readAllBytes();
                byte[] body = "{\"error\":{\"message\":\"upstream-secret-token\"}}".getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(429, body.length);
                exchange.getResponseBody().write(body);
            }
        });
        server.start();
        try {
            var model = new LlmGatewayClient("http://127.0.0.1:" + server.getAddress().getPort(),
                    "", "test", "", "", true, null, new ObjectMapper(), new RunLimits(100, 4096, 100, 100, 1024));
            var ex = assertThrows(java.io.IOException.class, () -> model.complete(List.of(), List.of()));
            assertEquals("LLM gateway HTTP 429", ex.getMessage());
            assertFalse(ex.getMessage().contains("upstream-secret-token"));
        } finally {
            server.stop(0);
        }
    }
}
