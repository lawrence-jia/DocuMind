import importlib.util
import io
import json
import math
import os
import tempfile
import unittest
from contextlib import redirect_stderr, redirect_stdout
from pathlib import Path
from unittest import mock

SCRIPT_PATH = Path(__file__).with_name("replay-search-feedback.py")
SPEC = importlib.util.spec_from_file_location("replay_search_feedback", SCRIPT_PATH)
MOD = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(MOD)


def make_replay_response(
    fused=None,
    collapsed=None,
    selected=None,
    feedback=None,
    sent=None,
    positions=None,
    kb="kb1",
):
    stages = {
        "fused": fused or [],
        "collapsed": collapsed if collapsed is not None else [],
        "selected": selected or [],
    }
    if feedback is not None:
        stages[f"{kb}/feedback"] = feedback
    return {
        "stages": stages,
        "sent": sent or [],
        "positions": positions or [],
    }


class ReplaySearchFeedbackTest(unittest.TestCase):
    def test_multiround_replay_tracks_final_selection_and_all_channel_batches(self):
        old = {"docId": "x", "chunkId": "c1", "matched": [], "context": []}
        new = {"docId": "y", "chunkId": "c2", "matched": [], "context": []}
        result = make_replay_response(fused=[old], collapsed=[old], selected=[old])
        result["versions"] = {("x", "c1", 1), ("y", "c2", 1)}
        stages = result["stages"]
        stages.update({"fused/2": [old], "followUp/kb1/feedback/2": [new],
                       "followUp/fused/2": [new], "followUp/collapsed/2": [new],
                       "followUp/selected/1": [old], "followUp/selected": [new]})
        groups = [[{"docId": "y", "chunkId": "c2", "version": 1, "quote": "fact"}]]
        self.assertEqual(MOD.stage_items(stages, "kb1/feedback"), [new])
        self.assertEqual(MOD.stage_of_loss(result, groups), "prompt")
        self.assertEqual(MOD.qrels_metrics(result, {"y": 1}),
                         {"ndcg10": 1.0, "recall30": 1.0, "hit5": 0.0})
        stages["followUp/selected"] = []
        self.assertEqual(MOD.stage_of_loss(result, groups), "selection")
        self.assertEqual(MOD.qrels_metrics(result, {"x": 1})["ndcg10"], 0.0)

    def test_qrels_metrics_dedup_and_doc_map(self):
        doc_map = {"dm-doc-1": "ext-1", "dm-doc-2": "ext-2", "dm-doc-3": "ext-3"}
        items = [
            {"docId": "dm-doc-1", "chunkId": "c1"},
            {"docId": "dm-doc-1", "chunkId": "c2"},
            {"docId": "dm-doc-2", "chunkId": "c3"},
            {"docId": "dm-doc-3", "chunkId": "c4"},
        ]
        deduped = MOD.dedup_doc_ids(items, doc_map)
        self.assertEqual(deduped, ["ext-1", "ext-2", "ext-3"])

        qrels = {"ext-1": 2, "ext-2": 0, "ext-3": 1, "ext-4": 1}
        # Rank 1 (ext-1, rel=2) + Rank 3 (ext-3, rel=1); ideal top-k is [2, 1, 1]
        expected_dcg = 2 / 1.0 + 1 / 2.0
        expected_idcg = 2 / 1.0 + 1 / math.log2(3) + 1 / 2.0
        self.assertAlmostEqual(MOD.ndcg_at_k(deduped, qrels, k=10), expected_dcg / expected_idcg, places=6)
        self.assertAlmostEqual(MOD.recall_at_k(deduped, qrels, k=30), 2 / 3, places=6)
        self.assertEqual(MOD.hit_at_k(deduped, qrels, k=5), 1.0)
        self.assertEqual(MOD.hit_at_k(["ext-2"], qrels, k=5), 0.0)

    def test_evaluate_evidence_groups_with_breakdown_and_feedback_diagnostics(self):
        samples = [
            {
                "id": "s1",
                "kb": "kb1",
                "question": "断网几天会丢数据？",
                "touched": True,
                "tag": "colloquial",
                "evidenceGroups": [[{"docId": "d1", "chunkId": "c1", "version": 1, "fromCp": 0, "quote": "离线缓存保留 72 小时"}]],
            },
            {
                "id": "s2",
                "kb": "kb1",
                "question": "普通问题",
                "touched": False,
                "tag": "normal",
                "evidenceGroups": [[{"docId": "d2", "chunkId": "c2", "version": 1, "fromCp": 0, "quote": "常规说明"}]],
            },
        ]

        def fake_request(root, path, body):
            self.assertEqual(path, "/replay")
            q = body["question"]
            kinds = body["kinds"]
            if q == "断网几天会丢数据？":
                if not kinds:
                    return make_replay_response(positions=[{"docId": "d1", "chunkId": "c1", "version": 1}])
                return make_replay_response(
                    feedback=[{"docId": "d1", "chunkId": "c1", "matched": [], "context": []}],
                    sent=[{"docId": "d1", "contextChunkIds": ["c1"], "snippet": "离线缓存保留 72 小时。"}],
                    positions=[{"docId": "d1", "chunkId": "c1", "version": 1}],
                )
            return make_replay_response(
                sent=[{"docId": "d2", "contextChunkIds": ["c2"], "snippet": "常规说明。"}],
                positions=[{"docId": "d2", "chunkId": "c2", "version": 1}],
            )

        stdout = io.StringIO()
        with mock.patch.object(MOD, "request", side_effect=fake_request):
            with redirect_stdout(stdout):
                summary = MOD.evaluate("http://localhost/api/documind", samples, ["question"])

        lines = [json.loads(line) for line in stdout.getvalue().strip().splitlines()]
        self.assertEqual(len(lines), 2)
        self.assertTrue(lines[0]["feedbackFired"])
        self.assertTrue(lines[0]["feedbackHit"])
        self.assertEqual(lines[0]["baseline"], "recall")
        self.assertEqual(lines[0]["experiment"], "complete")
        self.assertFalse(lines[1]["feedbackFired"])
        self.assertFalse(lines[1]["feedbackHit"])

        self.assertEqual(summary["queries"], 2)
        self.assertEqual(summary["gained"], 1)
        self.assertEqual(summary["lost"], 0)
        self.assertEqual(summary["feedbackFired"], 1)
        self.assertEqual(summary["feedbackHit"], 1)
        self.assertIn("baselineReplayP50Ms", summary)
        self.assertIn("baselineReplayP95Ms", summary)
        self.assertIn("experimentReplayP50Ms", summary)
        self.assertIn("experimentReplayP95Ms", summary)
        self.assertEqual(summary["byTouched"]["touched"]["gained"], 1)
        self.assertEqual(summary["byTouched"]["untouched"]["baselineComplete"], 1)
        self.assertEqual(summary["byTag"]["colloquial"]["feedbackHit"], 1)
        self.assertEqual(summary["byTag"]["normal"]["experimentComplete"], 1)

    def test_evaluate_qrels_only_samples_and_stage_mapping(self):
        samples = [
            {
                "id": "du-1",
                "kb": "kb1",
                "question": "问题一",
                "touched": True,
                "tag": "du",
                "qrels": {"corp-1": 1, "corp-2": 1},
            }
        ]
        doc_map = {"dm-1": "corp-1", "dm-2": "corp-2", "dm-9": "corp-9"}

        def fake_request(root, path, body):
            self.assertEqual(body["topK"], 10)
            if not body["kinds"]:
                return make_replay_response(
                    fused=[{"docId": "dm-9"}, {"docId": "dm-1"}],
                    collapsed=[{"docId": "dm-9"}],
                    sent=[{"docId": "dm-9"}],
                )
            return make_replay_response(
                fused=[{"docId": "dm-1"}, {"docId": "dm-1"}, {"docId": "dm-2"}],
                collapsed=[{"docId": "dm-1"}, {"docId": "dm-1"}, {"docId": "dm-2"}],
                feedback=[{"docId": "dm-1", "chunkId": "c1"}],
                sent=[{"docId": "dm-1"}],
            )

        stdout = io.StringIO()
        with mock.patch.object(MOD, "request", side_effect=fake_request):
            with redirect_stdout(stdout):
                summary = MOD.evaluate(
                    "http://localhost/api/documind",
                    samples,
                    ["question"],
                    top_k=10,
                    doc_map=doc_map,
                )

        row = json.loads(stdout.getvalue().strip())
        self.assertEqual(row["baseline"], "miss")
        self.assertEqual(row["experiment"], "complete")
        self.assertTrue(row["feedbackFired"])
        self.assertTrue(row["feedbackHit"])
        self.assertAlmostEqual(row["baselineMetrics"]["recall30"], 0.5)
        self.assertAlmostEqual(row["baselineMetrics"]["ndcg10"], 0.0)
        self.assertAlmostEqual(row["baselineMetrics"]["hit5"], 0.0)
        self.assertAlmostEqual(row["experimentMetrics"]["recall30"], 1.0)
        self.assertAlmostEqual(row["experimentMetrics"]["ndcg10"], 1.0)
        self.assertAlmostEqual(row["experimentMetrics"]["hit5"], 1.0)

        self.assertEqual(summary["qrelsQueries"], 1)
        self.assertEqual(summary["gained"], 1)
        self.assertAlmostEqual(summary["experimentNdcg10"], 1.0)
        self.assertAlmostEqual(summary["experimentRecall30"], 1.0)
        self.assertAlmostEqual(summary["experimentHit5"], 1.0)
        self.assertAlmostEqual(summary["byTouched"]["touched"]["experimentNdcg10"], 1.0)

    def test_learn_funnel_and_sequential_checkpoints(self):
        statuses = [
            "published",
            "no_expansion",
            "no_verified_gain",
            "replay_rejected",
            "capacity_or_existing",
        ]
        adapt_samples = [
            {"id": f"a{i}", "split": "adapt", "kb": "kb1", "question": f"adapt q{i}"}
            for i in range(len(statuses))
        ]
        eval_samples = [
            {"id": "t1", "kb": "kb1", "question": "eval q1", "qrels": {"d1": 1}}
        ]

        with tempfile.TemporaryDirectory() as tmp:
            reg_path = Path(tmp) / "reg.jsonl"
            reg_path.write_text(
                "\n".join(
                    json.dumps({"id": f"r{i}", "split": "regression", "kb": "kb1", "question": f"reg q{i}"})
                    for i in range(4)
                )
                + "\n",
                encoding="utf-8",
            )

            learn_calls = 0
            replay_calls = 0

            def fake_request(root, path, body):
                nonlocal learn_calls, replay_calls
                if path == "/learn":
                    status = statuses[learn_calls]
                    learn_calls += 1
                    return {
                        "status": status,
                        "patchId": f"p{learn_calls}" if status == "published" else None,
                        "chunkId": "c1" if status == "published" else None,
                        "expansion": "exp" if status != "no_expansion" else None,
                    }
                if path == "/replay":
                    replay_calls += 1
                    return make_replay_response(
                        fused=[{"docId": "d1"}],
                        collapsed=[{"docId": "d1"}],
                        sent=[{"docId": "d1"}],
                    )
                raise AssertionError(f"Unexpected path {path}")

            stdout = io.StringIO()
            stderr = io.StringIO()
            with mock.patch.object(MOD, "request", side_effect=fake_request):
                with redirect_stdout(stdout), redirect_stderr(stderr):
                    summary = MOD.learn(
                        "http://localhost/api/documind",
                        adapt_samples,
                        str(reg_path),
                        eval_samples=eval_samples,
                        checkpoints=[0, 1, 2],
                    )

            out_lines = [json.loads(line) for line in stdout.getvalue().strip().splitlines()]
            self.assertEqual(len(out_lines), 5)
            for row in out_lines:
                self.assertEqual(row["regressionQueries"], ["reg q0", "reg q1", "reg q2"])
                self.assertIn("latencyMs", row)

            err_lines = [json.loads(line) for line in stderr.getvalue().strip().splitlines()]
            checkpoint_lines = [line for line in err_lines if line.get("type") == "checkpoint"]
            self.assertEqual([c["checkpoint"] for c in checkpoint_lines], [0, 1, 2])
            self.assertEqual([c["publishedSoFar"] for c in checkpoint_lines], [0, 1, 1])
            # 3 checkpoints * (baseline + experiment) = 6 /replay calls
            self.assertEqual(replay_calls, 6)

            final_summary = err_lines[-1]
            self.assertEqual(final_summary["samples"], 5)
            self.assertEqual(final_summary["statusCounts"], {s: 1 for s in statuses})
            self.assertIn("learnP50Ms", final_summary)
            self.assertIn("learnP95Ms", final_summary)
            self.assertEqual(len(final_summary["checkpoints"]), 3)
            self.assertEqual(summary, final_summary)


if __name__ == "__main__":
    unittest.main()
