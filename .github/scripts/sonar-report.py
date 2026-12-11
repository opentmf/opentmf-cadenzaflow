#!/usr/bin/env python3
"""Render the SonarCloud mini report from two API payloads.

Usage:
    sonar-report.py <project_status.json> <measures.json> <project_key> <branch>
                    [<commit sha> <analysis key> <analysis date>]

With the last three, the report says WHICH analysis it describes: the release gate
passes the analysis of the released commit (sonar_analysis_of.py), so a release page
names its commit and the numbers cannot belong to another one.

Reads `api/qualitygates/project_status` and `api/measures/component` responses and
writes Markdown to stdout. Two things the plain OK/ERROR line does not tell you and
this report does: WHICH gate conditions failed (with actual vs. threshold), and the
NEW-CODE numbers, which are the ones the zero-new-issues rule is judged on.

Exit status is always 0 - gating is the caller's decision, so the report still gets
rendered (and read) on a red gate.
"""

import json
import sys
from pathlib import Path

RATINGS = {"1.0": "A", "2.0": "B", "3.0": "C", "4.0": "D", "5.0": "E"}

# metric key -> (label, is_new_code)
METRICS = [
    ("security_rating", "Security rating", False),
    ("reliability_rating", "Reliability rating", False),
    ("sqale_rating", "Maintainability rating", False),
    ("vulnerabilities", "Vulnerabilities", False),
    ("bugs", "Bugs", False),
    ("code_smells", "Code smells", False),
    ("security_hotspots", "Security hotspots", False),
    ("coverage", "Coverage %", False),
    ("duplicated_lines_density", "Duplicated lines %", False),
    ("new_coverage", "Coverage % (new code)", True),
    ("new_violations", "New issues (new code)", True),
    ("new_duplicated_lines_density", "Duplicated lines % (new code)", True),
]


def measure_values(measures):
    """Flatten the measures payload.

    New-code metrics carry no top-level `value`: SonarCloud returns them under a
    `periods` LIST (the singular `period` object is the older shape and is still
    accepted here, so the report works against either).
    """
    values = {}
    for measure in measures.get("component", {}).get("measures", []):
        value = measure.get("value")
        if value is None:
            periods = measure.get("periods") or []
            if periods:
                value = periods[0].get("value")
            else:
                value = measure.get("period", {}).get("value")
        values[measure["metric"]] = value
    return values


def pretty(metric, value):
    if value is None:
        return "n/a"
    if metric.endswith("_rating"):
        return RATINGS.get(value, value)
    # Percentages arrive rounded for the overall metrics but at full float
    # precision for the new-code ones (`87.32394366197182`). Counts are left alone.
    if "coverage" in metric or metric.endswith("_density"):
        try:
            return f"{float(value):.1f}"
        except (TypeError, ValueError):
            return value
    return value


def workspace_file(argument):
    """Resolve a CLI path argument and confine it to the working directory.

    The workflows pass workspace-relative names (`status.json`, `measures.json`), but
    the value still arrives via argv: resolve it against the working directory and
    refuse anything that escapes it (S8707, path traversal), so a crafted argument
    cannot make the report read and echo a file outside the checkout.
    """
    workspace = Path.cwd().resolve()
    path = (workspace / argument).resolve()
    if workspace != path and workspace not in path.parents:
        raise SystemExit(f"refusing path outside the workspace: {argument}")
    return path


def main():
    # The report carries ✅/❌; don't inherit a legacy console encoding.
    sys.stdout.reconfigure(encoding="utf-8")
    status_path, measures_path, project_key, branch = sys.argv[1:5]
    analysed = sys.argv[5:8] if len(sys.argv) >= 8 else None
    with workspace_file(status_path).open(encoding="utf-8") as handle:
        project_status = json.load(handle)["projectStatus"]
    with workspace_file(measures_path).open(encoding="utf-8") as handle:
        values = measure_values(json.load(handle))

    status = project_status.get("status", "UNKNOWN")
    icon = "✅" if status == "OK" else "❌"
    dashboard = f"https://sonarcloud.io/dashboard?id={project_key}&branch={branch}"

    print(f"## {icon} SonarCloud quality gate: **{status}**")
    print()
    print(f"[{project_key} on branch `{branch}`]({dashboard})")
    print()
    if analysed:
        sha, key, date = analysed
        print(f"Analysis of commit `{sha}` (analysis `{key}`, {date}).")
        print()

    failed = [c for c in project_status.get("conditions", []) if c.get("status") != "OK"]
    if failed:
        print("### Failed conditions")
        print()
        print("| Metric | Actual | Comparator | Threshold |")
        print("|---|---|---|---|")
        for condition in failed:
            print(
                "| `{metricKey}` | {actualValue} | {comparator} | {errorThreshold} |".format(
                    metricKey=condition.get("metricKey", "?"),
                    actualValue=condition.get("actualValue", "?"),
                    comparator=condition.get("comparator", "?"),
                    errorThreshold=condition.get("errorThreshold", "?"),
                )
            )
        print()

    for heading, new_code in (("Overall", False), ("New code", True)):
        print(f"### {heading}")
        print()
        if new_code and analysed:
            print("SonarCloud keeps no history of new-code measures, so they read n/a here; "
                  "the gate's conditions above are this analysis's new-code check.")
            print()
        print("| Measure | Value |")
        print("|---|---|")
        for metric, label, is_new in METRICS:
            if is_new == new_code:
                print(f"| {label} | {pretty(metric, values.get(metric))} |")
        print()


if __name__ == "__main__":
    main()
