#!/usr/bin/env bash
# Checks that each section of CONTRIBUTING.md that a tracked file names, as `"Title" in CONTRIBUTING.md` or
# `CONTRIBUTING.md, "Title"` (quotes escaped or not), is a heading there.
set -euo pipefail
cd "$(git rev-parse --show-toplevel)"

failed=0
while IFS= read -r title; do
  grep -qxF -e "## $title" -e "### $title" -e "#### $title" CONTRIBUTING.md || {
    echo "\"$title\" is named as a section of CONTRIBUTING.md, but it has none of that name:"
    git grep -nF "$title" -- ':!CONTRIBUTING.md' ':!config/contributing-sections.sh' | sed 's/^/  /'
    failed=1
  }
done < <(git grep -hoE '\\?"[^"\\]+\\?" in CONTRIBUTING\.md|CONTRIBUTING\.md, \\?"[^"\\]+\\?"' -- ':!CONTRIBUTING.md' ':!config/contributing-sections.sh' |
  sed -E 's/\\"/"/g; s/^"([^"]+)" in CONTRIBUTING\.md$/\1/; s/^CONTRIBUTING\.md, "([^"]+)"$/\1/' | sort -u)
exit "$failed"
