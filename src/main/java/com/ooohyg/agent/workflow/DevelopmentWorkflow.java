package com.ooohyg.agent.workflow;

import com.ooohyg.agent.core.capability.llm.LlmClient;
import com.ooohyg.agent.core.capability.llm.LlmResponse;
import com.ooohyg.agent.core.capability.tool.Decision;
import com.ooohyg.agent.core.capability.tool.DefaultToolRegistry;
import com.ooohyg.agent.core.execution.DefaultAgentContext;
import com.ooohyg.agent.core.execution.ExecutionId;
import com.ooohyg.agent.core.message.MessageRole;
import com.ooohyg.agent.core.message.Message;
import com.ooohyg.agent.core.message.ToolCall;
import com.ooohyg.agent.strategy.plan.PlanAndExecuteStrategy;
import com.ooohyg.agent.strategy.plan.PlanStep;
import com.ooohyg.agent.strategy.react.ReactStrategy;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;

import static com.ooohyg.agent.workflow.RunStore.Mode;
import static com.ooohyg.agent.workflow.RunStore.Phase;
import static com.ooohyg.agent.workflow.RunStore.State;

final class DevelopmentWorkflow {
    record Draft(Phase phase, String token) {}
    record Round(int number, String patchSha256, String candidate, OrderFixture.Checks checks,
                 DshReviewRunner.Review review, String repairReason) {}

    private final Path home;
    private final RunStore store;
    private final Function<String, LlmClient> modelClient;

    DevelopmentWorkflow(Path home, RunStore store) {
        this(home, store, CompatibleChatClient::new);
    }

    DevelopmentWorkflow(Path home, RunStore store, Function<String, LlmClient> modelClient) {
        this.home = home;
        this.store = store;
        this.modelClient = modelClient;
    }

    Draft initialize(Mode mode, String request, String scope, boolean wiki, boolean dsh, String model)
            throws IOException, InterruptedException {
        return initialize(mode, request, scope, wiki, dsh, model, null, false, false);
    }

    Draft initialize(Mode mode, String request, String scope, boolean wiki, boolean dsh, String model,
                     Integer version, boolean strict, boolean discussModel) throws IOException, InterruptedException {
        if (request.isBlank() || request.length() > 2_000) throw new IllegalArgumentException("Enter a request up to 2000 characters");
        if (!List.of(OrderFixture.LIST, OrderFixture.HISTORY, OrderFixture.EXPORT, OrderFixture.DOCS).contains(scope)) {
            throw new IllegalArgumentException("Unknown demo scope");
        }
        if (OrderFixture.DOCS.equals(scope) && (!Integer.valueOf(2).equals(version) || mode != Mode.FULL
                || !request.equals("clarify-export-note") || strict || wiki || dsh || !model.equals("scripted"))) {
            throw new IllegalArgumentException("Document demo requires full mode and the fixed request, without additional options");
        }
        String commit = OrderFixture.initialize(store.dir, scope);
        var match = wiki ? RepositoryWiki.find(home, OrderFixture.ID, source(), scope)
                : new RepositoryWiki.Match("disabled", null);
        WorkflowFiles.json(store.dir.resolve("wiki-match.json"), match);
        Phase initialPhase = OrderFixture.EXPORT.equals(scope) ? Phase.READ_ONLY : Phase.CLARIFY;
        var state = new State(mode, initialPhase, commit, request, scope, wiki,
                match.rule() == null ? null : match.rule().cap(), List.of(), List.of(),
                OrderFixture.baselineHash(scope), dsh, model, version, strict, discussModel);
        store.save(state);
        if (initialPhase == Phase.READ_ONLY) return new Draft(initialPhase, null);
        if (OrderFixture.DOCS.equals(scope)) return prepareDocs(state);
        return mode == Mode.FULL ? intent(state) : state.cap() == null ? new Draft(Phase.CLARIFY, null) : plan(state);
    }

