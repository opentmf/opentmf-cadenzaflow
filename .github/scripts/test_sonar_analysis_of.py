"""The release gate reads the analysis OF the released commit (sonar_analysis_of.py).

Fixtures are SonarCloud's own answers for the 1.6.0 cut: when its gate ran, develop's
newest analysis was of 96ac2f4, and the tag be91ec6 was analysed twelve minutes later.
Run from the repository root: python3 -m unittest discover -s .github/scripts
"""

import json
import subprocess
import sys
import unittest
from pathlib import Path

SCRIPTS = Path(__file__).resolve().parent
ROOT = SCRIPTS.parent.parent
FIXTURES = SCRIPTS / "fixtures"
sys.path.insert(0, str(SCRIPTS))

import sonar_analysis_of  # noqa: E402  (the path above makes it importable)

TAG_1_6_0 = "be91ec609aedda8d3e5944d7bd0272689213e48d"
TAG_ANALYSIS = "analysis-of-be91ec6"
TAG_ANALYSIS_DATE = "2026-11-24T15:27:04+0000"


def fixture(name):
    return json.loads((FIXTURES / name).read_text(encoding="utf-8"))


def relative(name):
    return str((FIXTURES / name).relative_to(ROOT))


class TheAnalysisOfTheReleasedCommit(unittest.TestCase):

    def test_none_exists_yet_when_the_branch_is_analysed_only_up_to_an_older_commit(self):
        analyses = fixture("analyses-when-the-1.6.0-gate-ran.json")
        self.assertIsNone(sonar_analysis_of.analysis_of(analyses, TAG_1_6_0))

    def test_is_found_by_its_revision_once_it_exists(self):
        analyses = fixture("analyses-of-the-1.6.0-day.json")
        found = sonar_analysis_of.analysis_of(analyses, TAG_1_6_0)
        self.assertEqual((TAG_ANALYSIS, TAG_ANALYSIS_DATE), (found["key"], found["date"]))

    def test_is_never_a_newer_analysis_of_another_commit(self):
        # 412b9f9 (the next iteration) was analysed after the tag's merge base and is
        # in the same list: only the exact revision counts.
        analyses = fixture("analyses-of-the-1.6.0-day.json")
        found = sonar_analysis_of.analysis_of(analyses, TAG_1_6_0)
        self.assertEqual(TAG_1_6_0, found["revision"])

    def test_needs_the_full_commit_sha(self):
        analyses = fixture("analyses-of-the-1.6.0-day.json")
        with self.assertRaises(ValueError):
            sonar_analysis_of.analysis_of(analyses, TAG_1_6_0[:7])


class TheCommandLine(unittest.TestCase):

    def run_find(self, analyses, sha):
        return subprocess.run(
            [sys.executable, str(SCRIPTS / "sonar_analysis_of.py"), "find", relative(analyses), sha],
            cwd=ROOT, capture_output=True, text=True, check=False)

    def test_prints_the_key_and_date_of_the_analysis(self):
        result = self.run_find("analyses-of-the-1.6.0-day.json", TAG_1_6_0)
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual(f"{TAG_ANALYSIS} {TAG_ANALYSIS_DATE}", result.stdout.strip())

    def test_answers_3_when_the_commit_is_not_analysed_yet(self):
        result = self.run_find("analyses-when-the-1.6.0-gate-ran.json", TAG_1_6_0)
        self.assertEqual(3, result.returncode)
        self.assertIn(TAG_1_6_0, result.stderr)

    def test_answers_2_for_anything_but_a_full_sha(self):
        result = self.run_find("analyses-of-the-1.6.0-day.json", "be91ec6")
        self.assertEqual(2, result.returncode)


class TheMeasuresOfThatAnalysis(unittest.TestCase):

    def test_come_from_its_own_point_in_the_history(self):
        measures = sonar_analysis_of.history_as_measures(
            fixture("measures-history-of-be91ec6.json"), TAG_ANALYSIS_DATE)
        values = {m["metric"]: m.get("value") for m in measures["component"]["measures"]}
        self.assertEqual("96.0", values["coverage"])
        self.assertEqual("1", values["code_smells"])
        # New-code measures are not kept in the history: no value, never a borrowed one.
        self.assertIsNone(values["new_coverage"])

    def test_the_report_names_the_commit_and_the_analysis(self):
        S = ROOT / ".github" / "scripts"
        history = relative("measures-history-of-be91ec6.json")
        status = relative("status-of-be91ec6.json")
        measures = subprocess.run(
            [sys.executable, str(S / "sonar_analysis_of.py"), "measures", history,
             TAG_ANALYSIS_DATE], cwd=ROOT, capture_output=True, text=True, check=True).stdout
        out = ROOT / "target" / "sonar-measures-of-be91ec6.json"
        out.parent.mkdir(exist_ok=True)
        out.write_text(measures, encoding="utf-8")
        report = subprocess.run(
            [sys.executable, str(S / "sonar-report.py"), status, str(out.relative_to(ROOT)),
             "opentmf_opentmf-cadenzaflow", "develop", TAG_1_6_0, TAG_ANALYSIS,
             TAG_ANALYSIS_DATE], cwd=ROOT, capture_output=True, text=True,
            encoding="utf-8", check=True).stdout
        self.assertIn(f"`{TAG_1_6_0}`", report)
        self.assertIn(TAG_ANALYSIS, report)
        self.assertIn(TAG_ANALYSIS_DATE, report)
        self.assertIn("| Coverage % | 96.0 |", report)


if __name__ == "__main__":
    unittest.main()
