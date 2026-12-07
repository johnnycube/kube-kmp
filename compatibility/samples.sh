#!/usr/bin/env bash
# Applies samples.yaml to a fresh kind cluster and waits until the log tests can use it: web ready, batch-worker
# unschedulable. Runs kubectl inside the node container with the cluster's own admin kubeconfig, so it needs no
# kubectl on the host and never reads a kubeconfig of the host.
#
# Usage: compatibility/samples.sh <node container>, for example matrix-1-37-control-plane.
set -euo pipefail

node=${1:?usage: samples.sh <node container>}
here=$(cd "$(dirname "$0")" && pwd)

k() { docker exec -i "$node" kubectl --kubeconfig /etc/kubernetes/admin.conf "$@"; }

k apply -f - < "$here/samples.yaml"
k -n shop rollout status deployment/web --timeout=300s
k -n payments wait pod/batch-worker --timeout=120s \
  --for=jsonpath='{.status.conditions[?(@.type=="PodScheduled")].reason}'=Unschedulable