    private Draft prepareDocs(State state) throws IOException {
        List<RunStore.Approval> approvals = new ArrayList<>();
        for (Phase phase : List.of(Phase.INTENT, Phase.SPEC, Phase.PLAN)) {
            String text = "# " + phase + "\n\n" + binding(state)
                    + "\n\nOnly clarify the fixed export note in " + OrderFixture.PROVENANCE
                    + ". No source, export behavior, model or DSH changes.\n";
            String version = store.draft(phase, text);
            approvals.add(new RunStore.Approval(phase, version, "AUTO_POLICY"));
        }
        store.save(state.next(Phase.READY, null, List.of(), approvals));
        return new Draft(Phase.READY, null);
    }

    Draft discuss(State state, String message) throws IOException {
        requireDiscussion(state);
        var discussion = new Discussion(store.dir);
        discussion.add("USER", "MESSAGE", null, message);
        if (state.discussModel() && !state.model().equals("scripted")) {
            try {
                var events = discussion.snapshot().events().stream()
                        .filter(event -> "USER".equals(event.source())).toList();
                String context = WorkflowFiles.JSON.writeValueAsString(
                        events.subList(Math.max(0, events.size() - 12), events.size()));
                var response = modelClient.apply(state.model()).chat(List.of(
                        Message.system("Return JSON only: {\"questions\":[{\"id\":\"Q1\","
                                + "\"topic\":\"PAGE_CAP|OVERFLOW|EXPORT_SCOPE\",\"text\":\"...\","
                                + "\"why\":\"...\"}]}. Ask only; never set decisions or scope."),
                        Message.user(context)), List.of());
                if (response.hasToolCalls()) throw new IOException("Unexpected tool call");
                for (var q : Discussion.parseQuestions(response.content())) {
                    discussion.add("MODEL", "QUESTION", q.id(), q.text() + " (" + q.why() + ")");
                }
            } catch (Exception e) {
                discussion.add("SYSTEM", "FALLBACK", null, "Model proposal unavailable or invalid; using offline questions.");
            }
        }
        return rebuildDiscussion(state, discussion);
    }

    Draft reply(State state, String questionId, String answer) throws IOException {
        requireDiscussion(state);
        var discussion = new Discussion(store.dir);
        discussion.reply(questionId, answer);
        return rebuildDiscussion(state, discussion);
    }

    private void requireDiscussion(State state) throws IOException {
        if (!Integer.valueOf(2).equals(state.workflowVersion()) || state.mode() != Mode.FULL
                || !List.of(OrderFixture.LIST, OrderFixture.HISTORY).contains(state.scope())
                || !List.of(Phase.CLARIFY, Phase.INTENT, Phase.SPEC, Phase.PLAN, Phase.APPROVAL, Phase.READY).contains(state.phase())) {
            throw new IOException("Discussion is unavailable for this run or phase");
        }
    }

    private Draft rebuildDiscussion(State state, Discussion discussion) throws IOException {
        var snapshot = discussion.snapshot();
        String value = snapshot.answers().get(Discussion.Topic.PAGE_CAP);
        Integer cap = value == null ? null : Integer.valueOf(value);
        State changed = state.next(Phase.INTENT, cap, List.of(), List.of());
        Draft draft = intent(changed);
        if (snapshot.supported() && !state.strictApproval()) {
            spec(changed);
            plan(changed);
            return approval(changed);
        }
        return draft;
    }

