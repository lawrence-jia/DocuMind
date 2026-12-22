import io
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import patch

from compare_agent import observation, read_reply
from judge_dm200 import judge, payload, validate
from probe_agent import check_budget
from measure_dm200 import measure, normalize, windows
from prepare_judge import MODEL, cases_for, check_agent, freeze, source_evidence
from report_dm200 import generate, paired, quantile, review_page, timings


class EvaluationTest(unittest.TestCase):
    def test_summary_only_archive_does_not_create_an_empty_judging_directory(self):
        with TemporaryDirectory() as tmp:
            root = Path(tmp)
            run = root / "archived"
            run.mkdir()
            (run / "config.json").write_text("{}")
            (run / "summary.json").write_text("{}")
            with self.assertRaisesRegex(ValueError, "predictions.jsonl"):
                freeze(run)
            self.assertFalse((run / "judged").exists())

    def test_flat_archive_is_not_reprocessed(self):
        with TemporaryDirectory() as tmp:
            base = Path(tmp)
            for name in ("config.json", "predictions.jsonl", "traces.jsonl", "cases.jsonl"):
                (base / name).touch()
            with self.assertRaisesRegex(ValueError, "flat archive"):
                freeze(base)
            self.assertFalse((base / "judged").exists())

    def test_probe_reservations_cannot_repeat_or_exceed_budget(self):
        check_budget([5, 6, 7, 8], [1, 2, 3, 4])
        for ids, prior in [([], []), ([1, 1], []), ([200, 201], []), ([3], [3]),
                           (list(range(1, 6)), []), ([9], list(range(1, 9)))]:
            with self.assertRaises(ValueError):
                check_budget(ids, prior)

    def test_probe_judge_does_not_retry_after_error(self):
        with patch("urllib.request.urlopen", side_effect=TimeoutError) as call:
            self.assertEqual(["TimeoutError"], judge(self.case, attempts=1)["errors"])
            call.assert_called_once()

    def setUp(self):
        self.case = dict(system="anonymous-target", qid=5, question="What?", reference="Yes",
                         answer="Yes", gold=[7], evidence=[dict(text="Yes", id="secret-id")])
        self.grade = dict(correct="full", support="full", mode="assert",
                          bad_citation=False, ids=[1], reason="证据支持")

    def test_no_system_metadata(self):
        for retry in [False, True]:
            request = str(payload(self.case, retry))
            self.assertNotIn("anonymous-target", request)
            self.assertNotIn("secret-id", request)

    def test_invalid_judge_responses(self):
        validate(self.grade, self.case)
        for change in [dict(ids=[2]), dict(ids=[]), dict(ids=[True]), dict(correct="na"),
                       dict(mode="abstain"), dict(bad_citation="false")]:
            with self.assertRaises(ValueError):
                validate({**self.grade, **change}, self.case)

    def test_unanswerable_requires_na(self):
        case = {**self.case, "gold": [], "evidence": []}
        with self.assertRaises(ValueError):
            validate(self.grade, case)
        validate({**self.grade, "correct": "na", "mode": "disclosed", "support": "none", "ids": []}, case)

    def test_source_order_matches_citation_numbers(self):
        pred = {"sources": [
            {"chunkId": key, "docName": "dm200_001.md", "snippet": snippet}
            for key, snippet in [("b", "first"), ("a", "second"), ("b", "extra")]
        ]}
        result = source_evidence(pred)
        self.assertEqual(["b", "a", "b"], [v["id"] for v in result])
        self.assertEqual(["first", "second", "extra"], [v["text"] for v in result])
        self.assertFalse(any(v["restored"] for v in result))

    def test_duplicate_run_directories_rejected_before_reading(self):
        with self.assertRaisesRegex(ValueError, "distinct"):
            generate(Path("same"), [Path("same")])

    def test_title_and_short_fragment(self):
        self.assertEqual("abc", normalize("## Passage 1245\n\n A Ｂ c"))
        self.assertEqual([], list(windows("abc", 32)))
        self.assertEqual(["abc"], list(windows("abc", 3)))

    def test_agent_measurement_uses_only_published_answers(self):
        events = (b'event:message\ndata:{"delta":"draft"}\n\n'
                  b'event:snapshot\ndata:{"content":"final "}\n\n'
                  b'event:message\ndata:{"delta":"[2]"}\n\n'
                  b'event:sources\ndata:{"sources":[]}\n\n')
        for end in (b'', b'event:error\ndata:{}\n\n', b'event:cancel\ndata:{}\n\n'):
            self.assertEqual((None, []), read_reply(io.BytesIO(events + end)))
        reply = read_reply(io.BytesIO(events + b'event:finish\ndata:{"status":"SUCCESS"}\n\n'))
        self.assertEqual(("final [2]", []), reply)

    def test_agent_measurement_distinguishes_present_and_cited_sources(self):
        item = dict(qid=1, pids=[12])
        sources = [dict(docName="A", snippet="some text", index=i) for i in (1, 2)]
        case = observation("candidate", item, 100, "final [来源2]【2】", sources)
        with patch("measure_dm200.passage_hits", return_value=[("candidate", 1, 12, 1, False)]):
            result, = measure([case])
        self.assertEqual([12], result["covered"])
        self.assertEqual([], result["cited"])
        self.assertEqual(2, len(case["evidence"]))
        self.assertEqual("no-citation", observation("candidate", item, 1, "unknown", [])["result"])
        with self.assertRaises(ValueError):
            observation("candidate", item, 1, "answer [3]", sources)

    def test_agent_review_accepts_evidence_with_its_own_index(self):
        case = {**self.case, "answer": "Yes [来源1]", "evidence": [dict(index=1, text="Source A")]}
        row = dict(**case, **self.grade, source="s", kind="t", group="single", blocks=1,
                   total_s=1, grounded=True, judge="test")
        page = review_page([row], {case["system"]: "Agent"})
        self.assertIn("Source A", page)
        self.assertIn('"citations": [1]', page)

    def test_agent_requires_one_matching_trace_per_success(self):
        cfg = dict(active_settings={"rag.jev.enabled": True, "rag.jev.agentRoutingEnabled": True},
                   models={"chat": MODEL, "jev": MODEL})
        ok = [dict(qid=5, conversation_id="c", task_id="t")]
        trace = dict(qid=5, task_id="t", nodes=[
            dict(nodeType="AGENT", status="SUCCESS", extra={"jevDecisions": ["INTAKE"]})])
        check_agent(cfg, ok, [trace])
        for traces in ([], [trace, trace], [dict(trace, nodes=[])], [dict(trace, qid=6)]):
            with self.assertRaises(ValueError):
                check_agent(cfg, ok, traces)

    def test_agent_freeze_keeps_one_success_and_rejects_missing_or_misaligned_evidence(self):
        items = {5: dict(qid=5, question="What?", answer="Yes", answerable=True, pids=[7],
                         source="s", question_type="t")}
        source = dict(docName="dm200_001.md", snippet="Yes", chunkId="a", index=1)
        good = dict(qid=5, status="SUCCESS", answer="Yes [1]", sources=[source], trace_complete=True,
                    question="What?", answerable=True, gold_pids=[7], client_ttft_ms=12, client_latency_ms=20,
                    server_ttft_ms=9, server_duration_ms=17)
        failure = dict(qid=5, status="FAILED")
        row, = cases_for(items, [failure, good])
        self.assertEqual((5, [7], 12, 20), (row["qid"], row["gold"], row["first_ms"], row["total_ms"]))
        server, = cases_for(items, [good], server_timings=True)
        self.assertEqual((9, 17), (server["first_ms"], server["total_ms"]))
        for rows in ([failure], [good, good], [dict(good, sources=[dict(source, index=2)])],
                     [dict(good, gold_pids=[])], [dict(good, client_ttft_ms=30)], [dict(good, trace_complete=False)]):
            with self.assertRaises(ValueError):
                list(cases_for(items, rows))

    def test_comparison_rejects_different_timing_or_datasets(self):
        def result(clock="client", dataset="A"):
            return [], {"csv_timing": clock, "chat_mode": "QUICK"}, {"dataset.jsonl": dataset}
        for other in (result(clock="server"), result(dataset="B")):
            with patch("report_dm200.load", side_effect=[result(), other]), self.assertRaises(ValueError):
                generate(Path("one"), [Path("two")])

    def test_client_and_server_timings_keep_attempts_and_missing_samples_separate(self):
        data = [dict(qid=1, status="FAILED", client_latency_ms=5000, server_duration_ms=4900),
                dict(qid=1, status="SUCCESS", client_latency_ms=1000, server_duration_ms=950),
                dict(qid=2, status="SUCCESS", client_latency_ms=None, server_duration_ms=3000)]
        stats = timings(data)
        self.assertEqual(stats["client"]["success"]["n"], 1)
        self.assertEqual(stats["client"]["missing_success"], [2])
        self.assertEqual(stats["client"]["first_attempt"]["mean"], 5)
        self.assertEqual(stats["client"]["with_retries"]["mean"], 6)
        self.assertEqual(stats["server"]["success"]["n"], 2)
        self.assertEqual(stats["server"]["success"]["p95"], 3)

    def test_pairing_and_quantiles(self):
        self.assertEqual(190, quantile(range(1, 201), .95))
        rows = [dict(system=name, qid=i, gold=[99], grounded=value, group="single")
                for i in range(3) for name, value in [("quick", i == 0), ("documind", i < 2)]]
        out = paired(rows[::-1], "quick", 100)
        self.assertEqual((1, 2, 0), (out["wins"], out["ties"], out["losses"]))
        self.assertAlmostEqual(1/3, out["delta"])


if __name__ == "__main__":
    unittest.main()
