package com.documind.agent;

import com.documind.rag.prompt.RagCitation;
import com.documind.rag.retrieval.RagRetrievalService.Selection;
import com.documind.rag.retrieval.RetrievalPipeline.Quality;
import com.documind.rag.service.AgentChat.JevDecision;
import com.documind.rag.service.AgentChat.Turn;
import com.documind.rag.service.EvidenceState;
import com.fasterxml.jackson.annotation.JsonIgnore;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.*;

/** Short-lived business state. No SDK object, credentials or process-local retrieval session crosses replicas. */
final class AgentTask {
    public Turn turn;
    public String session;
    public String run;
    public OffsetDateTime asOf;
    public Selection selection = Selection.unranked(List.of());
    public boolean skipJev;
    public Map<String, String> excerpts = new LinkedHashMap<>();
    /** Initial and hybrid lookups. A semantic lookup has a different candidate pool. */
    public List<String> queries = new ArrayList<>();
    public List<String> semanticQueries = new ArrayList<>();
    public Set<String> keywords = new HashSet<>();
    public Set<String> seen = new HashSet<>();
    public Set<String> contentSignatures = new HashSet<>();
    public int searchRounds;
    public int noProgressRounds;
    public boolean keywordTried;
    public boolean readTried;
    public List<String> tools = new ArrayList<>();
    public List<String> shown = List.of();
    public String snapshot;
    public JevDecision jev;
    public String assessed;
    public Quality quality;
    public boolean stalled;
    public String approved;
    /** Finalize hook outcome, retained for trace/debugging without exposing the raw answer. */
    public String finishReason;
    public List<RagCitation> sources = List.of();

    // Monotonic ledger + KV-cache-stable Step-0 envelope + 3-boundary JEV harness state.
    public int initialPassageCount = -1;
    public String initialUserEnvelope;
    public int evidenceVersion;
    public int lastJevEvidenceVersion = -1;
    public int lastJevPassages;
    public boolean noInitialLead;
    public JevDecisionPolicy.IntakeGap intakeGap;
    public boolean gapLookupIssued;
    public int continuationChecks;
    public boolean searchSteered;
    public String verifiedDraft;
    public String verifiedSnapshot;
    public double verifiedKbHasAnswer = 1;
    public EvidenceState verifiedState = EvidenceState.UNVERIFIED;
    public EvidenceState evidenceState = EvidenceState.UNVERIFIED;
    public volatile boolean retrievalFailed;
    public boolean reviewFailed;
    public int jevCallsUsed;
    public int jevBudget = JevDecisionPolicy.DEFAULT_DECISION_BUDGET;
    public String focus = JevDecisionPolicy.Focus.RESEARCH.name();
    public List<String> failedChecks = new ArrayList<>();
    public List<JevDecisionPolicy.DecisionReceipt> receipts = new ArrayList<>();
    /** One local request for missing evidence before any tool use. A new ledger can still be verified. */
    public int lookupSteerVersion = -1;
    public int verifySteers;
    public String pendingVerifyFeedback;

    @JsonIgnore String previous;

    AgentTask() {}

    List<String> vectorQueries(String mode) {
        return "semantic".equalsIgnoreCase(mode) ? semanticQueries : queries;
    }

    boolean hasVectorQueries() {
        return !queries.isEmpty() || !semanticQueries.isEmpty();
    }

    static String vectorKey(String query) {
        return query.strip().replaceAll("\\s+", " ").toLowerCase(Locale.ROOT);
    }

    boolean alreadySearched(String mode, String query) {
        String key = vectorKey(query);
        return vectorQueries(mode).stream().anyMatch(q -> key.equals(vectorKey(q)));
    }

    AgentTask(Turn turn, String session) {
        this.turn = turn;
        this.session = session;
        asOf = OffsetDateTime.now(ZoneOffset.UTC);
    }

    boolean tryReserveJevBudget() {
        if (jevCallsUsed >= jevBudget) return false;
        jevCallsUsed++;
        return true;
    }

    void recordReceipt(JevDecisionPolicy.DecisionReceipt receipt) {
        if (receipt == null) return;
        if (receipts.size() < 24) receipts.add(receipt);
    }
}