    Draft answer(State state, int cap) throws IOException {
        if (cap < 21 || cap > 70) throw new IllegalArgumentException("Demo cap must be 21–70");
        if (OrderFixture.EXPORT.equals(state.scope())) throw new IOException("Exports are out of scope for pagination");
        if (!List.of(Phase.CLARIFY, Phase.INTENT, Phase.SPEC, Phase.PLAN, Phase.APPROVAL, Phase.READY).contains(state.phase())) {
            throw new IOException("Cannot change acceptance after execution starts");
        }
        if (Integer.valueOf(2).equals(state.workflowVersion()) && state.mode() == Mode.FULL) {
            var discussion = new Discussion(store.dir);
            var decisions = discussion.snapshot().answers();
            if ((decisions.containsKey(Discussion.Topic.OVERFLOW) && !"clamp".equals(decisions.get(Discussion.Topic.OVERFLOW)))
                    || (decisions.containsKey(Discussion.Topic.EXPORT_SCOPE) && !"unchanged".equals(decisions.get(Discussion.Topic.EXPORT_SCOPE)))) {
                throw new IOException("Existing decisions conflict; use reply to correct them");
            }
            discussion.reply("Q1", Integer.toString(cap));
            if (!decisions.containsKey(Discussion.Topic.OVERFLOW)) discussion.add("SYSTEM", "PRESET", "Q2", "clamp");
            if (!decisions.containsKey(Discussion.Topic.EXPORT_SCOPE)) discussion.add("SYSTEM", "PRESET", "Q3", "unchanged");
            return rebuildDiscussion(state, discussion);
        }
        var approvals = state.approvals().stream().filter(a -> a.phase() == Phase.INTENT).toList();
        var changed = state.next(state.phase(), cap, List.of(), approvals);
        if (state.mode() == Mode.LIGHT) return plan(changed);
        if (approvals.isEmpty()) return intent(changed);
        return spec(changed);
    }

    Draft confirm(State state, String token) throws IOException {
        if (!List.of(Phase.INTENT, Phase.SPEC, Phase.PLAN, Phase.APPROVAL).contains(state.phase())) {
            throw new IOException("There is no pending document at " + state.phase());
        }
        if (Integer.valueOf(2).equals(state.workflowVersion()) && state.mode() == Mode.FULL
                && !new Discussion(store.dir).snapshot().supported()) {
            throw new IOException("Resolve all required discussion decisions before confirming");
        }
        if (Integer.valueOf(2).equals(state.workflowVersion()) && state.mode() == Mode.FULL) {
            requireCurrentDiscussion(state);
            if (!state.strictApproval() && state.phase() != Phase.APPROVAL) {
                throw new IOException("Medium risk requires the approval bundle");
            }
            if (state.strictApproval() && state.phase() == Phase.APPROVAL) {
                throw new IOException("Strict risk requires individual approvals");
            }
        }
        if (state.phase() == Phase.APPROVAL) {
            requireCurrentBundle(state);
            store.confirm(Phase.APPROVAL, token);
            var approved = new ArrayList<RunStore.Approval>();
            for (Phase phase : List.of(Phase.INTENT, Phase.SPEC, Phase.PLAN)) {
                String hash = WorkflowFiles.hash(store.document(phase));
                store.confirm(phase, hash);
                approved.add(new RunStore.Approval(phase, hash, java.time.Instant.now().toString()));
            }
            approved.add(new RunStore.Approval(Phase.APPROVAL, token, java.time.Instant.now().toString()));
            State planned = WorkflowFiles.JSON.readValue(store.dir.resolve("run.json").toFile(), State.class);
            store.save(planned.next(Phase.READY, state.cap(), planned.steps(), approved));
            return new Draft(Phase.READY, null);
        }
        if (state.phase() == Phase.INTENT && state.cap() == null) {
            throw new IOException("Clarify the pagination cap with answer before confirming Intent");
        }
        List<RunStore.Approval> approved = state.approve(store.confirm(state.phase(), token));
        State next = state.next(state.phase(), state.cap(), state.steps(), approved);
        return switch (state.phase()) {
            case INTENT -> spec(next);
            case SPEC -> plan(next);
            case PLAN -> {
                store.save(next.next(Phase.READY, next.cap(), next.steps(), next.approvals()));
                yield new Draft(Phase.READY, null);
            }
            default -> throw new IllegalStateException("Unexpected approval stage");
        };
    }

