package com.ooohyg.agent.workflow;

final class ApprovalPolicy {
    enum Risk { LOW, MEDIUM, HIGH }
    record Assessment(Risk risk, boolean blocked, String reason) {}

    static Assessment assess(RunStore.State state, Discussion.Snapshot discussion) {
        if (OrderFixture.DOCS.equals(state.scope()) && "clarify-export-note".equals(state.request())
                && state.mode() == RunStore.Mode.FULL && !state.strictApproval()) {
            return new Assessment(Risk.LOW, false, "Fixed document-only preset");
        }
        if (!java.util.List.of(OrderFixture.LIST, OrderFixture.HISTORY).contains(state.scope())) {
            return new Assessment(Risk.HIGH, true, "Scope is read-only or unsupported");
        }
        if (!discussion.supported()) {
            return new Assessment(Risk.HIGH, true, "Required decisions are unresolved or unsupported");
        }
        return state.strictApproval()
                ? new Assessment(Risk.HIGH, false, "Strict approval requested")
                : new Assessment(Risk.MEDIUM, false, "Bounded interactive pagination");
    }
}
