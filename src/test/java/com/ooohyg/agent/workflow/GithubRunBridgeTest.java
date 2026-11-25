package com.ooohyg.agent.workflow;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.concurrent.atomic.AtomicReference;
import static org.junit.jupiter.api.Assertions.*;

class GithubRunBridgeTest {
    @TempDir Path home;

    @Test void checkedRunRequiresMatchingBaselineAndFreshCandidateBeforeDraftPr() throws Exception {
        var store = RunStore.create(home);
        var workflow = new DevelopmentWorkflow(home, store);
        workflow.initialize(RunStore.Mode.LIGHT, "Limit order list", OrderFixture.LIST, false, false, "scripted");
        store.locked(s -> workflow.answer(s, 50));
        store.locked(s -> workflow.confirm(s, WorkflowFiles.hash(store.document(RunStore.Phase.PLAN))));
        store.locked(workflow::execute);
        var state = WorkflowFiles.JSON.readValue(store.dir.resolve("run.json").toFile(), RunStore.State.class);
        var candidatePath = store.dir.resolve("source").resolve(OrderFixture.SOURCE);
        String good = Files.readString(candidatePath);
        var calls = new ArrayList<String>();
        var base = new AtomicReference<>("a".repeat(40));
        var remoteContent = new AtomicReference<>("wrong baseline");
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            String method = exchange.getRequestMethod();
            calls.add(method + " " + path);
            String response;
            if (path.contains("/git/ref/heads/")) response = "{\"object\":{\"sha\":\"" + base.get() + "\"}}";
            else if (method.equals("GET") && path.contains("/contents/")) response = "{\"type\":\"file\",\"encoding\":\"base64\",\"sha\":\"" + "b".repeat(40) + "\",\"content\":\"" + Base64.getEncoder().encodeToString(remoteContent.get().getBytes(StandardCharsets.UTF_8)) + "\"}";
            else if (path.endsWith("/pulls")) response = "{\"html_url\":\"https://github.com/a/b/pull/1\"}";
            else response = "{}";
            byte[] bytes = response.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
        try {
            var app = new GithubApp(URI.create("http://127.0.0.1:" + server.getAddress().getPort()), "test");
            assertThrows(IOException.class, () -> GithubRunBridge.prepare(store, state, app, "a/b", "main", "pagination"));
            assertTrue(calls.stream().allMatch(s -> s.startsWith("GET")));
            remoteContent.set(OrderFixture.listBaseline());
            var proposal = GithubRunBridge.prepare(store, state, app, "a/b", "main", "pagination");
            assertTrue(proposal.preview().body().contains("scripted fixture"));
            Files.writeString(candidatePath, good.replace("Math.min(50, limit)", "Math.min(51, limit)"));
            int before = calls.size();
            assertThrows(IOException.class, () -> GithubRunBridge.publish(store, state, app, proposal));
            assertEquals(before, calls.size(), "Failed checks must not reach GitHub");
            Files.writeString(candidatePath, good);
            base.set("c".repeat(40));
            assertThrows(IOException.class, () -> GithubRunBridge.publish(store, state, app, proposal));
            assertTrue(calls.stream().allMatch(s -> s.startsWith("GET")));
            base.set("a".repeat(40));
            assertEquals("https://github.com/a/b/pull/1", GithubRunBridge.publish(store, state, app, proposal));
            assertEquals(3, calls.stream().filter(s -> !s.startsWith("GET")).count());
        } finally { server.stop(0); }
    }
}