    private Draft intent(State state) throws IOException {
        if (Integer.valueOf(2).equals(state.workflowVersion())) {
            var snapshot = new Discussion(store.dir).snapshot();
            StringBuilder text = new StringBuilder("# Intent\n\nRequest: ").append(quote(state.request()))
                    .append("\n\nScope: ").append(state.scope()).append("\n\n")
                    .append(binding(state)).append("\n\nDiscussion and decisions:\n");
            for (var event : snapshot.events()) text.append("- Event ").append(event.seq()).append(" [")
                    .append(event.source()).append(" ").append(event.type()).append("] ")
                    .append(event.questionId() == null ? "" : event.questionId() + ": ").append(quote(event.text())).append("\n");
            for (var q : Discussion.questions()) if (!snapshot.answers().containsKey(q.topic()))
                text.append("- Pending ").append(q.id()).append(": ").append(q.text()).append(" ").append(q.why()).append("\n");
            if (!snapshot.supported()) text.append("\nUnresolved or unsupported decisions block execution.\n");
            return saveDraft(state, Phase.INTENT, text.toString());
        }
        return saveDraft(state, Phase.INTENT, "# Intent\n\nRequest: " + state.request()
                + "\n\n**Preset exercise:** pagination for `" + state.scope()
                + "`. If this does not match the request, stop here.\n\nClarification: how should a limit above the maximum behave?"
                + "\n\nAnswer: " + (state.cap() == null ? "Unresolved" : "Clamp to " + state.cap()) + "\n");
    }

    private static String quote(String text) {
        return "`" + text.replace("`", "\\`").replace("\r", " ").replace("\n", " ") + "`";
    }

    private String binding(State state) throws IOException {
        Path file = store.dir.resolve("discussion.jsonl");
        String digest = Files.exists(file) ? WorkflowFiles.hash(file) : WorkflowFiles.hash(new byte[0]);
        return "Input binding: `" + WorkflowFiles.hash((state.workflowVersion() + "\n" + state.mode() + "\n"
                + state.strictApproval() + "\n" + state.commit() + "\n" + state.scope() + "\n"
                + state.request() + "\n" + state.cap() + "\n" + state.model() + "\n"
                + state.withWiki() + "\n" + state.dsh() + "\n" + digest)
                .getBytes(java.nio.charset.StandardCharsets.UTF_8)) + "`";
    }

    private String bundle(State state) throws IOException {
        var assessment = ApprovalPolicy.assess(state, new Discussion(store.dir).snapshot());
        if (assessment.blocked() || assessment.risk() != ApprovalPolicy.Risk.MEDIUM) {
            throw new IOException("Approval bundle unavailable for this risk");
        }
        StringBuilder text = new StringBuilder("# Approval\n\nRisk: MEDIUM — ")
                .append(assessment.reason()).append("\n\n").append(binding(state))
                .append("\n\nScope: ").append(state.scope()).append("\nCap: ").append(state.cap())
                .append("\n\nApproved documents:\n");
        for (Phase phase : List.of(Phase.INTENT, Phase.SPEC, Phase.PLAN)) {
            text.append("- ").append(phase).append(": `")
                    .append(WorkflowFiles.hash(store.document(phase))).append("`\n");
        }
        for (Phase phase : List.of(Phase.INTENT, Phase.SPEC, Phase.PLAN)) {
            text.append("\n## ").append(phase).append("\n\n").append(Files.readString(store.document(phase))).append("\n");
        }
        return text.toString();
    }

    private Draft approval(State state) throws IOException {
        State planned = WorkflowFiles.JSON.readValue(store.dir.resolve("run.json").toFile(), State.class);
        return saveDraft(planned, Phase.APPROVAL, bundle(state));
    }

    private void requireCurrentBundle(State state) throws IOException {
        if (!Files.readString(store.document(Phase.APPROVAL)).equals(bundle(state))) {
            throw new IOException("Approval inputs or documents changed; rebuild the bundle");
        }
    }

    private void requireCurrentDiscussion(State state) throws IOException {
        if (!Files.readString(store.document(Phase.INTENT)).contains("\n\n" + binding(state) + "\n\n")) {
            throw new IOException("Discussion or inputs changed; rebuild the draft before approval");
        }
    }

