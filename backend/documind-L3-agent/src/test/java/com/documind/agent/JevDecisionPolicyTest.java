package com.documind.agent;

import com.documind.agent.JevDecisionPolicy.*;
import static com.documind.agent.JevDecisionPolicy.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class JevDecisionPolicyTest {
    private final ObjectMapper json = new ObjectMapper();

    private ObjectNode intakePayload(String choice, double conf, double pAnswer, double pSearch, double pRead, double pEsc,
                                     double sufficient, double coverage, double consistent, double fitAnswer) {
        var root = json.createObjectNode();
        var sel = root.putObject("select");
        sel.put("type", "choice");
        sel.put("choice", choice);
        sel.put("confidence", conf);
        var probs = sel.putObject("probabilities");
        probs.put(ACTION_ANSWER_NOW, pAnswer);
        probs.put(ACTION_SEARCH_MORE, pSearch);
        probs.put(ACTION_DEEP_READ, pRead);
        probs.put(ESCALATE_ID, pEsc);
        root.putObject("sufficient").put("type", "noul").put("noul", sufficient);
        root.putObject("coverage").put("type", "noul").put("noul", coverage);
        root.putObject("consistent").put("type", "noul").put("noul", consistent);
        root.putObject("fit_answer").put("type", "noul").put("noul", fitAnswer);
        return root;
    }

    private ObjectNode reviewPayload(double addresses, double supports, double missing, double badCite, double kbHas) {
        var root = json.createObjectNode();
        root.putObject("addresses_task").put("type", "noul").put("noul", addresses);
        root.putObject("evidence_supports").put("type", "noul").put("noul", supports);
        root.putObject("missing_evidence").put("type", "noul").put("noul", missing);
        root.putObject("bad_citation").put("type", "noul").put("noul", badCite);
        root.putObject("kb_has_answer").put("type", "noul").put("noul", kbHas);
        return root;
    }

    @Test
    void intakePermitsAnswerCandidateOnlyWhenDualSignalPassesAllGates() {
        var pass = intakePayload(ACTION_ANSWER_NOW, 0.92, 0.90, 0.05, 0.03, 0.02, 0.91, 0.88, 0.95, 0.90);
        var verdict = JevDecisionPolicy.decideIntake(pass);
        assertEquals(IntakeRoute.ANSWER_CANDIDATE, verdict.route());
        assertEquals(Focus.ANSWER, verdict.focus());
        assertEquals(FallbackReason.NONE, verdict.fallback());
        assertTrue(verdict.failedChecks().isEmpty());
    }

    @Test
    void intakeFailsClosedOnLowFitEvenWhenChoiceSelectsAnswerNow() {
        var lowFit = intakePayload(ACTION_ANSWER_NOW, 0.90, 0.85, 0.10, 0.03, 0.02, 0.92, 0.60, 0.91, 0.88);
        var verdict = JevDecisionPolicy.decideIntake(lowFit);
        assertEquals(IntakeRoute.RESEARCH, verdict.route());
        assertEquals(Focus.RESEARCH, verdict.focus());
        assertEquals(FallbackReason.LOW_FIT, verdict.fallback());
        assertEquals(List.of("coverage"), verdict.failedChecks());
    }

    @Test
    void intakeRejectsInvalidProbabilitySumAndNonArgmaxChoice() {
        var badSum = intakePayload(ACTION_ANSWER_NOW, 0.90, 0.90, 0.50, 0.0, 0.0, 0.95, 0.95, 0.95, 0.95);
        assertEquals(IntakeRoute.INVALID, JevDecisionPolicy.decideIntake(badSum).route());

        var wrongArgmax = intakePayload(ACTION_ANSWER_NOW, 0.90, 0.30, 0.60, 0.05, 0.05, 0.95, 0.95, 0.95, 0.95);
        assertEquals(IntakeRoute.INVALID, JevDecisionPolicy.decideIntake(wrongArgmax).route());
    }

    @Test
    void intakeRoutesDeepReadAndEscalateExplicitly() {
        var read = intakePayload(ACTION_DEEP_READ, 0.80, 0.10, 0.10, 0.75, 0.05, 0.40, 0.50, 0.90, 0.35);
        var readVerdict = JevDecisionPolicy.decideIntake(read);
        assertEquals(IntakeRoute.DEEP_READ, readVerdict.route());
        assertEquals(Focus.DEEP_READ, readVerdict.focus());

        var esc = intakePayload(ESCALATE_ID, 0.70, 0.10, 0.10, 0.10, 0.70, 0.10, 0.10, 0.50, 0.10);
        var escVerdict = JevDecisionPolicy.decideIntake(esc);
        assertEquals(IntakeRoute.RESEARCH, escVerdict.route());
        assertEquals(FallbackReason.JEV_ESCALATED, escVerdict.fallback());
    }

    @Test
    void answerReviewStageOneRejectsStructuralErrorsBeforeJev() {
        var verdict = JevDecisionPolicy.decideAnswerReview(
                false, false, List.of("缺少引用"), null, 1, true, true);
        assertEquals(VerifyVerdict.STRUCTURAL_REJECT, verdict.verdict());
        assertTrue(verdict.directive().contains("缺少引用"));
    }

    @Test
    void answerReviewSteersResearchWhenMissingEvidenceOrRepairWhenUnsupported() {
        var miss = reviewPayload(0.45, 0.60, 0.85, 0.05, 0.30);
        var missVerdict = JevDecisionPolicy.decideAnswerReview(false, true, List.of(), miss, 1, true, true);
        assertEquals(VerifyVerdict.NEEDS_RESEARCH, missVerdict.verdict());

        var badReason = reviewPayload(0.55, 0.30, 0.10, 0.10, 0.95);
        var repairVerdict = JevDecisionPolicy.decideAnswerReview(false, true, List.of(), badReason, 2, true, true);
        assertEquals(VerifyVerdict.NEEDS_REPAIR, repairVerdict.verdict());

        var pass = reviewPayload(0.95, 0.92, 0.05, 0.02, 0.95);
        var passVerdict = JevDecisionPolicy.decideAnswerReview(false, true, List.of(), pass, 2, true, true);
        assertEquals(VerifyVerdict.PERMIT, passVerdict.verdict());
    }

    @Test
    void answerReviewHandlesAbstentionsByDistinguishingOverlookedEvidencePrematureGiveupAndHonestAbstain() {
        var overlooked = reviewPayload(0.20, 0.80, 0.10, 0.05, 0.88);
        assertEquals(VerifyVerdict.NEEDS_REPAIR,
                JevDecisionPolicy.decideAnswerReview(true, true, List.of(), overlooked, 2, true, true).verdict());

        var premature = reviewPayload(0.20, 0.90, 0.80, 0.05, 0.15);
        assertEquals(VerifyVerdict.NEEDS_RESEARCH,
                JevDecisionPolicy.decideAnswerReview(true, true, List.of(), premature, 1, true, true).verdict());

        var honest = reviewPayload(0.20, 0.90, 0.70, 0.05, 0.10);
        assertEquals(VerifyVerdict.PERMIT,
                JevDecisionPolicy.decideAnswerReview(true, true, List.of(), honest, 2, true, true).verdict());
    }

    @Test
    void abstentionDetectorSeparatesPureRefusalsFromSubstantiveCitedAnswers() {
        assertTrue(JevDecisionPolicy.looksLikeAbstention("根据现有资料，知识库中未找到关于该事件的记录。"));
        assertTrue(JevDecisionPolicy.looksLikeAbstention("The provided documents do not contain information about this person."));
        assertTrue(JevDecisionPolicy.looksLikeAbstention("I found no document describing a production experiment tweaking attention memory."));
        assertFalse(JevDecisionPolicy.looksLikeAbstention(
                "Hosted AWS Marketplace SKU supports customer-managed KMS keys (BYOK) via dedicated policy [来源1][来源2]. "
                        + "Specifically, customers must provision a KMS key ARN during onboarding and grant encrypt/decrypt permissions "
                        + "to the hosted runtime role [来源3]. Additional regional exceptions for future GovCloud expansions are "
                        + "not mentioned in the provided excerpts."));
    }

    @Test
    void stepZeroResearchEnforcementCatchesPartialAnswersWhenIntakeRequestedResearch() {
        var border = reviewPayload(0.62, 0.80, 0.62, 0.05, 0.60);
        // After tools have already run, 0.62/0.62 passes without nagging.
        assertEquals(VerifyVerdict.PERMIT,
                JevDecisionPolicy.decideAnswerReview(false, true, List.of(), border, 3, true, true, false).verdict());
        // If Intake requested RESEARCH and the model stopped at Step 0 with 0 tool calls, steer NEEDS_RESEARCH.
        assertEquals(VerifyVerdict.NEEDS_RESEARCH,
                JevDecisionPolicy.decideAnswerReview(false, true, List.of(), border, 1, true, true, true).verdict());
    }
}
