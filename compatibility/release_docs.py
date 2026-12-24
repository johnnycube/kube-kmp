#!/usr/bin/env python3
"""Checks that the docs of the version in build.gradle.kts say what its tag has to say, before the tag is made.

Standard library only, like api_baseline.py. A tag never moves, and what it says of Maven Central must be true before the
upload and after it (CONTRIBUTING.md, "The tag"). So CI runs this on every commit that prepares a release, and release.yml
runs it again on the tag before the upload.

  release_docs.py                     checks the docs of the build's version; exits with 1 when one is not ready
  release_docs.py --if-release-commit the same, but only on a commit that prepares a release: its version has no tag yet,
                                      and it has the notes docs/releases/v<version>.md or no longer has unreleased.md. A
                                      commit between releases, whose version may already be the next minor (CONTRIBUTING.md,
                                      "The public API"), still has unreleased.md and no notes of its version, and passes
  release_docs.py --signing-key FPR   checks only that FPR, the fingerprint of the key that release.yml is about to sign with,
                                      is the one SECURITY.md tells everybody to check the files with

What it checks, on the text with its line breaks and runs of blanks made one blank, so that a rewrap hides nothing:

  - docs/releases/v<version>.md is there and is no draft: it does not say "before the tag", "to be filled in" or DRAFT;
  - docs/releases/unreleased.md is gone, taken into the notes;
  - the README's "Status" names the version and its tag;
  - docs/COMPATIBILITY.md has a row of the version in its matrix;
  - the README names no other signing key than SECURITY.md;
  - from 1.0.0 on, every coordinate io.github.johnnycube:kube-kmp-...:<version> in the README and in docs/integration/ has
    the version, and the README, SECURITY.md, CONTRIBUTING.md, docs/ROADMAP.md and docs/COMPATIBILITY.md no longer say what
    is true only before the release (stale); in docs/ROADMAP.md that is also "before the tag", anywhere.

It reads phrases, not meaning: a sentence of the same sense in other words is left to the review of the release commit.
"""

import argparse
import re
import subprocess
import sys
from pathlib import Path

VERSION = re.compile(r'^    version = "(.*)"$', re.M)
NOTES_DRAFT = (re.compile(r"before the tag", re.I), re.compile(r"to be filled in", re.I), re.compile(r"\bDRAFT\b"))
COORDINATE = re.compile(r"io\.github\.johnnycube:kube-kmp-[\w-]+:([\w.+-]+)")
STATUS_FILES = ("README.md", "SECURITY.md", "CONTRIBUTING.md", "docs/ROADMAP.md", "docs/COMPATIBILITY.md")
# Where a reader copies a coordinate from.
COORDINATE_FILES = ("README.md", "docs/integration/transport-and-client.md", "docs/integration/auth-and-config.md")
FINGERPRINT = re.compile(r"\b[0-9A-F]{40}\b")


def stale(version: str, name: str) -> list:
    """What the file [name] says only while [version] is not released, as patterns over the flattened text."""
    escaped = re.escape(version)
    return [
        re.compile(pattern, re.I) for pattern in (
            r"Nothing is on Maven Central yet",
            r"No version is there yet",
            r"Nothing is uploaded yet",
            r"Nothing is published yet",
            r"not released yet",
            r"will be signed",
            r"not tagged yet",
            rf"The next release is {escaped}\b",
            r"notes are drafted",
            r"have not been made yet",
            rf"v{escaped}\.md`?\)?,? a draft",
            r"No version is recorded as tested yet",
            r"No result is committed",
            rf"becomes {escaped}\b",
            # CONTRIBUTING.md says it of every release.
            *([r"before the tag"] if name == "docs/ROADMAP.md" else []),
        )
    ]


def flat(text: str) -> str:
    return " ".join(text.split())


def version_of(root: Path) -> str:
    found = VERSION.search((root / "build.gradle.kts").read_text())
    if not found:
        raise SystemExit("release_docs.py: build.gradle.kts has no line `    version = \"...\"`")
    return found[1]