    private Draft spec(State state) throws IOException {
        return saveDraft(state, Phase.SPEC, "# Spec\n\n" + acceptance(state) + wikiUsage(state));
    }

    private Draft plan(State state) throws IOException {
        List<PlanStep> steps = List.of(PlanStep.pending(0, "Update only " + state.scope() + " in "
                + OrderFixture.SOURCE + "; implement AC-01, AC-02, AC-03, preserve AC-04. "
                + "Harness checks default, below/at/above limit, non-positive limits, sorting and unchanged export."));
        var planned = state.next(state.phase(), state.cap(), steps, state.approvals());
        return saveDraft(planned, Phase.PLAN, "# Plan\n\nRequest: " + state.request()
                + "\n\nPinned commit: `" + state.commit() + "`\n\n" + acceptance(state)
                + "\n1. " + steps.get(0).description() + "\n\nExecution model: `" + state.model()
                + "`.\n\n" + (state.mode() == Mode.FULL && state.model().equals("scripted")
                    ? "First round injects a known missing-cap patch for regression demonstration.\n" : "")
                + wikiUsage(state));
    }

    private Draft saveDraft(State state, Phase phase, String text) throws IOException {
        String token = store.draft(phase, text);
        store.save(state.next(phase, state.cap(), state.steps(), state.approvals()));
        if (phase == Phase.INTENT && Integer.valueOf(2).equals(state.workflowVersion())
                && (!new Discussion(store.dir).snapshot().supported() || !state.strictApproval())) token = null;
        return new Draft(phase, token);
    }

    String currentToken(State state) throws IOException {
        if (!List.of(Phase.INTENT, Phase.SPEC, Phase.PLAN, Phase.APPROVAL).contains(state.phase())) return null;
        if (Integer.valueOf(2).equals(state.workflowVersion()) && state.mode() == Mode.FULL) {
            if (!new Discussion(store.dir).snapshot().supported()) return null;
            if ((!state.strictApproval() && state.phase() != Phase.APPROVAL)
                    || (state.strictApproval() && state.phase() == Phase.APPROVAL)) return null;
            try {
                requireCurrentDiscussion(state);
                if (state.phase() == Phase.APPROVAL) requireCurrentBundle(state);
            } catch (IOException e) {
                return null;
            }
        }
        String token = WorkflowFiles.hash(store.document(state.phase()));
        try { return store.confirm(state.phase(), token); }
        catch (IOException e) { return null; }
    }

    private String wikiUsage(State state) throws IOException {
        var match = WorkflowFiles.JSON.readValue(store.dir.resolve("wiki-match.json").toFile(), RepositoryWiki.Match.class);
        if (match.rule() == null) return "\nWiki: " + match.status() + ".\n";
        var rule = match.rule();
        return "\nWiki: " + rule.ruleId() + " applies to the interactive query scope. Source `"
                + rule.source() + "` at `" + rule.verifiedCommit() + "`; approved Spec in run `"
                + rule.decisionRun() + "`."
                + (rule.cap() == state.cap() ? " Used for cap " + rule.cap() + "."
                    : " Conflict: confirmed task cap " + state.cap() + " overrides wiki cap " + rule.cap()
                            + " for this task; wiki remains unchanged.") + "\n";
    }

    private static String acceptance(State state) {
        return """
                - AC-01: With no limit, return 20 orders when enough are available.
                - AC-02: Honor positive limits below and at %d; clamp higher limits to %d. Zero and negative limits return no orders.
                - AC-03: Preserve ascending ID order.
                - AC-04: Bulk exports remain unchanged.
                """.formatted(state.cap(), state.cap());
    }

