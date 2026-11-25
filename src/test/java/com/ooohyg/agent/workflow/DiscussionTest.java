package com.ooohyg.agent.workflow;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Path;
import static org.junit.jupiter.api.Assertions.*;

class DiscussionTest {
    @TempDir Path dir;

    @Test void rejectsExtraFieldsAndDuplicateTopics() throws Exception {
        assertThrows(Exception.class, () -> Discussion.parseQuestions("{\"questions\":[],\"cap\":50}"));
        assertThrows(Exception.class, () -> Discussion.parseQuestions("{\"questions\":[{\"id\":\"a\",\"topic\":\"OVERFLOW\",\"text\":\"x\",\"why\":\"y\"},{\"id\":\"b\",\"topic\":\"OVERFLOW\",\"text\":\"x\",\"why\":\"y\"}]}"));
    }

    @Test void explicitAnswersAreProjectedAndCorrectionsRetainHistory() throws Exception {
        var discussion = new Discussion(dir);
        discussion.add("USER", "MESSAGE", null, "Only discuss export");
        discussion.reply("Q1", "50");
        discussion.reply("Q2", "reject");
        assertFalse(discussion.snapshot().supported());
        discussion.reply("Q2", "clamp");
        discussion.reply("Q3", "unchanged");
        assertTrue(discussion.snapshot().supported());
        assertEquals(5, discussion.snapshot().events().size());
        assertThrows(IllegalArgumentException.class, () -> discussion.reply("Q1", "71"));
    }
}
