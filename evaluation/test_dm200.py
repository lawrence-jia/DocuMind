import unittest

from judge_dm200 import payload, validate
from measure_dm200 import normalize, windows
from prepare_judge import tool_evidence
from report_dm200 import paired, quantile


class EvaluationTest(unittest.TestCase):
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

    def test_tool_order_and_text_recovery(self):
        calls = [{"success": True, "display_type": "knowledge_chunks_list",
                  "knowledge_title": "x", "chunk_ids": ["b", "a"]},
                 {"success": True, "display_type": "search_results",
                  "results": [{"chunk_id": "b", "knowledge_filename": "x", "content": "text"}]}]
        result = tool_evidence({"tool_results": [{"data": call} for call in calls]})
        self.assertEqual(["b", "a"], list(result))
        self.assertEqual(("x", "text"), result["b"])

    def test_title_and_short_fragment(self):
        self.assertEqual("abc", normalize("## Passage 1245\n\n A Ｂ c"))
        self.assertEqual([], list(windows("abc", 32)))
        self.assertEqual(["abc"], list(windows("abc", 3)))

    def test_pairing_and_quantiles(self):
        self.assertEqual(190, quantile(range(1, 201), .95))
        rows = [dict(system=name, qid=i, gold=[99], grounded=value, group="single")
                for i in range(3) for name, value in [("quick", i == 0), ("documind", i < 2)]]
        out = paired(rows[::-1], "quick", 100)
        self.assertEqual((1, 2, 0), (out["wins"], out["ties"], out["losses"]))
        self.assertAlmostEqual(1/3, out["delta"])


if __name__ == "__main__":
    unittest.main()
