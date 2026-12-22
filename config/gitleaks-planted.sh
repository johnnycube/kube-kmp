#!/usr/bin/env bash
# Checks that .gitleaks.toml allows only the text it names, and no secret next to it. It takes each file the allowlists name,
# as it is now and as it was in each commit where gitleaks finds something in it without the allowlists. Each such version must
# give no finding with them. Then a key made here for the check goes into the version, one place at a time: after each line of
# each finding gitleaks has without the allowlists, and at the end. Each must give a finding: a key inside such a finding could
# otherwise be swallowed by an allowed match. The hooks run it when it or .gitleaks.toml changes, and CI always. Needs git,
# gitleaks, jq and openssl.
set -euo pipefail

root="$(git rev-parse --show-toplevel)"
config="$root/.gitleaks.toml"
work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT

printf '[extend]\nuseDefault = true\n' >"$work/default.toml"
openssl genpkey -algorithm EC -pkeyopt ec_paramgen_curve:P-256 -out "$work/planted.pem" 2>/dev/null

# gitleaks in <dir> with <config>, and a JSON report if given. Exit code 0: no finding, 1: a finding.
scan() { # <dir> <config> [report]
  local status=0
  (cd "$1" && gitleaks dir . --config "$2" --no-banner --log-level error --redact \
    ${3:+--report-format json --report-path "$3"}) >/dev/null || status=$?
  [ "$status" -le 1 ] || { echo "gitleaks failed in $1" >&2; exit 2; }
  return "$status"
}

# Each path is written as '''^the/path\.kt$''', on the line of "paths =" or on a line of its own below it.
mapfile -t files < <(grep -oE "^(paths = \[)? *'''\^[^']*\\\$'''" "$config" | sed -E "s/^.*'''\^//; s/\\\$'''\$//; s/\\\\\././g")
[ "${#files[@]}" -gt 0 ] || { echo "no paths in $config" >&2; exit 2; }

(cd "$root" && gitleaks git --config "$work/default.toml" --no-banner --log-level error --redact \
  --report-format json --report-path "$work/history.json" >/dev/null) || [ $? -eq 1 ]

failed=0
versions=0
check() { # <file> <where it comes from> <its text>
  local file="$1" from="$2" text="$3" tree="$work/tree" line
  rm -rf "$tree" && mkdir -p "$tree/$(dirname "$file")" && cp "$text" "$tree/$file"
  versions=$((versions + 1))
  if ! scan "$tree" "$config"; then echo "$file ($from): gitleaks finds something"; failed=1; fi
  scan "$tree" "$work/default.toml" "$work/findings.json" || true
  for line in $({ jq -r '.[] | range(.StartLine; .EndLine + 1)' "$work/findings.json"; wc -l <"$text"; } | sort -nu); do
    { head -n "$line" "$text"; cat "$work/planted.pem"; tail -n "+$((line + 1))" "$text"; } >"$tree/$file"
    if scan "$tree" "$config"; then echo "$file ($from): a key after line $line is no finding"; failed=1; fi
  done
}

for file in "${files[@]}"; do
  found=0
  if [ -f "$root/$file" ]; then
    check "$file" "now" "$root/$file"
    found=1
  fi
  for commit in $(jq -r --arg file "$file" '.[] | select(.File == $file) | .Commit' "$work/history.json" | sort -u); do
    git -C "$root" show "$commit:$file" >"$work/version"
    check "$file" "${commit:0:8}" "$work/version"
    found=1
  done
  [ "$found" -eq 1 ] || { echo "$file: named in .gitleaks.toml, but neither there nor found in the history"; failed=1; }
done

[ "$failed" -eq 0 ] && echo "gitleaks finds a planted key in each of $versions versions of ${#files[@]} files"
exit "$failed"
