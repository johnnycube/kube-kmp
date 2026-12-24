"""Self-test of release_docs.py: python3 -m unittest discover -s compatibility"""

import contextlib
import io
import subprocess
import tempfile
import unittest
from pathlib import Path

import release_docs as docs

READY = {
    "README.md": (
        "# kube-kmp\n\n```kotlin\nimplementation(\"io.github.johnnycube:kube-kmp-client:1.0.0\")\n```\n\n"
        "## Status\n\nVersion 1.0.0 (tag `v1.0.0`). The notes of every release are in docs/releases/.\n"
    ),
    "SECURITY.md": "Every file on Maven Central is signed with the GnuPG key.\n",
    "CONTRIBUTING.md": "# Contributing\n\nThe notes may not say \"before the tag\".\n",
    "docs/ROADMAP.md": "# Roadmap\n\nWhat kube-kmp 1.0 has.\n",
    "docs/COMPATIBILITY.md": "| kube-kmp | older | 1.36 | 1.37 |\n| --- | --- | --- | --- |\n| 1.0.0 | best effort | tested | tested |\n",
    "docs/releases/v1.0.0.md": "<!-- The notes of 1.0.0. -->\n\n# kube-kmp 1.0.0\n\nTested against 1.34 to 1.37.\n",
}


class ReleaseDocsTest(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.root = Path(directory.name)
        for path, text in READY.items():
            self.write(path, text)
        self.version("1.0.0")

    def write(self, path, text):
        file = self.root / path
        file.parent.mkdir(parents=True, exist_ok=True)
        file.write_text(text)

    def edit(self, path, old, new):
        text = (self.root / path).read_text()
        self.assertIn(old, text)
        self.write(path, text.replace(old, new))

    def version(self, version):
        self.write("build.gradle.kts", f'allprojects {{\n    version = "{version}"\n}}\n')

    def run_it(self, *arguments):
        errors = io.StringIO()
        with contextlib.redirect_stderr(errors), contextlib.redirect_stdout(io.StringIO()):
            code = docs.main(list(arguments), self.root)
        return code, errors.getvalue()

    def passes(self, *arguments):
        self.assertEqual((0, ""), self.run_it(*arguments))

    def fails(self, expected, *arguments):
        code, errors = self.run_it(*arguments)
        self.assertEqual(1, code)
        self.assertIn(expected, errors)

    def test_ready_docs_pass(self):
        self.passes()

    def test_notes_that_are_missing_or_a_draft(self):
        (self.root / "docs/releases/v1.0.0.md").unlink()
        self.fails("v1.0.0.md, the notes of v1.0.0, is missing")
        self.write("docs/releases/v1.0.0.md", "<!-- DRAFT -->\n# kube-kmp 1.0.0\n")
        self.fails("still a draft, it says \"DRAFT\"")
        # A rewrap breaks no phrase.
        self.write("docs/releases/v1.0.0.md", "# kube-kmp 1.0.0\n\nTested against: to be filled in\nbefore the\n   tag.\n")
        self.fails("it says \"to be filled in\"")
        self.fails("it says \"before the tag\"")

    def test_unreleased_notes_are_taken_in(self):
        self.write("docs/releases/unreleased.md", "# kube-kmp, unreleased\n")
        self.fails("unreleased.md is still there")

    def test_the_status_names_the_version(self):
        self.edit("README.md", "Version 1.0.0 (tag `v1.0.0`)", "Version 0.5.0 (tag `v0.5.0`)")
        self.fails("does not say \"Version 1.0.0 (tag `v1.0.0`)\"")
        self.edit("README.md", "Version 0.5.0 (tag `v0.5.0`)", "Version 1.0.0\n(tag `v1.0.0`)")
        self.passes()

    def test_the_coordinates_have_the_version(self):
        self.version("1.0.1")
        self.edit("README.md", "1.0.0 (tag `v1.0.0`)", "1.0.1 (tag `v1.0.1`)")
        self.write("docs/releases/v1.0.1.md", "# kube-kmp 1.0.1\n")
        self.fails("README.md has the coordinate io.github.johnnycube:kube-kmp-client:1.0.0, not of 1.0.1")
        guide = "docs/integration/transport-and-client.md"
        self.write(guide, "`io.github.johnnycube:kube-kmp-testing:1.0.0`\n")
        self.fails(f"{guide} has the coordinate io.github.johnnycube:kube-kmp-testing:1.0.0, not of 1.0.1")

    def test_what_is_true_only_before_the_release(self):
        for path, text in (
            ("README.md", "Nothing is on Maven\nCentral yet: use a tag."),
            ("README.md", "The next release is 1.0.0, the first."),
            ("README.md", "its notes are drafted in docs/releases/v1.0.0.md."),
            ("README.md", "1.0.0 is not released\nyet: until it is, take a tag."),
            ("SECURITY.md", "No version is there yet."),
            ("CONTRIBUTING.md", "Nothing is published yet."),
            ("SECURITY.md", "Every file on Maven Central will be signed."),
            ("docs/ROADMAP.md", "1.0.0 is not tagged yet."),
            ("docs/ROADMAP.md", "Nothing is uploaded yet."),
            ("docs/ROADMAP.md", "The three reviews themselves have not been\nmade yet."),
            ("docs/ROADMAP.md", "## Before the tag\n\n- A green run."),
            ("docs/ROADMAP.md", "A green run for every minor, before\nthe tag; the matrix generated."),
            ("docs/ROADMAP.md", "No result is committed, so no cell says tested."),
            ("docs/COMPATIBILITY.md", "No version is recorded as tested\nyet: none are."),
            ("docs/COMPATIBILITY.md", "6. `main`, the code that becomes 1.0.0: no run on kind yet."),
            ("docs/ROADMAP.md", "the notes of 1.0.0 (`docs/releases/v1.0.0.md`, a draft)."),
        ):
            with self.subTest(text=text):
                before = (self.root / path).read_text()
                self.write(path, before + text + "\n")
                self.fails(f"{path} still says")
                self.write(path, before)
        self.passes()

    def test_the_compatibility_matrix_has_a_row_for_the_version(self):
        self.edit("docs/COMPATIBILITY.md", "| 1.0.0 |", "| next (`main`) |")
        self.fails("docs/COMPATIBILITY.md has no row of 1.0.0 in its matrix")
        (self.root / "docs/COMPATIBILITY.md").unlink()
        self.fails("docs/COMPATIBILITY.md has no row of 1.0.0 in its matrix")

    def test_the_signing_key_is_the_same_in_every_file(self):
        self.edit("SECURITY.md", "GnuPG key", f"GnuPG key `{'A' * 40}`")
        self.passes()
        self.edit("README.md", "## Status", f"Signed with `{'B' * 40}`.\n\n## Status")
        self.fails("README.md names the signing key " + "B" * 40 + ", SECURITY.md " + "A" * 40)

    def test_the_key_about_to_sign_is_the_documented_one(self):
        self.edit("SECURITY.md", "GnuPG key", f"GnuPG key `{'A' * 40}`")
        self.passes("--signing-key", "A" * 40)
        self.fails(f"the signing key is {'B' * 40}, and SECURITY.md names {'A' * 40}", "--signing-key", "B" * 40)
        self.fails("the signing key is none", "--signing-key", "")
        self.edit("SECURITY.md", "GnuPG key", f"old key `{'B' * 40}`, GnuPG key")
        self.fails("SECURITY.md names", "--signing-key", "B" * 40)

    def test_a_0_x_release_is_not_held_to_central(self):
        self.version("0.5.0")
        self.edit("README.md", "1.0.0 (tag `v1.0.0`)", "0.5.0 (tag `v0.5.0`)")
        self.edit("README.md", "## Status", "## Status\n\nNothing is on Maven Central yet. The next release is 1.0.0.")
        self.edit("docs/COMPATIBILITY.md", "| 1.0.0 |", "| 0.5.0 |")
        self.write("docs/releases/v0.5.0.md", "# kube-kmp 0.5.0\n")
        self.passes()

    def test_only_a_release_commit_is_checked_in_ci(self):
        self.write("docs/releases/unreleased.md", "# kube-kmp, unreleased\n")
        self.fails("unreleased.md is still there", "--if-release-commit")
        # Between releases: the next minor is set for a growth, unreleased.md is there and the notes of 1.1.0 are not.
        self.version("1.1.0")
        self.passes("--if-release-commit")
        self.fails("v1.1.0.md, the notes of v1.1.0, is missing")
        # The release commit took unreleased.md into the notes, or renamed it.
        (self.root / "docs/releases/unreleased.md").unlink()
        self.fails("v1.1.0.md, the notes of v1.1.0, is missing", "--if-release-commit")
        self.version("1.0.0")
        git = ["git", "-C", str(self.root), "-c", "user.name=t", "-c", "user.email=t@example.org", "-c", "commit.gpgsign=false",
               "-c", "tag.gpgsign=false"]
        subprocess.run(["git", "init", "-q", str(self.root)], check=True)
        subprocess.run(git + ["commit", "-q", "--allow-empty", "-m", "x"], check=True)
        subprocess.run(git + ["tag", "v1.0.0"], check=True)
        self.write("README.md", "Version 0.5.0\n")
        self.passes("--if-release-commit")
        self.fails("does not say")


if __name__ == "__main__":
    unittest.main()