def tagged(root: Path, version: str) -> bool:
    tag = ["git", "-C", str(root), "rev-parse", "--verify", "--quiet", f"refs/tags/v{version}"]
    return subprocess.run(tag, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL).returncode == 0


def signing_keys(root: Path, name: str) -> list:
    file = root / name
    return sorted(set(FINGERPRINT.findall(file.read_text()))) if file.is_file() else []


def key_problems(root: Path, fingerprint: str) -> list:
    documented = signing_keys(root, "SECURITY.md")
    if fingerprint and documented == [fingerprint]:
        return []
    return [f"the signing key is {fingerprint or 'none'}, and SECURITY.md names {', '.join(documented) or 'none'}"]


def problems(root: Path, version: str) -> list:
    found = []
    notes = root / f"docs/releases/v{version}.md"
    if not notes.is_file() or not notes.read_text().strip():
        found.append(f"docs/releases/v{version}.md, the notes of v{version}, is missing or empty")
    else:
        text = flat(notes.read_text())
        found += [
            f"docs/releases/v{version}.md is still a draft, it says \"{match[0]}\": finish it, as its comment says"
            for match in (pattern.search(text) for pattern in NOTES_DRAFT) if match
        ]
    if (root / "docs/releases/unreleased.md").exists():
        found.append(f"docs/releases/unreleased.md is still there: take what it has into v{version}.md and delete it")
    readme = flat((root / "README.md").read_text())
    if f"Version {version} (tag `v{version}`)" not in readme:
        found.append(f"README.md, \"Status\", does not say \"Version {version} (tag `v{version}`)\"")
    compatibility = root / "docs/COMPATIBILITY.md"
    if not compatibility.is_file() or not re.search(rf"^\| {re.escape(version)} \|", compatibility.read_text(), re.M):
        found.append(f"docs/COMPATIBILITY.md has no row of {version} in its matrix")
    documented = signing_keys(root, "SECURITY.md")
    found += [
        f"README.md names the signing key {key}, SECURITY.md {', '.join(documented) or 'none'}"
        for key in signing_keys(root, "README.md") if key not in documented
    ]
    if int(version.split(".")[0]) >= 1:
        found += [
            f"{name} has the coordinate {match[0]}, not of {version}"
            for name in COORDINATE_FILES if (root / name).is_file()
            for match in COORDINATE.finditer((root / name).read_text()) if match[1] != version
        ]
        for name in STATUS_FILES:
            file = root / name
            text = flat(file.read_text()) if file.is_file() else ""
            found += [
                f"{name} still says \"{match[0]}\", which is true only before {version} is released"
                for match in (pattern.search(text) for pattern in stale(version, name)) if match
            ]
    return found


def main(arguments: list, root: Path) -> int:
    parser = argparse.ArgumentParser(description="Checks that the docs of the build's version are ready for its tag.")
    parser.add_argument("--if-release-commit", action="store_true", help="check only a commit that prepares a release")
    parser.add_argument("--signing-key", metavar="FPR", help="check only that this is the key SECURITY.md names")
    options = parser.parse_args(arguments)
    if options.signing_key is not None:
        found = key_problems(root, options.signing_key)
        for problem in found:
            print(f"release_docs.py: {problem}", file=sys.stderr)
        return 1 if found else 0
    version = version_of(root)
    if options.if_release_commit:
        if tagged(root, version):
            print(f"release_docs.py: v{version} is tagged already; nothing to check.")
            return 0
        notes, unreleased = (root / f"docs/releases/{name}.md" for name in (f"v{version}", "unreleased"))
        if not notes.exists() and unreleased.exists():
            print(f"release_docs.py: no release is prepared, as unreleased.md is there and v{version}.md is not; nothing to check.")
            return 0
    found = problems(root, version)
    if found:
        print(f"The docs are not ready for the tag v{version} (CONTRIBUTING.md, \"The tag\"):", file=sys.stderr)
        for problem in found:
            print(f"  {problem}", file=sys.stderr)
        return 1
    print(f"release_docs.py: the docs are ready for the tag v{version}.")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:], Path(__file__).resolve().parent.parent))
