// The web app in a real browser, against the running platform and test stack, with a real runner.
// Run "../pod build" and "../pod server" first. Uses the installed Chrome. Screenshots go to POD_SHOTS.
import { spawn, spawnSync } from "node:child_process";
import { mkdtempSync, openSync, readFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join, resolve } from "node:path";
import { chromium } from "playwright-core";

const server = process.env.POD_SERVER ?? "http://127.0.0.1:47080";
const root = resolve(import.meta.dirname, "../..");
const home = mkdtempSync(join(tmpdir(), "pod-e2e-"));
const shots = process.env.POD_SHOTS ?? home;
const password = "correct horse battery";
const stamp = Date.now();
const failures = [];
const problems = [];

function check(holds, what) {
  console.log(`${holds ? "  ok    " : "  FAIL  "}${what}`);
  if (!holds) failures.push(what);
}

const browser = await chromium.launch({ channel: "chrome" });

async function open() {
  const page = await (await browser.newContext({ viewport: { width: 1200, height: 900 } })).newPage();
  page.setDefaultTimeout(30_000);
  page.on("pageerror", (error) => problems.push(error.message));
  page.on("console", (message) => {
    // A refused request is logged by the browser itself; the first visit is always signed out.
    if (message.type() === "error" && !message.text().startsWith("Failed to load resource")) {
      problems.push(message.text());
    }
  });
  await page.goto(server);
  return page;
}

async function signUp(page, email, workspace) {
  await page.getByRole("button", { name: "Create an account" }).click();
  await page.locator("input[name=email]").fill(email);
  await page.locator("input[name=password]").fill(password);
  await page.locator("input[name=workspace]").fill(workspace);
  await page.getByRole("button", { name: "Create account" }).click();
  await page.getByRole("heading", { name: "Overview" }).waitFor();
}

const shot = (page, name) => page.screenshot({ path: join(shots, `${name}.png`), fullPage: true });
let agent;

