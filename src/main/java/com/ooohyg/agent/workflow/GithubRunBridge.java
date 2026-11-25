package com.ooohyg.agent.workflow;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/** Connects one independently checked order-list run to a GitHub draft PR. */
final class GithubRunBridge {
    record Proposal(String runId, int cap, String candidateHash, GithubApp.Preview preview) {}

    static Proposal prepare(RunStore store, RunStore.State state, GithubApp app,
                            String repository, String base, String title) throws Exception {
        String candidate = verifiedCandidate(store, state);
        var preview = app.prepare(repository, base, OrderFixture.SOURCE, candidate, title);
        if (!OrderFixture.listBaseline().equals(preview.originalText())) {
            throw new IOException("GitHub source differs from the supported order-list baseline");
        }
        String body = "Order-list pagination change from workflow run " + store.dir.getFileName()
                + ".\n\nIndependent compilation and pagination checks passed locally."
                + "\n\nExecution: " + ("scripted".equals(state.model()) ? "scripted fixture" : "configured model")
                + ".\n\nReview the diff and run the repository's own checks before merging.";
        var withBody = new GithubApp.Preview(preview.repository(), preview.base(), preview.baseSha(),
                preview.branch(), preview.path(), preview.originalSha(), preview.originalText(),
                preview.newText(), preview.title(), body);
        return new Proposal(store.dir.getFileName().toString(), state.cap(),
                WorkflowFiles.hash(candidate.getBytes(java.nio.charset.StandardCharsets.UTF_8)), withBody);
    }

    static String publish(RunStore store, RunStore.State state, GithubApp app, Proposal proposal) throws Exception {
        if (!store.dir.getFileName().toString().equals(proposal.runId()) || state.cap() == null
                || state.cap() != proposal.cap() || !OrderFixture.SOURCE.equals(proposal.preview().path())
                || !OrderFixture.listBaseline().equals(proposal.preview().originalText())) {
            throw new IOException("Proposal does not match this run");
        }
        String candidate = verifiedCandidate(store, state);
        if (!proposal.preview().newText().equals(candidate)
                || !proposal.candidateHash().equals(WorkflowFiles.hash(candidate.getBytes(java.nio.charset.StandardCharsets.UTF_8)))) {
            throw new IOException("Candidate changed after preview; prepare again");
        }
        return app.publish(proposal.preview());
    }

    private static String verifiedCandidate(RunStore store, RunStore.State state) throws Exception {
        if (state.phase() != RunStore.Phase.FINISHED || state.mode() != RunStore.Mode.LIGHT || state.dsh()
                || !OrderFixture.LIST.equals(state.scope()) || state.cap() == null) {
            throw new IOException("Only a finished light order-list run without DSH is supported");
        }
        Path source = RepositoryWorkspace.scopedFile(store.dir.resolve("source"), OrderFixture.SOURCE);
        String candidate = Files.readString(source);
        Path evidence = Files.createTempDirectory(store.dir, "github-validation-");
        OrderFixture.Checks checks = OrderFixture.recheckListCandidate(evidence, state.cap(), candidate);
        WorkflowFiles.json(evidence.resolve("result.json"), checks);
        if (!checks.passed()) throw new IOException("Independent checks failed; see " + evidence);
        return candidate;
    }
}
