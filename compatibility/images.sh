#!/usr/bin/env bash
# Pulls every image the live suite starts into a fresh kind node before samples.sh and the tests: the sample
# workloads of samples.yaml and the pods the tests create (LiveConformanceTest, LiveApplyTest, LiveExecTest,
# LivePortForwardTest, LiveServiceProxyTest, WriteContractTest).
# The tests then never wait for a registry; anonymous pulls from Docker Hub on hosted runners are slow and
# rate-limited. Every image field of those files must be a fully qualified reference pinned by digest, or a
# constant of the same file that is one; anything else, an unqualified, tag-only or computed name, fails this script.
# Runs crictl inside the node container, so it needs no tool on the host but docker.
#
# Usage: compatibility/images.sh <node container>, for example matrix-1-37-control-plane; compatibility/images.sh
# --check only checks the files and prints the images.
set -euo pipefail

node=${1:?usage: images.sh <node container> | --check}
cd "$(dirname "$0")/.."

sources=(
  compatibility/samples.yaml
  kube-kmp-client/src/jvmTest/kotlin/io/github/johnnycube/kubekmp/client/LiveConformanceTest.kt
  kube-kmp-client/src/jvmTest/kotlin/io/github/johnnycube/kubekmp/client/LiveApplyTest.kt
  kube-kmp-client/src/jvmTest/kotlin/io/github/johnnycube/kubekmp/client/LiveExecTest.kt
  kube-kmp-client/src/jvmTest/kotlin/io/github/johnnycube/kubekmp/client/LivePortForwardTest.kt
  kube-kmp-client/src/jvmTest/kotlin/io/github/johnnycube/kubekmp/client/LiveServiceProxyTest.kt
  kube-kmp-testing/src/commonTest/kotlin/io/github/johnnycube/kubekmp/testing/WriteContractTest.kt
)
pinned='(docker\.io|registry\.k8s\.io|ghcr\.io|quay\.io)/[a-z0-9._/-]+(:[A-Za-z0-9._-]+)?@sha256:[0-9a-f]{64}'
qualified='(docker\.io|registry\.k8s\.io|ghcr\.io|quay\.io)/[a-z0-9._/-]+(:[A-Za-z0-9._-]+)?(@sha256:[0-9a-f]{64})?'
images=()
bad=0

# Every image field, "image":"..." in the tests and image: in the samples, must be a fully qualified reference pinned
# by digest, or $NAME of a constant of the same file that is one. An unqualified, tag-only or computed name fails.
for file in "${sources[@]}"; do
  while IFS= read -r value; do
    if [[ $value =~ ^\$\{?([A-Z][A-Z0-9_]*)\}?$ ]]; then
      name=${BASH_REMATCH[1]}
      constant=$(sed -nE "s/^.*const val $name = \"([^\"]*)\".*$/\1/p" "$file" | head -n 1)
      if [ -z "$constant" ]; then
        echo "$file: image \$$name is no string constant of that file" >&2
        bad=1
        continue
      fi
      value=$constant
    fi
    if [[ $value =~ ^${pinned}$ ]]; then
      images+=("$value")
    else
      echo "$file: image not fully qualified and pinned by digest: $value" >&2
      bad=1
    fi
  done < <(grep -oE '"image" *: *"[^"]*"|^[[:space:]-]*image:[[:space:]]*[^[:space:]#]+' "$file" \
    | sed -E 's/^"image" *: *"([^"]*)"$/\1/; s/^[[:space:]-]*image:[[:space:]]*//; s/^"(.*)"$/\1/')
done

# Any other mention of an image of those registries must be pinned too, for example a constant used elsewhere.
while IFS= read -r image; do
  case "$image" in
    *@sha256:*) ;;
    *) echo "Not pinned by digest: $image" >&2; bad=1 ;;
  esac
done < <(grep -hoE "$qualified" "${sources[@]}" | sort -u)

if [ "${#images[@]}" -eq 0 ]; then
  echo "No image field found in ${sources[*]}" >&2
  bad=1
fi
[ "$bad" -eq 0 ] || exit 1
mapfile -t images < <(printf '%s\n' "${images[@]}" | sort -u)
if [ "$node" = --check ]; then
  printf '%s\n' "${images[@]}"
  exit 0
fi

for image in "${images[@]}"; do
  for attempt in 1 2 3; do
    if timeout 180 docker exec "$node" crictl pull "$image"; then
      continue 2
    fi
    echo "Pull $attempt of $image failed" >&2
    sleep $((attempt * 15))
  done
  echo "Could not pull $image" >&2
  exit 1
done
docker exec "$node" crictl images --digests