try {
  const auditor = await open();
  const auditorEmail = `auditor-${stamp}@example.test`;
  await signUp(auditor, auditorEmail, "Auditor's own");

  const page = await open();
  await signUp(page, `owner-${stamp}@example.test`, "Box office");
  await page.getByLabel("New app name").fill("Tickets");
  await page.getByRole("button", { name: "Add app" }).click();
  await page.getByLabel("New environment of Tickets").fill("staging");
  await page.getByRole("button", { name: "Add environment" }).click();
  await page.getByRole("link", { name: "staging" }).click();
  await page.getByLabel("Runner name").fill("laptop");
  await page.getByRole("button", { name: "Add runner" }).click();
  const command = await page.getByTestId("register-command").innerText();
  check(command.startsWith("./pod agent "), "adding a runner shows the command that registers it");
  await shot(page, "1-runner-token");

  const log = openSync(join(home, "agent.log"), "a");
  agent = spawn(join(root, "pod"), command.trim().split(/\s+/).slice(1), {
    env: { ...process.env, POD_HOME: home },
    stdio: ["ignore", log, log],
    detached: true,
  });
  await page.locator("td .online").waitFor({ timeout: 90_000 });
  check(true, "the runner shows as online");

  await page.locator("input[name=scenario][value='1']").check();
  await page.locator("select").selectOption("normal");
  await page.locator("input[name=users]").fill("100");
  await page.locator("input[name=deletes]").fill("20");
  await shot(page, "2-environment");
  await page.getByRole("button", { name: "Queue run" }).click();
  await page.getByRole("status").filter({ hasText: "Fault active" }).waitFor({ timeout: 120_000 });
  check(true, "the live screen says a fault is active, without a reload");
  await shot(page, "3-live");

  await page.getByRole("heading", { name: "Result" }).waitFor({ timeout: 180_000 });
  await page.getByRole("cell", { name: /^\d+\. / }).first().waitFor();
  check((await page.locator("h1 .state").innerText()).toLowerCase() === "broken", "a single delete is reported broken");
  check(!(await page.getByText("Fault active").isVisible()), "no fault is shown once the run has ended");
  await shot(page, "4-result");

  await page.getByRole("cell", { name: /^\d+\. / }).first().getByRole("link").click();
  await page.getByRole("heading", { name: "Suggested fix" }).waitFor();
  const record = await page.locator("tbody").innerText();
  check(!record.includes("@") && record.trim().length > 0, "the failure screen names a record, with no email address");
  await shot(page, "5-failure");

  // The stores still hold the run's users, so there is something for the assistant to look at.
  const map = spawnSync(join(root, "pod"), ["map", "--send"], {
    env: { ...process.env, POD_HOME: home },
    encoding: "utf8",
    timeout: 180_000,
  });
  check(map.status === 0 && map.stdout.includes("Sent the field names"), "pod map sends its suggestions");
  if (map.status !== 0) console.log(map.stderr.split("\n").slice(-10).join("\n"));
  await page.getByRole("link", { name: "Overview" }).click();
  await page.getByRole("link", { name: "staging" }).click();
  const email = page.locator("table.data-map tr").filter({ hasText: "postgres" }).filter({
    has: page.getByRole("cell", { name: "email", exact: true }),
  });
  await email.first().getByRole("button", { name: "Confirm" }).click();
  await email.first().getByRole("cell", { name: "confirmed" }).waitFor();
  check(true, "a suggested field can be confirmed");
  const mapped = await page.locator("table.data-map").innerText();
  check(!mapped.includes("@") && !/podm[0-9a-f]{20}/.test(mapped), "the data map names fields and shows no value");
  await shot(page, "6-data-map");

  // The newest run, from the environment page: a signed report, checked by someone with no account.
  await page.locator("table").last().getByRole("link").first().click();
  await page.getByRole("button", { name: "Make a signed report" }).click();
  await page.getByRole("heading", { name: "What was not covered" }).waitFor();
  const reported = await page.locator("main").innerText();
  check(reported.includes("Gone stays gone") || reported.includes("Complete means gone"), "the report lists what broke");
  await shot(page, "6-report");
  const download = page.waitForEvent("download");
  await page.getByRole("link", { name: "Download the signed report" }).click();
  const signed = readFileSync(await (await download).path(), "utf8");
  const stranger = await open();
  await stranger.goto(`${server}/#/verify`);
  await stranger.getByLabel("Or paste it").fill(signed);
  await stranger.getByRole("button", { name: "Check signature" }).click();
  await stranger.getByRole("status").filter({ hasText: /^Valid/ }).waitFor();
  check(true, "a downloaded report verifies without signing in");
  await stranger.getByLabel("Or paste it").fill(signed.replace("BROKEN", "PASSED"));
  await stranger.getByRole("button", { name: "Check signature" }).click();
  await stranger.getByRole("status").filter({ hasText: /^Not valid/ }).waitFor();
  check(true, "an altered report does not verify");

  await page.getByRole("link", { name: "Settings" }).click();
  await page.getByLabel("Webhook address").fill("http://169.254.169.254/");
  await page.getByRole("button", { name: "Add webhook" }).click();
  await page.getByRole("alert").filter({ hasText: "not allowed" }).waitFor();
  check(true, "a webhook to the machine's own metadata is refused");

  // A CI job, with the runner from above doing the work: the guarded design passes, a single delete does not.
  await page.getByLabel("Token name").fill("ci");
  await page.getByRole("button", { name: "Make token" }).click();
  const token = await page.getByTestId("ci-token").innerText();
  const ci = (mode) =>
    spawnSync("python3", [join(root, "ci/pod_ci.py"), "--scenarios", "1", "--mode", mode, "--users", "100",
      "--deletes", "20", "--timeout-minutes", "5"], {
      env: { ...process.env, POD_SERVER: server, POD_TOKEN: token },
      encoding: "utf8",
      timeout: 360_000,
    });
  for (const [mode, status] of [["guarded", 0], ["normal", 1]]) {
    const job = ci(mode);
    check(job.status === status, `the CI plugin exits ${status} for ${mode} mode (got ${job.status})`);
    if (job.status !== status) console.log(job.stdout + job.stderr);
  }
  await shot(page, "6-settings");

  await page.getByLabel("Member's email").fill(auditorEmail);
  await page.getByRole("combobox", { name: "Role" }).selectOption("AUDITOR");
  await page.getByRole("button", { name: "Add member" }).click();
  await page.getByRole("cell", { name: auditorEmail }).waitFor();
  await shot(page, "6-members");

  await auditor.reload();
  await auditor.getByLabel("Workspace").selectOption({ label: "Box office" });
  await auditor.getByRole("link", { name: "staging" }).waitFor();
  check((await auditor.getByRole("button", { name: /^Add / }).count()) === 0, "an auditor is offered nothing to add");
  await auditor.getByRole("link", { name: "staging" }).click();
  await auditor.getByRole("heading", { name: "Runs" }).waitFor();
  check((await auditor.getByRole("button", { name: "Queue run" }).count()) === 0, "an auditor cannot start a run");
  await auditor.locator("table.data-map").waitFor();
  check((await auditor.getByRole("button", { name: /^(Confirm|Reject)$/ }).count()) === 0,
    "an auditor reads the data map and cannot decide");

  await page.setViewportSize({ width: 390, height: 800 });
  await page.getByRole("link", { name: "Overview" }).click();
  await page.getByRole("link", { name: "staging" }).click();
  await page.locator("table.data-map").waitFor();
  const wide = await page.evaluate(() => document.documentElement.scrollWidth - window.innerWidth);
  check(wide <= 0, `the environment screen fits a phone (${wide}px too wide)`);
  await page.locator("table").last().getByRole("link").first().click();
  await page.getByRole("heading", { name: "Result" }).waitFor();
  const overflow = await page.evaluate(() => document.documentElement.scrollWidth - window.innerWidth);
  check(overflow <= 0, `the run screen fits a phone (${overflow}px too wide)`);
  await shot(page, "7-phone");
} catch (error) {
  failures.push(error.message);
  console.log(`  FAIL  ${error.message.split("\n").slice(0, 6).join("\n        ")}`);
  console.log(readFileSync(join(home, "agent.log"), "utf8").split("\n").slice(-15).join("\n"));
} finally {
  if (agent) process.kill(-agent.pid, "SIGTERM");
  try {
    process.kill(Number(readFileSync(join(home, "watchdog.pid"), "utf8")), "SIGTERM");
  } catch {
    // No watchdog was started, or it has already gone.
  }
  await browser.close();
}

check(problems.length === 0, `no errors in the browser console ${problems.join(" | ")}`);
console.log(failures.length ? `\nFAIL: ${failures.length} checks failed` : "\nPASS");
console.log(`Screenshots: ${shots}. Agent log: ${join(home, "agent.log")}`);
process.exitCode = failures.length ? 1 : 0;