    void execute(State state) throws IOException, InterruptedException {
        if (state.phase() == Phase.EXECUTING) {
            String observed = WorkflowFiles.hash(RepositoryWorkspace.scopedFile(source(), OrderFixture.SOURCE));
            store.save(state.next(Phase.NEEDS_INSPECTION, state.cap(), state.steps(), state.approvals()));
            WorkflowFiles.write(store.dir.resolve("interrupted.md"), "# Interrupted execution\n\nApproved baseline source: `"
                    + state.executionBaseline() + "`\n\nObserved source: `" + observed
                    + "`\n\nNo writes were replayed. Inspect retained source and artifacts; start a fresh run to retry.\n");
            throw new IOException("Previous execution was interrupted; inspect interrupted.md");
        }
        if (state.phase() != Phase.READY) throw new IOException("Confirm the required documents before execution");
        if (OrderFixture.DOCS.equals(state.scope())) {
            executeDocs(state);
            return;
        }
        if (Integer.valueOf(2).equals(state.workflowVersion()) && state.mode() == Mode.FULL) {
            if (!new Discussion(store.dir).snapshot().supported()) throw new IOException("Unsupported or unresolved decisions");
            requireCurrentDiscussion(state);
            if (!state.strictApproval()) {
                requireCurrentBundle(state);
                var approved = state.approvals().stream().filter(a -> a.phase() == Phase.APPROVAL).findFirst()
                        .orElseThrow(() -> new IOException("Missing bundle approval"));
                store.confirm(Phase.APPROVAL, approved.version());
            }
        }
        for (Phase phase : state.mode() == Mode.FULL ? List.of(Phase.INTENT, Phase.SPEC, Phase.PLAN) : List.of(Phase.PLAN)) {
            var approved = state.approvals().stream().filter(a -> a.phase() == phase).findFirst()
                    .orElseThrow(() -> new IOException("Missing " + phase + " approval"));
            store.confirm(phase, approved.version());
        }
        Path gitLog = store.dir.resolve("git.txt");
        RepositoryWorkspace.git(source(), gitLog, "rev-parse", "HEAD");
        if (!state.commit().equals(Files.readString(gitLog).strip())) throw new IOException("Baseline commit changed");
        RepositoryWorkspace.git(source(), gitLog, "status", "--porcelain=v1", "--untracked-files=all");
        if (!Files.readString(gitLog).isBlank()
                || !state.executionBaseline().equals(WorkflowFiles.hash(
                        RepositoryWorkspace.scopedFile(source(), OrderFixture.SOURCE)))) {
            throw new IOException("Baseline workspace changed");
        }
        var edit = new OrderFixture.ScopedEdit(source(), state.scope());
        LlmClient remote = state.model().equals("scripted") ? null : modelClient.apply(state.model());
        store.save(state.next(Phase.EXECUTING, state.cap(), state.steps(), state.approvals()));
        List<Round> rounds = new ArrayList<>();
        String repairReason = null;
        for (int round = 0; round <= 2; round++) {
            boolean knownBad = round == 0 && remote == null && state.mode() == Mode.FULL;
            var result = strategy(state, remote, knownBad, edit).executePlan(new DefaultAgentContext(
                            ExecutionId.generate(), acceptance(state)
                                    + (repairReason == null ? "" : "\nRepair only: " + repairReason), 8),
                    round == 0 ? state.steps() : List.of(PlanStep.pending(0, repairReason)));
            if (!result.success()) throw new IOException("Execution strategy failed; inspect retained source");
            edit.requireExpected(edit.target());
            RepositoryWorkspace.git(source(), gitLog, "status", "--porcelain=v1", "--untracked-files=all");
            if (!Files.readAllLines(gitLog).equals(List.of(" M " + OrderFixture.SOURCE))) {
                throw new IOException("Expected a change only to the approved source file; inspect retained source");
            }
            Path patch = store.dir.resolve("patch-" + round + ".diff");
            RepositoryWorkspace.git(source(), patch, "diff", "--binary", "HEAD", "--");
            byte[] bytes = Files.readAllBytes(patch);
            if (bytes.length == 0) throw new IOException("No patch produced; inspect retained source");
            String hash = WorkflowFiles.hash(bytes);
            if (!rounds.isEmpty() && hash.equals(rounds.get(rounds.size() - 1).patchSha256())) break;
            var check = OrderFixture.checks(store.dir, state.scope(), state.cap(), round, edit);
            Path snapshot = store.dir.resolve("candidate-" + round);
            RepositoryWorkspace.git(source(), gitLog, "-c", "protocol.file.allow=always",
                    "clone", "--local", "--no-hardlinks", "--no-checkout",
                    "--", source().toString(), snapshot.toString());
            RepositoryWorkspace.git(snapshot, gitLog, "checkout", "--detach", state.commit());
            RepositoryWorkspace.git(snapshot, gitLog, "apply", "--index", patch.toString());
            String checkedSource = Files.readString(store.dir.resolve("checks-" + round).resolve("OrderQueries.java"));
            if (!checkedSource.equals(Files.readString(snapshot.resolve(OrderFixture.SOURCE)))) {
                throw new IOException("Applied patch does not match checked source");
            }
            RepositoryWorkspace.git(snapshot, gitLog, "commit", "-m", "Candidate round " + round);
            RepositoryWorkspace.git(snapshot, gitLog, "rev-parse", "HEAD");
            String candidate = Files.readString(gitLog).strip();
            var review = DshReviewRunner.review(store.dir, state.dsh(), round, state.commit(), candidate,
                    snapshot, checkedSource, state.scope(), state.cap());
            rounds.add(new Round(round, hash, candidate, check, review, repairReason));
            WorkflowFiles.write(store.dir.resolve("patch.diff"), bytes);
            WorkflowFiles.json(store.dir.resolve("checks.json"), rounds);
            AcceptanceReport.write(store.dir, state, rounds);
            // The fixture has one verified repair: restore the confirmed maximum after a failed above-cap check.
            if (state.mode() == Mode.LIGHT
                    || check.assertions().stream().noneMatch(c -> c.id().equals("AC-02-above") && c.status().equals("failed"))
                    || check.assertions().stream().anyMatch(c -> !c.id().equals("AC-02-above") && !c.status().equals("passed"))) {
                break;
            }
            repairReason = "AC-02-above failed: cap the requested limit at " + state.cap() + " for " + state.scope();
        }
        if (!rounds.isEmpty() && rounds.get(rounds.size() - 1).checks().passed()
                && OrderFixture.LIST.equals(state.scope()) && state.mode() == Mode.FULL) {
            String specVersion = state.approvals().stream().filter(a -> a.phase() == Phase.SPEC)
                    .findFirst().orElseThrow().version();
            WorkflowFiles.json(store.dir.resolve("wiki-proposal.json"),
                    RepositoryWiki.propose(source(), state.commit(), state.cap(), specVersion, store.dir.getFileName().toString()));
        }
        store.save(state.next(Phase.FINISHED, state.cap(), state.steps(), state.approvals()));
    }

