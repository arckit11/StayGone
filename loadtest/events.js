// The plan's load: 50 runs at once, each sending 100 events a second, signed the way a runner signs them.
// Run it with ./run.sh, which also counts what the database ended up holding.
import { check, fail, sleep } from "k6";
import encoding from "k6/encoding";
import { sha256 } from "k6/crypto";
import exec from "k6/execution";
import http from "k6/http";
import { Counter, Trend } from "k6/metrics";

const server = __ENV.POD_SERVER || "http://127.0.0.1:47080";
const runs = Number(__ENV.RUNS || 50);
const rate = Number(__ENV.EVENTS_PER_SECOND || 100);
const seconds = Number(__ENV.SECONDS || 60);
const batches = 2; // a second, for each run
const size = rate / batches;

const accepted = new Counter("events_accepted");
const batchTime = new Trend("event_batch_ms", true);

export const options = {
  scenarios: {
    runners: { executor: "per-vu-iterations", vus: runs, iterations: seconds * batches, maxDuration: `${seconds * 3}s` },
  },
  thresholds: {
    http_req_failed: ["rate<0.001"],
    checks: ["rate==1"],
    event_batch_ms: ["p(95)<500"],
    events_accepted: [`count==${runs * seconds * rate}`],
  },
};

const json = (body) => JSON.stringify(body);

/** One account, whose session every virtual runner borrows to set itself up. */
export function setup() {
  http.get(`${server}/api/session`);
  let csrf = http.cookieJar().cookiesForURL(server)["XSRF-TOKEN"][0];
  const headers = () => ({ "Content-Type": "application/json", "X-XSRF-TOKEN": csrf });
  const signup = http.post(`${server}/api/signup`,
    json({ email: `load-${Date.now()}@example.test`, password: "load-test-password", workspace: "Load test" }),
    { headers: headers() });
  if (signup.status !== 201) fail(`signup answered ${signup.status}: ${signup.body}`);
  http.get(`${server}/api/session`); // signing in replaces the token
  const cookies = http.cookieJar().cookiesForURL(server);
  csrf = cookies["XSRF-TOKEN"][0];
  const workspace = http.get(`${server}/api/me`).json("workspaces.0.id");
  const app = http.post(`${server}/api/workspaces/${workspace}/apps`, json({ name: "load" }), { headers: headers() });
  return { session: cookies.JSESSIONID[0], csrf, workspace, app: app.json("id") };
}

async function signed(runner, path, body) {
  const text = json(body);
  const time = String(Date.now());
  const what = `POST\n${path}\n${time}\n${sha256(text, "base64")}`;
  const bytes = new Uint8Array(what.length);
  for (let i = 0; i < what.length; i++) bytes[i] = what.charCodeAt(i);
  const signature = await crypto.subtle.sign({ name: "Ed25519" }, runner.key, bytes.buffer);
  return http.post(`${server}${path}`, text, {
    headers: {
      "Content-Type": "application/json",
      "X-Pod-Runner": runner.id,
      "X-Pod-Time": time,
      "X-Pod-Signature": encoding.b64encode(signature),
    },
    // Each run sends its own cookies only when it sets up.
    jar: new http.CookieJar(),
    tags: { name: path.replace(/[0-9a-f-]{36}/, "{run}") },
  });
}

/** An environment of its own, a runner for it, and one run claimed: what a real agent holds while it works. */
async function start(data) {
  const jar = http.cookieJar();
  jar.set(server, "JSESSIONID", data.session);
  jar.set(server, "XSRF-TOKEN", data.csrf);
  const headers = { "Content-Type": "application/json", "X-XSRF-TOKEN": data.csrf };
  const base = `${server}/api/workspaces/${data.workspace}`;
  const n = exec.vu.idInTest;
  const environment = http.post(`${base}/apps/${data.app}/environments`,
    json({ name: `load-${n}`, kind: "test" }), { headers }).json("id");
  const token = http.post(`${base}/environments/${environment}/runners`, json({ name: `load-${n}` }), { headers })
    .json("registrationToken");
  const keys = await crypto.subtle.generateKey({ name: "Ed25519" }, true, ["sign", "verify"]);
  const publicKey = encoding.b64encode(await crypto.subtle.exportKey("spki", keys.publicKey));
  const registered = http.post(`${server}/api/runner/register`, json({ token, publicKey }),
    { headers: { "Content-Type": "application/json" }, jar: new http.CookieJar() });
  const runner = { id: registered.json("runnerId"), key: keys.privateKey, seq: 0 };
  const queued = http.post(`${base}/runs`, json({ environmentId: environment, scenario: 1, mode: "normal" }),
    { headers });
  const claimed = await signed(runner, "/api/runner/claim", { stores: ["postgres"] });
  if (queued.status !== 201 || claimed.status !== 200) {
    fail(`could not start a run: queue ${queued.status}, claim ${claimed.status} ${claimed.body}`);
  }
  const job = JSON.parse(claimed.json("job"));
  runner.run = job.runId;
  runner.lease = job.leaseToken;
  return runner;
}

let mine;

export default async function (data) {
  const began = Date.now();
  mine = mine || (await start(data));
  const events = [];
  for (let i = 0; i < size; i++) {
    events.push({
      seq: ++mine.seq, type: "PHASE", store: null, message: `load event ${mine.seq}`,
      data: { found: { postgres: 1, qdrant: 0 } }, at: new Date().toISOString(),
    });
  }
  const sent = await signed(mine, `/api/runner/runs/${mine.run}/events`, { leaseToken: mine.lease, events });
  batchTime.add(sent.timings.duration);
  if (check(sent, { "batch accepted": (r) => r.status === 200 })) accepted.add(size);

  if (exec.vu.iterationInScenario === seconds * batches - 1) {
    const done = await signed(mine, `/api/runner/runs/${mine.run}/result`,
      { leaseToken: mine.lease, state: "PASSED", findings: [], summary: {} });
    check(done, { "result accepted": (r) => r.status === 200 });
  }
  // Keep the pace: a slow answer is not made up for by sending faster later.
  sleep(Math.max(0, 1 / batches - (Date.now() - began) / 1000));
}
