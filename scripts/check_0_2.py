#!/usr/bin/env python3
"""Checks release 0.2's "done when" against the running platform and test stack:

  1. killing the runner mid-run leaves no fault active, and the run is interrupted, queued again and finished;
  2. so does stopping it with Ctrl-C or cancelling the run;
  3. one workspace cannot read another's data.

Run "./pod build" and "./pod server" first. It uses its own runner home, so your runner's identity is untouched.
Takes a few minutes. Needs only the standard library.
"""
import http.cookiejar
import json
import os
import signal
import subprocess
import sys
import tempfile
import time
import urllib.error
import urllib.request
import uuid
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
SERVER = os.environ.get("POD_SERVER", "http://127.0.0.1:47080")
TOXIPROXY = "http://127.0.0.1:46474"
STACK = ["docker", "compose", "-f", str(ROOT / "deploy" / "compose.yaml")]
HOME = Path(tempfile.mkdtemp(prefix="pod-check-"))
failures = []


class Person:
    """A browser session: keeps cookies and returns the CSRF token."""

    def __init__(self):
        self.jar = http.cookiejar.CookieJar()
        self.http = urllib.request.build_opener(urllib.request.HTTPCookieProcessor(self.jar))
        self.call("GET", "/api/session")
        email = f"{uuid.uuid4()}@example.test"
        self.call("POST", "/api/signup", {"email": email, "password": "correct horse battery", "workspace": "check"})
        self.call("GET", "/api/session")
        self.base = "/api/workspaces/" + self.call("GET", "/api/me")[1]["workspaces"][0]["id"]

    def call(self, method, path, body=None):
        request = urllib.request.Request(SERVER + path, method=method,
                                         data=None if body is None else json.dumps(body).encode())
        request.add_header("Content-Type", "application/json")
        for cookie in self.jar:
            if cookie.name == "XSRF-TOKEN":
                request.add_header("X-XSRF-TOKEN", cookie.value)
        try:
            with self.http.open(request, timeout=30) as response:
                text = response.read().decode()
                return response.status, json.loads(text) if text.startswith(("{", "[")) else text
        except urllib.error.HTTPError as error:
            return error.code, None


def check(holds, what):
    print(("  ok    " if holds else "  FAIL  ") + what, flush=True)
    if not holds:
        failures.append(what)


def wait(what, limit, probe):
    end = time.time() + limit
    while time.time() < end:
        value = probe()
        if value:
            return value
        time.sleep(0.3)
    raise SystemExit(f"Gave up after {limit}s waiting for {what}. Agent log: {HOME / 'agent.log'}")


def faults():
    """What is switched on right now, asked of Toxiproxy and Docker directly."""
    with urllib.request.urlopen(TOXIPROXY + "/proxies", timeout=5) as response:
        proxies = json.load(response)
    active = [f"{name} is cut" for name, proxy in proxies.items() if not proxy["enabled"]]
    active += [f"{name} has a {toxic['type']} toxic" for name, proxy in proxies.items() for toxic in proxy["toxics"]]
    paused = subprocess.run(STACK + ["ps", "-q", "--status", "paused", "indexer"], capture_output=True, text=True)
    if paused.stdout.strip():
        active.append("the indexer is paused")
    return active


def start_agent(*extra):
    log = open(HOME / "agent.log", "a")
    return subprocess.Popen([str(ROOT / "pod"), "agent", *extra], env={**os.environ, "POD_HOME": str(HOME)},
                            stdout=log, stderr=subprocess.STDOUT, start_new_session=True)


def kill(agent):
    os.killpg(agent.pid, signal.SIGKILL)   # no shutdown hook, no finally block: nothing gets to clean up
    agent.wait()


def run_of(person, run):
    return person.call("GET", f"{person.base}/runs/{run}")[1]["run"]


def events_of(person, run):
    return person.call("GET", f"{person.base}/runs/{run}/events")[1]


def queue(person, environment, scenario):
    status, made = person.call("POST", person.base + "/runs", {
        "environmentId": environment, "scenario": scenario, "mode": "guarded", "users": 100, "deletes": 20})
    assert status == 201, status
    return made["id"]


def wait_for_fault(person, run, store, attempt=1):
    wait(f"the fault on {store}", 180, lambda: any(
        event["type"] == "FAULT_ON" and event["store"] == store and event["attempt"] == attempt
        for event in events_of(person, run)))