    private void executeDocs(State state) throws IOException, InterruptedException {
        if (!Integer.valueOf(2).equals(state.workflowVersion()) || !state.request().equals("clarify-export-note")) {
            throw new IOException("Invalid document policy");
        }
        if (ApprovalPolicy.assess(state, new Discussion(store.dir).snapshot()).risk() != ApprovalPolicy.Risk.LOW) {
            throw new IOException("Document policy no longer applies");
        }
        for (Phase phase : List.of(Phase.INTENT, Phase.SPEC, Phase.PLAN)) {
            var approved = state.approvals().stream().filter(a -> a.phase() == phase && a.at().equals("AUTO_POLICY"))
                    .findFirst().orElseThrow(() -> new IOException("Missing automatic policy authorization"));
            store.confirm(phase, approved.version());
            if (!Files.readString(store.document(phase)).contains(binding(state))) throw new IOException("Policy inputs changed");
        }
        Path log = store.dir.resolve("git.txt");
        RepositoryWorkspace.git(source(), log, "rev-parse", "HEAD");
        if (!state.commit().equals(Files.readString(log).strip())) throw new IOException("Baseline commit changed");
        RepositoryWorkspace.git(source(), log, "status", "--porcelain=v1", "--untracked-files=all");
        Path note = RepositoryWorkspace.scopedFile(source(), OrderFixture.PROVENANCE);
        if (!Files.readString(log).isBlank() || !Files.readString(note).equals(OrderFixture.originalNote())
                || !state.executionBaseline().equals(WorkflowFiles.hash(source().resolve(OrderFixture.SOURCE)))) {
            throw new IOException("Baseline workspace changed");
        }
        store.save(state.next(Phase.EXECUTING, null, List.of(), state.approvals()));
        WorkflowFiles.write(note, OrderFixture.updatedNote());
        RepositoryWorkspace.git(source(), log, "status", "--porcelain=v1", "--untracked-files=all");
        if (!Files.readAllLines(log).equals(List.of(" M " + OrderFixture.PROVENANCE))
                || !Files.readString(note).equals(OrderFixture.updatedNote())) throw new IOException("Unexpected document changes");
        Path candidate = store.dir.resolve("candidate-docs.diff");
        RepositoryWorkspace.git(source(), candidate, "diff", "--binary", "HEAD", "--");
        if (Files.size(candidate) == 0) throw new IOException("No document change");
        Path snapshot = store.dir.resolve("candidate-docs");
        RepositoryWorkspace.git(source(), log, "-c", "protocol.file.allow=always", "clone", "--local",
                "--no-hardlinks", "--no-checkout", "--", source().toString(), snapshot.toString());
        RepositoryWorkspace.git(snapshot, log, "checkout", "--detach", state.commit());
        RepositoryWorkspace.git(snapshot, log, "apply", "--index", candidate.toString());
        if (!Files.readString(snapshot.resolve(OrderFixture.PROVENANCE)).equals(OrderFixture.updatedNote())) {
            throw new IOException("Replayed document does not match expected contents");
        }
        RepositoryWorkspace.git(snapshot, log, "diff", "--cached", "--name-only");
        if (!Files.readAllLines(log).equals(List.of(OrderFixture.PROVENANCE))) throw new IOException("Unexpected patch paths");
        WorkflowFiles.write(store.dir.resolve("patch.diff"), Files.readAllBytes(candidate));
        WorkflowFiles.write(store.dir.resolve("acceptance.md"), "# Document acceptance\n\n"
                + "- AUTO_POLICY: zero human confirmations.\n"
                + "- Fixed baseline, full document contents, patch paths and replay: passed.\n"
                + "- Compilation and pagination assertions: not applicable.\n"
                + "- DSH and model calls: not run.\n");
        store.save(state.next(Phase.FINISHED, null, List.of(), state.approvals()));
    }

