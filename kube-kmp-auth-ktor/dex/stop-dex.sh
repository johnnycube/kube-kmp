#!/usr/bin/env bash
# Stops the Dex of start-dex.sh and removes the files it generated.
set -euo pipefail
DIR="$(cd "$(dirname "$0")" && pwd)"
"${CONTAINER_CLI:-podman}" rm -f kubekmp-it-dex >/dev/null 2>&1 || true
if [ -d "$DIR/.run" ]; then
  rm -f "$DIR/.run/ca.crt" "$DIR/.run/tls.crt" "$DIR/.run/tls.key" "$DIR/.run/config.yaml" "$DIR/.run/env"
  rmdir "$DIR/.run" 2>/dev/null || true
fi
