#!/usr/bin/env bash
# The load test against this machine's server: ./run.sh, or with less: RUNS=10 SECONDS_=20 ./run.sh
# It adds a "Load test" workspace and its events to the server's database.
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd)
curl -sf -m 3 http://127.0.0.1:47080/actuator/health >/dev/null || { echo "Start the server first: ./pod server" >&2; exit 1; }

stored() {
    docker exec pod-server-db-1 psql -U pod_owner -d pod -At \
        -c "SELECT count(*) FROM run_event WHERE message LIKE 'load event %'"
}

before=$(stored)
status=0
docker run --rm -i --network host --memory 512m \
    -e RUNS="${RUNS:-50}" -e EVENTS_PER_SECOND="${EVENTS_PER_SECOND:-100}" -e SECONDS="${SECONDS_:-60}" \
    grafana/k6:2.4.0 run - <"$here/events.js" || status=$?
echo "Events stored by this test: $(($(stored) - before)) of $((${RUNS:-50} * ${SECONDS_:-60} * ${EVENTS_PER_SECOND:-100}))"
exit $status
