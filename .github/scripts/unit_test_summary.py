#!/usr/bin/env python3
"""Count unit tests from Gradle's JUnit XML and name every failure and skip.

usage: unit_test_summary.py <gradle test task> [...]

Exits 1 if any task has no test results, or any test failed.
"""
import os
import pathlib
import re
import subprocess
import sys
import xml.etree.ElementTree as ET


def git(*args):
    return subprocess.run(["git", *args], capture_output=True, text=True).stdout.strip()


def tested_commits():
    parents = git("log", "-1", "--format=%P").split()
    if len(parents) == 2:
        return f"PR commit `{parents[1]}` merged into base commit `{parents[0]}`"
    return f"commit `{git('rev-parse', 'HEAD')}`"


def where(trace, name):
    """The lines of the test's own file in a stack trace, innermost first."""
    test_class = next((part for part in name.split(".") if part[:1].isupper()), "")
    lines = list(dict.fromkeys(re.findall(rf"\(({re.escape(test_class)}\.kt:\d+)\)", trace)))
    return f" [{', '.join(lines[:5])}]" if lines else ""


def main(tasks):
    lines = ["## Android unit tests", "", f"Tested: {tested_commits()}", ""]
    ok = True
    for task in tasks:
        cases = [
            case
            for report in sorted(pathlib.Path("app/build/test-results", task).glob("*.xml"))
            for case in ET.parse(report).getroot().iter("testcase")
        ]
        failed, skipped = [], []
        for case in cases:
            name = f"{case.get('classname')}.{case.get('name')}"
            problem = case.find("failure")
            if problem is None:
                problem = case.find("error")
            if problem is not None:
                trace = problem.text or ""
                reason = (problem.get("message") or trace).strip().splitlines()
                failed.append(f"{name}: {reason[0][:300] if reason else 'no message'}{where(trace, name)}")
            elif case.find("skipped") is not None:
                skipped.append(name)
        passed = len(cases) - len(failed) - len(skipped)
        lines.append(
            f"**{task}**: {len(cases)} tests, {passed} passed, "
            f"{len(failed)} failed, {len(skipped)} skipped"
        )
        lines += [f"- FAILED {item}" for item in failed]
        lines += [f"- skipped {item}" for item in skipped]
        if not cases:
            lines.append("- FAILED: no test results. A run that tests nothing is not a pass.")
        lines.append("")
        ok = ok and bool(cases) and not failed
    text = "\n".join(lines)
    print(text)
    if os.environ.get("GITHUB_STEP_SUMMARY"):
        with open(os.environ["GITHUB_STEP_SUMMARY"], "a") as out:
            out.write(text + "\n")
    return 0 if ok else 1


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
