#!/usr/bin/env python3
"""Queues deletion tests from a CI job and fails the job unless every one passes. Standard library only.

    POD_SERVER=https://pod.example.com POD_TOKEN=podci_... python3 pod_ci.py --scenarios 101,102,103

A runner for the token's environment must be online: it does the testing, and this only asks for it.
Exit status: 0 every run passed, 1 a rule was broken, 2 nothing was proved (invalid, not run in time, or refused).
"""
import argparse
import json
import os
import sys
import time
import urllib.error
import urllib.request

FINISHED = {"PASSED", "BROKEN", "INVALID", "CANCELLED", "ABANDONED"}


class NoRedirects(urllib.request.HTTPRedirectHandler):
    """A redirect would carry the token to wherever it points."""

    def redirect_request(self, *args, **kwargs):
        return None


HTTP = urllib.request.build_opener(NoRedirects)


def call(server, token, path, body=None):
    request = urllib.request.Request(
        server + path, data=None if body is None else json.dumps(body).encode(),
        headers={"Authorization": "Bearer " + token, "Content-Type": "application/json"})
    try:
        with HTTP.open(request, timeout=30) as response:
            return json.load(response)
    except urllib.error.HTTPError as error:
        try:
            why = json.load(error).get("detail") or error.reason
        except ValueError:
            why = error.reason
        raise SystemExit(refused(f"The server answered {error.code}: {why}"))


def refused(message):
    print(message, file=sys.stderr)
    return 2


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--scenarios", required=True, help="numbers separated by commas")
    parser.add_argument("--mode", help="normal, retrying or guarded; leave out for a connected app")
    parser.add_argument("--seed", type=int, default=1)
    parser.add_argument("--users", type=int)
    parser.add_argument("--deletes", type=int)
    parser.add_argument("--timeout-minutes", type=float, default=30)
    options = parser.parse_args()

    server = os.environ.get("POD_SERVER", "").rstrip("/")
    token = os.environ.get("POD_TOKEN", "")
    if not server or not token:
        return refused("Set POD_SERVER and POD_TOKEN")
    try:
        scenarios = [int(number) for number in options.scenarios.split(",")]
    except ValueError:
        return refused("--scenarios takes numbers separated by commas")

    runs = {}
    try:
        for scenario in scenarios:
            body = {"scenario": scenario, "mode": options.mode or None, "seed": options.seed,
                    "users": options.users, "deletes": options.deletes}
            runs[call(server, token, "/api/ci/runs", body)["id"]] = scenario
            print(f"Queued scenario {scenario}", flush=True)

        outcomes = {}
        deadline = time.monotonic() + options.timeout_minutes * 60
        while len(outcomes) < len(runs) and time.monotonic() < deadline:
            for run, scenario in runs.items():
                if run in outcomes:
                    continue
                answer = call(server, token, "/api/ci/runs/" + run)
                state = answer["run"]["state"]
                if state in FINISHED:
                    outcomes[run] = state
                    print(f"Scenario {scenario}: {state}  {server}/#/runs/{run}")
                    for finding in answer["findings"]:
                        print(f"  rule {finding['rule']} ({finding['title']}) in {finding['store']}, "
                              f"{finding['usersAffected']} users: {finding['cause']}")
                    reason = (answer["run"].get("result") or {}).get("invalidReason")
                    if reason:
                        print(f"  {reason}")
                    sys.stdout.flush()
            if len(outcomes) < len(runs):
                time.sleep(3)
    except (urllib.error.URLError, TimeoutError, ValueError) as error:
        return refused(f"Could not talk to the server: {error}")

    if "BROKEN" in outcomes.values():
        return 1
    if len(outcomes) < len(runs):
        return refused("Not every run finished in time; is a runner online?")
    return 0 if set(outcomes.values()) == {"PASSED"} else 2


if __name__ == "__main__":
    sys.exit(main())
