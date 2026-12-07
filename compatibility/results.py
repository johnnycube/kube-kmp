#!/usr/bin/env python3
"""Records the result of a live run against one minor, and sums up the results of all minors.

Standard library only; the compatibility workflow runs it on the runner's python3.

  results.py record --minor 1.37 --out build/compatibility/1.37.json --expect LiveConformanceTest \
      --set server=v1.37.0 --set commit=abc123 <directory with JUnit XML files> ...
  results.py summary --results <directory that holds the files of record> 1.34 1.35 1.36 1.37

record writes one JSON file per minor: the run attempt (--attempt, by default GITHUB_RUN_ATTEMPT), the facts given
with --set (library commit, tool versions, the server's own version) and every test case with passed, failed or
skipped. It prints a Markdown table of the tests and exits with 1 unless every expected test class ran and every
test passed: a skipped test never counts as tested.

summary prints a Markdown table with one row per minor and exits with 1 unless every minor was tested. A rerun of a
job adds a file of a later attempt; the newest attempt of a minor decides its row, and the row names that attempt.
Earlier attempts that were not tested are listed below the table. A file without tests whose expected classes are
all missing comes from a job that stopped before its tests; it shows as "no result (stopped before the tests)". A file whose minor or commit (with --commit) is
not the one asked for, that names no attempt, or that shares the newest attempt with another file counts as failed.

Both print to standard output and, when GITHUB_STEP_SUMMARY is set, append the same text to the job summary.
"""

import argparse
import json
import os
import sys
import xml.etree.ElementTree as ElementTree
from pathlib import Path


NO_RESULT = "no result (stopped before the tests)"


def emit(text: str) -> None:
    print(text)
    summary = os.environ.get("GITHUB_STEP_SUMMARY")
    if summary:
        with open(summary, "a", encoding="utf-8") as out:
            out.write(text + "\n")


def cases(directories: list[str]) -> list[dict]:
    found = []
    for directory in directories:
        for path in sorted(Path(directory).glob("TEST-*.xml")):
            for case in ElementTree.parse(path).getroot().iter("testcase"):
                if case.find("failure") is not None or case.find("error") is not None:
                    result = "failed"
                elif case.find("skipped") is not None:
                    result = "skipped"
                else:
                    result = "passed"
                found.append(
                    {
                        "class": case.get("classname", "").rsplit(".", 1)[-1],
                        "name": case.get("name", "").removesuffix("[jvm]"),
                        "result": result,
                        "seconds": float(case.get("time") or 0),
                    }
                )
    return found


def verdict(tests: list[dict], missing: list[str]) -> str:
    if missing or not tests or any(t["result"] == "failed" for t in tests):
        return "failed"
    if any(t["result"] == "skipped" for t in tests):
        return "incomplete"
    return "tested"


def attempt_of(result: dict) -> int:
    """The run attempt a result file names; 0 when it names none."""
    attempt = result.get("attempt")
    return attempt if isinstance(attempt, int) and not isinstance(attempt, bool) and attempt > 0 else 0


def shown(result: dict) -> str:
    """The verdict of a result file as the summary words it."""
    if not result.get("tests") and result.get("missingClasses"):
        return NO_RESULT
    return str(result.get("verdict"))


def record(args: argparse.Namespace) -> int:
    if not args.attempt.isdigit() or int(args.attempt) < 1:
        print(f"--attempt must be a run attempt from 1, not {args.attempt!r}", file=sys.stderr)
        return 2
    facts = dict(item.split("=", 1) for item in args.set)
    tests = cases(args.directories)
    missing = sorted(set(args.expect) - {t["class"] for t in tests})
    result = {
        "minor": args.minor,
        "attempt": int(args.attempt),
        **facts,
        "verdict": verdict(tests, missing),
        "missingClasses": missing,
        "tests": tests,
    }
    Path(args.out).parent.mkdir(parents=True, exist_ok=True)
    Path(args.out).write_text(json.dumps(result, indent=2) + "\n", encoding="utf-8")

    lines = [f"### {args.minor}: {result['verdict']}", "", f"- attempt: `{result['attempt']}`"]
    lines += [f"- {key}: `{value}`" for key, value in facts.items()]
    lines += [f"- missing test class: `{name}`" for name in missing]
    lines += ["", "| Test class | Test | Result | Seconds |", "| --- | --- | --- | --- |"]
    lines += [f"| {t['class']} | {t['name']} | {t['result']} | {t['seconds']:.1f} |" for t in tests]
    emit("\n".join(lines))
    return 0 if result["verdict"] == "tested" else 1