def main():
    ann, bob = Person(), Person()
    app = ann.call("POST", ann.base + "/apps", {"name": "tickets"})[1]["id"]
    environment = ann.call("POST", f"{ann.base}/apps/{app}/environments", {"name": "test", "kind": "test"})[1]["id"]
    token = ann.call("POST", f"{ann.base}/environments/{environment}/runners", {"name": "check"})[1][
        "registrationToken"]
    agent = start_agent("--server", SERVER, "--register", token)
    try:
        runs = []
        for scenario, store, kind in ((3, "model", "a delayed connection"), (6, "qdrant", "a cut connection"),
                                      (1, "indexer", "a paused container")):
            print(f"\nkill -9 during {kind} (scenario {scenario})")
            run = queue(ann, environment, scenario)
            runs.append(run)
            wait_for_fault(ann, run, store)
            active = wait("the fault to show", 10, faults)
            check(bool(active), "the fault is really on: " + ", ".join(active))
            kill(agent)
            killed = time.time()
            wait("the watchdog to remove the fault", 60, lambda: not faults())
            check(True, f"no fault active {time.time() - killed:.0f}s after the kill")
            wait("the server to queue the run again", 60, lambda: run_of(ann, run)["state"] == "QUEUED")
            check(any(e["type"] == "INTERRUPTED" for e in events_of(ann, run)), "marked interrupted and queued again")
            agent = start_agent()
            finished = wait("the run to finish on a second attempt", 240,
                            lambda: run_of(ann, run) if run_of(ann, run)["finishedAt"] else None)
            check(finished["state"] == "PASSED" and finished["attempt"] == 2,
                  f"attempt {finished['attempt']} ended {finished['state']}")

        print("\nCtrl-C during a fault")
        run = queue(ann, environment, 1)
        runs.append(run)
        wait_for_fault(ann, run, "indexer")
        wait("the fault to show", 10, faults)
        os.killpg(agent.pid, signal.SIGINT)
        agent.wait(timeout=60)
        wait("the runner to remove its faults", 30, lambda: not faults())
        check(True, "the runner stopped and left no fault active")
        wait("the server to queue the run again", 60, lambda: run_of(ann, run)["state"] == "QUEUED")
        agent = start_agent()
        finished = wait("the run to finish", 240, lambda: run_of(ann, run) if run_of(ann, run)["finishedAt"] else None)
        check(finished["state"] == "PASSED", f"attempt {finished['attempt']} ended {finished['state']}")

        print("\ncancel during a fault")
        run = queue(ann, environment, 3)
        wait_for_fault(ann, run, "model")
        wait("the fault to show", 10, faults)
        status, _ = ann.call("POST", f"{ann.base}/runs/{run}/cancel", {})
        check(status == 204, "cancelled")
        wait("the runner to remove its faults", 90, lambda: not faults())
        check(True, "no fault active")
        after = queue(ann, environment, 2)
        finished = wait("the next run", 240, lambda: run_of(ann, after) if run_of(ann, after)["finishedAt"] else None)
        check(agent.poll() is None and finished["state"] == "PASSED", "the same runner went on to pass the next run")
        check(run_of(ann, run)["state"] == "CANCELLED", "the cancelled run stayed cancelled")

        print("\none workspace cannot read another's data")
        target = runs[0]
        ann_workspace = ann.base
        for path in ("/apps", "/runs", "/members", f"/runs/{target}", f"/runs/{target}/events",
                     f"/runs/{target}/stream"):
            status, _ = bob.call("GET", ann_workspace + path)
            check(status == 404, f"Bob gets {status} for Ann's {path.replace(target, '{run}')}")
        status, _ = bob.call("GET", f"{bob.base}/runs/{target}")
        check(status == 404, f"Bob gets {status} for Ann's run through his own workspace")
        check(bob.call("GET", bob.base + "/runs")[1] == [], "Bob's own list of runs is empty")
    finally:
        if agent.poll() is None:
            kill(agent)
        pid = HOME / "watchdog.pid"
        if pid.exists():
            try:
                os.kill(int(pid.read_text()), signal.SIGTERM)
            except ProcessLookupError:
                pass

    print()
    if failures:
        print(f"FAIL: {len(failures)} checks failed. Logs are in {HOME}")
        return 1
    print(f"PASS. Logs are in {HOME}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
