package com.ooohyg.agent.workflow;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyFactory;
import java.security.Signature;
import java.security.spec.PKCS8EncodedKeySpec;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Map;
import java.util.UUID;

/** Local, single-operator GitHub App client. Tokens remain in memory. */
final class GithubApp {
    private static final Base64.Encoder URL = Base64.getUrlEncoder().withoutPadding();
    private final URI api;
    private final HttpClient client;
    private final String token;

    record Preview(String repository, String base, String baseSha, String branch, String path,
                   String originalSha, String originalText, String newText, String title, String body) {}

    GithubApp(URI api, String token) {
        this.api = api;
        this.token = token;
        this.client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15)).build();
    }

    static GithubApp fromEnvironment() throws Exception {
        String appId = required("GITHUB_APP_ID");
        String installation = required("GITHUB_INSTALLATION_ID");
        if (!appId.matches("[0-9]{1,20}") || !installation.matches("[0-9]{1,20}"))
            throw new IllegalArgumentException("Invalid GitHub App or installation ID");
        String key = Files.readString(Path.of(required("GITHUB_APP_PRIVATE_KEY_FILE")));
        String jwt = jwt(appId, key);
        var app = new GithubApp(URI.create("https://api.github.com"), jwt);
        JsonNode result = app.request("POST", "/app/installations/" + installation + "/access_tokens", Map.of());
        if (!result.path("token").isTextual()) throw new IOException("GitHub did not return an installation token");
        return new GithubApp(app.api, result.path("token").asText());
    }

    private static String required(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) throw new IllegalArgumentException("Set " + name);
        return value;
    }

    static String jwt(String appId, String pem) throws Exception {
        if (!pem.contains("-----BEGIN PRIVATE KEY-----"))
            throw new IllegalArgumentException("Private key must be PKCS#8 PEM (BEGIN PRIVATE KEY)");
        String encoded = pem.replace("-----BEGIN PRIVATE KEY-----", "")
                .replace("-----END PRIVATE KEY-----", "").replaceAll("\\s", "");
        var key = KeyFactory.getInstance("RSA").generatePrivate(new PKCS8EncodedKeySpec(Base64.getDecoder().decode(encoded)));
        long now = Instant.now().getEpochSecond();
        String header = URL.encodeToString("{\"alg\":\"RS256\",\"typ\":\"JWT\"}".getBytes(StandardCharsets.UTF_8));
        String payload = URL.encodeToString(WorkflowFiles.JSON.writeValueAsBytes(Map.of("iat", now - 60, "exp", now + 540, "iss", appId)));
        String unsigned = header + "." + payload;
        Signature signature = Signature.getInstance("SHA256withRSA");
        signature.initSign(key);
        signature.update(unsigned.getBytes(StandardCharsets.US_ASCII));
        return unsigned + "." + URL.encodeToString(signature.sign());
    }

    JsonNode repositories() throws Exception {
        return request("GET", "/installation/repositories?per_page=100", null);
    }

    Preview prepare(String repository, String base, String path, String text, String title) throws Exception {
        validate(repository, base, path, title);
        if (text.getBytes(StandardCharsets.UTF_8).length > 128 * 1024) throw new IllegalArgumentException("File exceeds 128 KiB");
        String root = "/repos/" + repository;
        String baseSha = requiredText(request("GET", root + "/git/ref/heads/" + segment(base), null), "object", "sha");
        JsonNode file = request("GET", root + "/contents/" + path(path) + "?ref=" + segment(baseSha), null);
        if (!"file".equals(file.path("type").asText()) || !"base64".equals(file.path("encoding").asText()))
            throw new IOException("Only existing regular text files are supported");
        byte[] originalBytes = Base64.getMimeDecoder().decode(file.path("content").asText());
        if (originalBytes.length > 128 * 1024) throw new IOException("Original file exceeds 128 KiB");
        String original = StandardCharsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(originalBytes)).toString();
        if (original.equals(text)) throw new IllegalArgumentException("No change to publish");
        return new Preview(repository, base, baseSha, "ooohyg/" + UUID.randomUUID(), path,
                requiredText(file, "sha"), original, text, title,
                "Prepared by ooohyg-agent. Review the diff and validation results before merging.");
    }

    String publish(Preview preview) throws Exception {
        validate(preview.repository(), preview.base(), preview.path(), preview.title());
        if (!preview.branch().matches("ooohyg/[0-9a-f-]{36}") || !preview.baseSha().matches("[0-9a-f]{40}")
                || !preview.originalSha().matches("[0-9a-f]{40}")) throw new IllegalArgumentException("Invalid preview");
        String root = "/repos/" + preview.repository();
        String current = requiredText(request("GET", root + "/git/ref/heads/" + segment(preview.base()), null), "object", "sha");
        if (!current.equals(preview.baseSha())) throw new IOException("Base branch changed; create a new preview");
        try {
            request("POST", root + "/git/refs", Map.of("ref", "refs/heads/" + preview.branch(), "sha", preview.baseSha()));
            request("PUT", root + "/contents/" + path(preview.path()), Map.of(
                    "message", preview.title(), "content", Base64.getEncoder().encodeToString(preview.newText().getBytes(StandardCharsets.UTF_8)),
                    "sha", preview.originalSha(), "branch", preview.branch()));
            JsonNode pr = request("POST", root + "/pulls", Map.of("title", preview.title(), "body", preview.body(),
                    "head", preview.branch(), "base", preview.base(), "draft", true));
            return requiredText(pr, "html_url");
        } catch (Exception e) {
            throw new IOException("Publish failed or its result is uncertain. Inspect branch " + preview.branch() + " and any PR before retrying. " + e.getMessage(), e);
        }
    }

    private static void validate(String repo, String base, String path, String title) {
        if (repo == null || !repo.matches("[A-Za-z0-9][A-Za-z0-9-]{0,38}/[A-Za-z0-9_][A-Za-z0-9_.-]{0,99}"))
            throw new IllegalArgumentException("Use OWNER/REPO");
        if (base == null || !base.matches("[A-Za-z0-9][A-Za-z0-9._/-]{0,99}") || base.contains("..") || base.endsWith("/"))
            throw new IllegalArgumentException("Invalid base branch");
        if (path == null || !path.matches("[A-Za-z0-9_.-]+(/[A-Za-z0-9_.-]+)*") || path.length() > 300
                || java.util.Arrays.stream(path.split("/")).anyMatch(x -> x.equals(".") || x.equals("..") || x.equalsIgnoreCase(".git")))
            throw new IllegalArgumentException("Invalid file path");
        if (title == null || title.isBlank() || title.length() > 200 || title.contains("\n") || title.contains("\r"))
            throw new IllegalArgumentException("Invalid PR title");
    }

    private JsonNode request(String method, String path, Object body) throws Exception {
        var builder = HttpRequest.newBuilder(api.resolve(path)).timeout(Duration.ofSeconds(30))
                .header("Authorization", "Bearer " + token).header("Accept", "application/vnd.github+json")
                .header("X-GitHub-Api-Version", "2022-11-28");
        if (body == null) builder.method(method, HttpRequest.BodyPublishers.noBody());
        else builder.header("Content-Type", "application/json").method(method,
                HttpRequest.BodyPublishers.ofString(WorkflowFiles.JSON.writeValueAsString(body)));
        HttpResponse<String> response = client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() < 200 || response.statusCode() >= 300)
            throw new IOException("GitHub API " + method + " returned HTTP " + response.statusCode());
        return WorkflowFiles.JSON.readTree(response.body());
    }

    private static String requiredText(JsonNode node, String... names) throws IOException {
        for (String name : names) node = node.path(name);
        if (!node.isTextual() || node.asText().isBlank()) throw new IOException("GitHub API response missing expected field");
        return node.asText();
    }
    private static String segment(String s) { return URLEncoder.encode(s, StandardCharsets.UTF_8).replace("+", "%20"); }
    private static String path(String s) { return java.util.Arrays.stream(s.split("/")).map(GithubApp::segment).collect(java.util.stream.Collectors.joining("/")); }
}