    private PlanAndExecuteStrategy strategy(State state, LlmClient remote, boolean knownBad, OrderFixture.ScopedEdit edit) {
        LlmClient worker = remote == null ? (messages, tools) -> {
            long calls = messages.stream().filter(m -> m.role() == MessageRole.TOOL).count();
            if (calls == 0) return call("read_order_query", "{}");
            if (calls == 1) return call("edit_order_query", "{\"defaultLimit\":20,\"limitExpression\":\""
                    + (knownBad ? "Math.max(0, limit)" : "Math.max(0, Math.min(" + state.cap() + ", limit))") + "\"}");
            return new LlmResponse("Fixture tool finished; acceptance is determined by actual checks.", null, "stop");
        } : remote;
        var react = new ReactStrategy(worker, new DefaultToolRegistry(List.of(OrderFixture.readTool(source()), edit)),
                "Read the approved source, then submit the integer null default and the non-null limit expression "
                        + "through edit_order_query. The harness checks actual output independently.",
                (tool, args, callId) -> Decision.ALLOW);
        return new PlanAndExecuteStrategy((m, t) -> { throw new IllegalStateException("Approved run cannot replan"); },
                text -> List.of(), react);
    }

    private static LlmResponse call(String name, String arguments) {
        return new LlmResponse(null, List.of(new ToolCall(name + "-1", name, arguments)), "tool_calls");
    }

    private Path source() { return store.dir.resolve("source"); }
}
