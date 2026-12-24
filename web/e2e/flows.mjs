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
  await page.getByRole("link", { name: "Overview" }).waitFor();
}

const shot = (page, name) => page.screenshot({ path: join(shots, `${name}.png`), fullPage: true });
const nav = (page, name) => page.getByRole("navigation").getByRole("link", { name }).click();
const heading = (page, name) => page.getByRole("heading", { name }).first().waitFor();
const title = (page) => page.locator("h1").innerText();
let agent;

try {
  const auditor = await open();
  const auditorEmail = `auditor-${stamp}@example.test`;
  await signUp(auditor, auditorEmail, "Auditor's own");

  const page = await open();
  await signUp(page, `owner-${stamp}@example.test`, "Box office");
  await heading(page, "Set up your first app");
  await nav(page, "App setup");
  await page.getByLabel("New app name").fill("Tickets");
  await page.getByRole("button", { name: "Add app" }).click();
  await page.getByLabel("New environment of Tickets").fill("staging");
  await page.getByRole("button", { name: "Add environment" }).click();
  await page.getByLabel("Runner name").fill("laptop");
  await page.getByRole("button", { name: "Add runner" }).click();
  const command = await page.getByTestId("register-command").innerText();
  check(command.startsWith("./pod agent "), "adding a runner shows the command that registers it");

  const log = openSync(join(home, "agent.log"), "a");
  agent = spawn(join(root, "pod"), command.trim().split(/\s+/).slice(1), {
    env: { ...process.env, POD_HOME: home, JAVA_TOOL_OPTIONS: "-Xmx384m", POD_STORES: process.env.POD_STORES ?? "core" },
    stdio: ["ignore", log, log],
    detached: true,
  });
  await page.locator(".runner-online").waitFor({ timeout: 90_000 });
  check(true, "the runner shows as online");

  await nav(page, "Scenarios");
  await heading(page, "Choose how to break the deletion");
  await page.locator("input[name=scenario][value='1']").check();
  await page.getByText("Users, seed and guards").click();
  await page.locator("input[name=users]").fill("100");
  await page.locator("input[name=deletes]").fill("20");
  await shot(page, "1-scenarios");
  await page.getByRole("button", { name: "Start run" }).click();
  await page.getByRole("status").filter({ hasText: "Fault active" }).waitFor({ timeout: 120_000 });
  check(true, "the live screen says a fault is active, without a reload");
  await shot(page, "2-live");

  await heading(page, "Result");
  await page.getByRole("link", { name: "See the cause" }).waitFor({ timeout: 180_000 });
  check((await title(page)) === "Deleted users came back", "a single delete is reported as users coming back");
  check(!(await page.getByText("Fault active").isVisible()), "no fault is shown once the run has ended");
  check((await page.locator(".track .seg-back").count()) > 0, "the timeline shows a store where data came back");
  check((await page.locator(".lane").count()) >= 4, "the timeline has a row for each store");
  await shot(page, "3-result");
  await page.getByLabel("Moment of the run").fill("0");
  check((await page.locator(".track .seg-back").count()) === 0, "scrubbing to the start hides what had not yet happened");

  await page.getByRole("link", { name: "See the cause" }).click();
  await heading(page, "Suggested fix");
  const record = await page.locator("table.evidence tbody").innerText();
  check(!record.includes("@") && record.includes("Found again"), "the failure screen names a record, with no email");
  check((await page.locator(".step").count()) >= 3, "the failure screen tells what happened in order");

  // The stores still hold the run's users, so there is something for the assistant to look at.
  const map = spawnSync(join(root, "pod"), ["map", "--send"], {
    env: { ...process.env, POD_HOME: home, JAVA_TOOL_OPTIONS: "-Xmx384m", POD_STORES: process.env.POD_STORES ?? "core" },
    encoding: "utf8",
    timeout: 180_000,
  });
  check(map.status === 0 && map.stdout.includes("Sent the field names"), "pod map sends its suggestions");
  if (map.status !== 0) console.log(map.stderr.split("\n").slice(-10).join("\n"));
  await nav(page, "App setup");
  const email = page.locator("table.data-map tr").filter({ has: page.getByText("users.email", { exact: true }) })
    .filter({ hasText: "PostgreSQL" });
  await email.first().getByRole("button", { name: "Personal data" }).click();
  await page.getByText(/^\d+ decided$/).click();
  await page.locator("table.decided tr").filter({ hasText: "Personal data" }).waitFor();
  check(true, "a suggested field can be confirmed");
  const mapped = (await page.locator("table.data-map").allInnerTexts()).join();
  check(!mapped.includes("@") && !/podm[0-9a-f]{20}/.test(mapped), "the data map names fields and shows no value");
  check((await page.getByRole("cell", { name: "Found test user" }).count()) >= 4, "each store says it was checked");
  await shot(page, "4-setup");

  await nav(page, "Live run");
  await page.getByRole("button", { name: "Make a signed report" }).click();
  await page.getByText("Signed by the StayGone server").waitFor();
  const reported = await page.locator(".paper").innerText();
  check(reported.includes("Gone stays gone") && reported.includes("not a legal certificate"),
    "the report lists what broke and what it is not");
  await page.getByRole("button", { name: "Verify signature" }).click();
  await page.getByRole("status").filter({ hasText: /^Valid/ }).waitFor();
  await shot(page, "5-report");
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
  await stranger.context().close();

  await nav(page, "Settings");
  await page.getByLabel("Webhook address").fill("http://169.254.169.254/");
  await page.getByRole("button", { name: "Add webhook" }).click();
  await page.getByRole("alert").filter({ hasText: "not allowed" }).waitFor();
  check(true, "a webhook to the machine's own metadata is refused");
  const offline = page.getByRole("checkbox", { name: /A runner goes offline/ });
  await offline.click();
  await page.getByRole("cell", { name: "Changed what to be alerted about" }).waitFor();
  check(await offline.isChecked(), "a kind of alert can be chosen");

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

  await page.getByRole("button", { name: "Invite someone" }).click();
  await page.getByLabel("Member's email").fill(auditorEmail);
  await page.getByRole("combobox", { name: "Role" }).selectOption("AUDITOR");
  await page.getByRole("button", { name: "Add member" }).click();
  await page.locator("table.people").getByRole("cell", { name: auditorEmail }).waitFor();
  await page.reload();
  await page.locator("table.activity tbody tr").first().waitFor();
  await shot(page, "6-settings");

  await nav(page, "Overview");
  await page.getByRole("heading", { name: /^Deleted users came back in 1 of 1 app$/ }).waitFor();
  await page.locator(".lane").first().waitFor();
  check(true, "the overview leads with the run where users came back");
  await shot(page, "7-overview");

  await nav(page, "Failures");
  await heading(page, "Does the fix hold?");
  await page.getByRole("button", { name: "Guarded" }).click();
  const held = await page.locator(".count").innerText();
  check(/^0\s+of 1 run brought data back$/.test(held.trim()), `the guarded runs are counted apart (${held.trim()})`);
  await page.getByRole("button", { name: "Normal" }).click();
  await shot(page, "8-failures");

  await nav(page, "Watch");
  await heading(page, "No erased users are being watched");
  await shot(page, "9-watch");

  await auditor.reload();
  await auditor.getByLabel("Workspace").selectOption({ label: "Box office" });
  await nav(auditor, "App setup");
  await heading(auditor, "Tickets setup");
  await auditor.locator("table.decided").waitFor({ state: "attached" });
  check((await auditor.getByRole("button", { name: /^(Add |Personal data|Not personal)/ }).count()) === 0,
    "an auditor is offered nothing to add or decide");
  await nav(auditor, "Scenarios");
  await auditor.locator("input[name=scenario]").first().waitFor();
  check((await auditor.getByRole("button", { name: "Start run" }).count()) === 0, "an auditor cannot start a run");

  await page.setViewportSize({ width: 390, height: 800 });
  for (const name of ["Overview", "App setup", "Scenarios", "Live run", "Failures", "Watch", "Reports", "Settings"]) {
    await nav(page, name);
    await page.locator("h1").waitFor();
    await page.waitForTimeout(1200);
    const wide = await page.evaluate(() => document.documentElement.scrollWidth - window.innerWidth);
    check(wide <= 0, `${name} fits a phone (${wide}px too wide)`);
    await shot(page, `10-phone-${name.replace(" ", "-").toLowerCase()}`);
  }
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
