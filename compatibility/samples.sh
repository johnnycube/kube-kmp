#!/usr/bin/env bash
# Applies samples.yaml to a fresh kind cluster and waits until the log tests can use it: web ready, api restarted
# at least once, batch-worker unschedulable. Runs kubectl inside the node container with the cluster's own admin
# kubeconfig, so it needs no kubectl on the host and never reads a kubeconfig of the host.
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

for _ in $(seq 1 120); do
  restarts=$(k -n payments get pods -l app=api -o jsonpath='{.items[*].status.containerStatuses[*].restartCount}')
  for count in $restarts; do
    if [ "$count" -gt 0 ]; then
      echo "payments/api restarted $count time(s)"
      exit 0
    fi
  done
  sleep 2
done
echo "payments/api did not restart within 4 minutes" >&2
k -n payments get pods -o wide >&2
exit 1
