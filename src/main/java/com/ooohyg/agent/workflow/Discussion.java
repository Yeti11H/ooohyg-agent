package com.ooohyg.agent.workflow;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

final class Discussion {
    enum Topic { PAGE_CAP, OVERFLOW, EXPORT_SCOPE }
    record Question(String id, Topic topic, String text, String why) {}
    record Event(int seq, String at, String source, String type, String questionId, String text) {}
    record Snapshot(List<Event> events, Map<Topic, String> answers) {
        boolean supported() {
            return answers.containsKey(Topic.PAGE_CAP) && "clamp".equals(answers.get(Topic.OVERFLOW))
                    && "unchanged".equals(answers.get(Topic.EXPORT_SCOPE));
        }
    }
    private static final List<Question> QUESTIONS = List.of(
            new Question("Q1", Topic.PAGE_CAP, "Maximum page size (21–70)?", "Defines pagination limits"),
            new Question("Q2", Topic.OVERFLOW, "Above maximum: clamp or reject?", "Changes overflow behavior"),
            new Question("Q3", Topic.EXPORT_SCOPE, "Export: unchanged or include?", "Changes export scope"));
    private final Path file;
    Discussion(Path dir) { file = dir.resolve("discussion.jsonl"); }

    static List<Question> parseQuestions(String text) throws IOException {
        if (text == null || text.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > 8192) throw new IOException("Invalid proposal size");
        JsonNode root = WorkflowFiles.JSON.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                .with(JsonParser.Feature.STRICT_DUPLICATE_DETECTION).readTree(text);
        if (root == null || !root.isObject() || root.size() != 1 || !root.path("questions").isArray()
                || root.path("questions").size() > 3) throw new IOException("Invalid proposal");
        List<Question> result = new ArrayList<>();
        Set<Topic> topics = new HashSet<>();
        Set<String> ids = new HashSet<>();
        for (JsonNode q : root.path("questions")) {
            if (!q.isObject() || q.size() != 4 || !q.path("id").isTextual() || !q.path("topic").isTextual()
                    || !q.path("text").isTextual() || !q.path("why").isTextual()
                    || q.path("id").asText().isBlank() || q.path("text").asText().isBlank() || q.path("why").asText().isBlank()) throw new IOException("Invalid question");
            if (!ids.add(q.path("id").asText())) throw new IOException("Duplicate question ID");
            try {
                Topic topic = Topic.valueOf(q.path("topic").asText());
                if (!topics.add(topic)) throw new IOException("Duplicate topic");
                result.add(new Question(id(topic), topic, q.path("text").asText(), q.path("why").asText()));
            } catch (IllegalArgumentException e) { throw new IOException("Unknown topic", e); }
        }
        return result;
    }
    static String id(Topic topic) { return QUESTIONS.get(topic.ordinal()).id(); }
    static List<Question> questions() { return QUESTIONS; }
    void add(String source, String type, String questionId, String text) throws IOException {
        if (text == null || text.isBlank() || text.length() > 2000) throw new IllegalArgumentException("Text must be 1–2000 characters");
        var events = snapshot().events();
        StringBuilder all = new StringBuilder();
        for (Event event : events) all.append(WorkflowFiles.JSON.writeValueAsString(event)).append('\n');
        all.append(WorkflowFiles.JSON.writeValueAsString(new Event(events.size() + 1, Instant.now().toString(), source, type, questionId, text))).append('\n');
        WorkflowFiles.write(file, all.toString());
    }
    void reply(String id, String answer) throws IOException {
        Topic topic = QUESTIONS.stream().filter(q -> q.id().equals(id)).map(Question::topic).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Unknown question ID"));
        String value = answer.strip();
        switch (topic) {
            case PAGE_CAP -> {
                try { int cap = Integer.parseInt(value); if (cap < 21 || cap > 70) throw new NumberFormatException(); }
                catch (NumberFormatException e) { throw new IllegalArgumentException("Page cap must be 21–70"); }
            }
            case OVERFLOW -> { if (!List.of("clamp", "reject").contains(value)) throw new IllegalArgumentException("Use clamp or reject"); }
            case EXPORT_SCOPE -> { if (!List.of("unchanged", "include").contains(value)) throw new IllegalArgumentException("Use unchanged or include"); }
        }
        add("USER", "REPLY", id, value);
    }
    Snapshot snapshot() throws IOException {
        List<Event> events = new ArrayList<>();
        Map<Topic, String> answers = new EnumMap<>(Topic.class);
        if (Files.exists(file)) for (String line : Files.readAllLines(file)) {
            Event event = WorkflowFiles.JSON.readValue(line, Event.class);
            if (event.seq() != events.size() + 1) throw new IOException("Invalid discussion sequence");
            events.add(event);
            if ("REPLY".equals(event.type()) || "PRESET".equals(event.type())) for (Question q : QUESTIONS)
                if (q.id().equals(event.questionId())) answers.put(q.topic(), event.text());
        }
        return new Snapshot(List.copyOf(events), Map.copyOf(answers));
    }
}