def summary(args: argparse.Namespace) -> int:
    lines = [
        f"## {args.title}",
        "",
        "| Minor | Server | Passed | Failed | Skipped | Attempt | Result |",
        "| --- | --- | --- | --- | --- | --- | --- |",
    ]
    earlier_lines = []
    all_tested = True
    for minor in args.minors:
        # A downloaded artifact keeps the paths of the job, so the files of a minor are searched for: one per attempt
        # that recorded a result.
        results = [json.loads(path.read_text(encoding="utf-8")) for path in sorted(Path(args.results).rglob(f"{minor}.json"))]
        if not results:
            lines.append(f"| {minor} | | | | | | no result (no result file) |")
            all_tested = False
            continue
        results.sort(key=attempt_of)
        result, earlier = results[-1], results[:-1]
        attempt = attempt_of(result)
        count = {state: sum(1 for t in result["tests"] if t["result"] == state) for state in ("passed", "failed", "skipped")}
        verdict = shown(result)
        # A file of another minor or another commit says nothing about this run; nor does one whose attempt is unknown
        # or not the only newest.
        if result.get("minor") != minor:
            verdict = f"failed: the file is of minor {result.get('minor')}"
        elif args.commit and result.get("commit") != args.commit:
            verdict = f"failed: the file is of commit {result.get('commit')}"
        elif attempt == 0:
            verdict = "failed: the file names no run attempt"
        elif any(attempt_of(other) == attempt for other in earlier):
            verdict = f"failed: more than one file of attempt {attempt}"
        all_tested = all_tested and verdict == "tested"
        lines.append(
            f"| {minor} | {f'`{server}`' if (server := result.get('server')) else ''} | {count['passed']} | {count['failed']} | {count['skipped']} "
            f"| {attempt or '?'} | {verdict} |"
        )
        for other in earlier:
            if other.get("verdict") != "tested":
                failed = [f"{t['class']}.{t['name']}" for t in other.get("tests", []) if t["result"] != "passed"]
                if shown(other) != NO_RESULT:
                    failed += [f"{name} (did not run)" for name in other.get("missingClasses", [])]
                earlier_lines.append(
                    f"- {minor}, attempt {attempt_of(other) or '?'}: {shown(other)}"
                    + (f": {', '.join(failed)}" if failed else "")
                )
    if earlier_lines:
        lines += ["", "Earlier attempts that were not tested:", "", *earlier_lines]
    lines += ["", f"Library commit `{args.commit}`." if args.commit else ""]
    emit("\n".join(lines).rstrip())
    return 0 if all_tested else 1


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    commands = parser.add_subparsers(dest="command", required=True)

    rec = commands.add_parser("record")
    rec.add_argument("--minor", required=True)
    rec.add_argument("--out", required=True)
    rec.add_argument(
        "--attempt",
        default=os.environ.get("GITHUB_RUN_ATTEMPT", "1"),
        help="the run attempt; by default GITHUB_RUN_ATTEMPT, or 1 outside GitHub Actions",
    )
    rec.add_argument("--expect", action="append", default=[], help="a test class that must have run")
    rec.add_argument("--set", action="append", default=[], help="key=value, a fact of the run")
    rec.add_argument("directories", nargs="+")

    summ = commands.add_parser("summary")
    summ.add_argument("--results", required=True)
    summ.add_argument("--title", default="Compatibility")
    summ.add_argument("--commit", default="")
    summ.add_argument("minors", nargs="+")

    args = parser.parse_args()
    return record(args) if args.command == "record" else summary(args)


if __name__ == "__main__":
    sys.exit(main())
