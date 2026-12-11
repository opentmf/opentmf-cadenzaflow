#!/usr/bin/env python3
"""The SonarCloud analysis OF one commit, for the release gate.

Usage:
    sonar_analysis_of.py find <analyses.json> <full-commit-sha>
        Reads an `api/project_analyses/search` response. Prints "<analysis key> <date>"
        of the analysis whose revision IS the commit, and exits 0. Exits 3 when no
        analysis of that commit is in the list (not analysed yet), 2 on a bad argument.
    sonar_analysis_of.py measures <history.json> <analysis date>
        Reads an `api/measures/search_history` response and prints, as an
        `api/measures/component` response, the values recorded AT that analysis, so
        sonar-report.py renders the measures of the gated commit, not of whatever the
        branch was analysed at last. New-code measures are not kept in the history:
        they come out without a value, never with one borrowed from another analysis.

A release used to read the quality gate of "the branch's latest analysis", which can
be of an older commit (the 1.6.0 gate described 96ac2f4; the tag be91ec6 was analysed
twelve minutes after the release ran) or of a newer one (the next iteration).
"""

import json
import re
import sys
from pathlib import Path

FULL_SHA = re.compile(r"[0-9a-f]{40}")
NOT_ANALYSED = 3
BAD_ARGUMENT = 2


def analysis_of(analyses, sha):
    """The analysis whose revision is exactly `sha`, or None."""
    if not FULL_SHA.fullmatch(sha):
        raise ValueError(f"not a full commit sha: {sha!r}")
    for analysis in analyses.get("analyses", []):
        if analysis.get("revision") == sha:
            return analysis
    return None


def history_as_measures(history, date):
    """The history's values at `date`, in the shape of api/measures/component."""
    measures = []
    for measure in history.get("measures", []):
        point = next((p for p in measure.get("history", []) if p.get("date") == date), {})
        entry = {"metric": measure["metric"]}
        if "value" in point:
            entry["value"] = point["value"]
        measures.append(entry)
    return {"component": {"measures": measures}}


def workspace_file(argument):
    """Resolve a path argument and confine it to the working directory (S8707)."""
    workspace = Path.cwd().resolve()
    path = (workspace / argument).resolve()
    if workspace != path and workspace not in path.parents:
        raise SystemExit(f"refusing path outside the workspace: {argument}")
    return path


def read(argument):
    with workspace_file(argument).open(encoding="utf-8") as handle:
        return json.load(handle)


def main(argv):
    if len(argv) != 3 or argv[0] not in ("find", "measures"):
        print(__doc__, file=sys.stderr)
        return BAD_ARGUMENT
    command, path, value = argv
    if command == "find":
        try:
            found = analysis_of(read(path), value)
        except ValueError as error:
            print(error, file=sys.stderr)
            return BAD_ARGUMENT
        if found is None:
            print(f"no analysis of {value} in {path}", file=sys.stderr)
            return NOT_ANALYSED
        print(f"{found['key']} {found['date']}")
        return 0
    print(json.dumps(history_as_measures(read(path), value)))
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
