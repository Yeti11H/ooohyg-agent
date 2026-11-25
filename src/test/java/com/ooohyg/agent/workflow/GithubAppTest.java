package com.ooohyg.agent.workflow;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;

class GithubAppTest {
    @Test void signsJwtWithPrivateKey() throws Exception {
        var generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        var pair = generator.generateKeyPair();
        var pem = "-----BEGIN PRIVATE KEY-----\n" + Base64.getMimeEncoder().encodeToString(pair.getPrivate().getEncoded()) + "\n-----END PRIVATE KEY-----";
        String[] jwt = GithubApp.jwt("123", pem).split("\\.");
        var verifier = Signature.getInstance("SHA256withRSA");
        verifier.initVerify(pair.getPublic());
        verifier.update((jwt[0] + "." + jwt[1]).getBytes(StandardCharsets.US_ASCII));
        assertTrue(verifier.verify(Base64.getUrlDecoder().decode(jwt[2])));
        assertEquals("123", WorkflowFiles.JSON.readTree(Base64.getUrlDecoder().decode(jwt[1])).path("iss").asText());
    }

    @Test void preparesReadOnlyAndPublishesOnlyAfterExplicitCall() throws Exception {
        var calls = new ArrayList<String>();
        String sha = "a".repeat(40);
        String blob = "b".repeat(40);
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            String method = exchange.getRequestMethod();
            calls.add(method + " " + path);
            assertEquals("Bearer test-token", exchange.getRequestHeaders().getFirst("Authorization"));
            String body;
            if (path.contains("/git/ref/heads/")) body = "{\"object\":{\"sha\":\"" + sha + "\"}}";
            else if (method.equals("GET") && path.contains("/contents/")) body = "{\"type\":\"file\",\"encoding\":\"base64\",\"sha\":\"" + blob + "\",\"content\":\"b2xk\"}";
            else if (path.endsWith("/pulls")) body = "{\"html_url\":\"https://github.com/a/b/pull/1\"}";
            else body = "{}";
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
        try {
            var app = new GithubApp(URI.create("http://127.0.0.1:" + server.getAddress().getPort()), "test-token");
            var preview = app.prepare("a/b", "main", "README.md", "new", "Update readme");
            assertEquals("old", preview.originalText());
            assertEquals(2, calls.size());
            assertTrue(calls.stream().allMatch(s -> s.startsWith("GET ")));
            assertEquals("https://github.com/a/b/pull/1", app.publish(preview));
            assertEquals(6, calls.size());
            assertTrue(calls.get(3).endsWith("/git/refs"));
            assertTrue(calls.get(4).startsWith("PUT "));
            assertTrue(calls.get(5).endsWith("/pulls"));
        } finally { server.stop(0); }
    }

    @Test void rejectsMovedBaseBeforeCreatingBranch() throws Exception {
        List<String> calls = new ArrayList<>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            calls.add(exchange.getRequestMethod());
            byte[] bytes = ("{\"object\":{\"sha\":\"" + "c".repeat(40) + "\"}}").getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
        try {
            var app = new GithubApp(URI.create("http://127.0.0.1:" + server.getAddress().getPort()), "test-token");
            var preview = new GithubApp.Preview("a/b", "main", "a".repeat(40), "ooohyg/" + java.util.UUID.randomUUID(), "README.md", "b".repeat(40), "old", "new", "title", "body");
            assertThrows(java.io.IOException.class, () -> app.publish(preview));
            assertEquals(List.of("GET"), calls);
        } finally { server.stop(0); }
    }
}
