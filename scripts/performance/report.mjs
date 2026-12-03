import { createHash } from "node:crypto";
import { mkdirSync, readFileSync, writeFileSync } from "node:fs";
import { join } from "node:path";

const [input, destination, ...additionalRuns] = process.argv.slice(2);
if (!input || !destination) {
  throw new Error("Usage: node scripts/performance/report.mjs <completed run> <output directory> [additional runs of the same arm...]");
}
function loadRun(directory) {
  const read = (file) => readFileSync(join(directory, file));
  const completion = JSON.parse(read("completion.json"));
  for (const file of ["environment.json", "results.json", "requests.jsonl", "plans.json"]) {
    if (createHash("sha256").update(read(file)).digest("hex") !== completion.checksums[file]) throw new Error("Checksum mismatch: " + file);
  }
  const results = JSON.parse(read("results.json"));
  if (!completion.completed || completion.trials !== results.length) throw new Error("Incomplete results");
  if (JSON.parse(read("cleanup.json")).cleanup.length) throw new Error("Isolation cleanup must succeed first");
  return { completion, results, environment: JSON.parse(read("environment.json")), plans: JSON.parse(read("plans.json")) };
}
const runs = [input, ...additionalRuns].map(loadRun);
const { environment, plans } = runs[0];
function experiment(run) {
  const e = run.environment;
  return JSON.stringify([e.commit, e.appTree, e.seed, e.mode, e.date, e.backend, e.postgres, e.host, e.engine.Version,
    run.results.map(r => [r.name, r.users, r.repeat, r.requests])]);
}
if (new Set(runs.map(run => run.completion.checksums["requests.jsonl"])).size !== runs.length
  || runs.some(run => experiment(run) !== experiment(runs[0]))) throw new Error("Duplicate or incompatible runs");
const results = runs.flatMap(run => run.results);
for (const run of results) {
  const conflictWinners = environment.mode === "quick" ? 2 : 7;
  const expectedLogical = {
    personal: 117, team: 117, mixed: 25, "mixed-write-control": 25, "same-asset": conflictWinners,
    "mixed-conflict": conflictWinners, distinct: run.users * conflictWinners,
  }[run.name] ?? 0;
  if (!run.valid || run.groups.unexpected.samples || run.logical !== expectedLogical
      || (run.name === "distinct" && run.groups.replay.samples !== run.users)) {
    throw new Error(`Outcome differs from fixture plan: ${run.name}/${run.users}/${run.repeat}`);
  }
}
const groups = new Map();
for (const run of results) {
  const key = run.name + ":" + run.users;
  if (!groups.has(key)) groups.set(key, []);
  groups.get(key).push(run);
}
const rounded = (n) => Number(n.toFixed(3));
const stats = (values) => {
  const valuesInOrder = values.filter(Number.isFinite).sort((a, b) => a - b);
  return valuesInOrder.length ? { min: rounded(valuesInOrder[0]), median: rounded(
    (valuesInOrder[Math.floor(valuesInOrder.length / 2)] + valuesInOrder[Math.floor((valuesInOrder.length - 1) / 2)]) / 2),
    max: rounded(valuesInOrder.at(-1)) } : null;
};
const category = (runs, kind) => {
  const records = runs.map((r) => r.groups[kind]);
  return {
    samples: records.reduce((sum, g) => sum + g.samples, 0),
    ...Object.fromEntries(["mean", "p50", "p95", "p99", "rps", "meanBytes"].map((key) => [key, stats(records.map((g) => g[key]))])),
  };
};
const classifySql = (query) => {
  if (/FROM directory_mutation_guard/i.test(query)) return "directory_guard";
  if (/INSERT INTO booking_days/i.test(query)) return "booking_day_insert_attempt";
  if (/FROM booking_days.*FOR UPDATE/is.test(query)) return "booking_day_row_lock";
  if (/EXISTS.*FROM booking_days/is.test(query)) return "booking_day_prepared";
  if (/FROM booking_days WHERE reservation_date BETWEEN/i.test(query)) return "booking_day_status_range";
  if (/FROM reservations WHERE reservation_date BETWEEN/i.test(query)) return "reservation_range";
  if (/FROM teams WHERE id = \$\d+ FOR (?:NO KEY )?UPDATE/i.test(query)) return "team_row_lock";
  if (/FROM teams WHERE id = \$/i.test(query)) return "team_by_id";
  if (/SELECT id, name, status = (?:'ACTIVE'|\$\d+) AS active FROM teams WHERE id IN \(/i.test(query)) return "schedule_team_metadata";
  if (/FROM users WHERE id = \$\d+$/i.test(query)) return "member_by_id";
  if (/FROM team_memberships m.*WHERE .*r\.user_id/is.test(query)) return "membership_by_user";
  if (/^BEGIN$/i.test(query)) return "transaction_begin";
  if (/FROM assets ORDER BY id FOR SHARE/i.test(query)) return "instrument_share";
  if (/FROM assets.*FOR (?:NO KEY )?UPDATE/is.test(query)) return "instrument_row_lock";
  return null;
};
const selectedSql = (runs) => {
  const labels = new Set(runs.flatMap(r => r.statements.map(s => classifySql(s.query))).filter(Boolean));
  const guardModes = { directory_share: /FROM directory_mutation_guard.*FOR SHARE/is,
    directory_exclusive: /FROM directory_mutation_guard.*FOR UPDATE/is };
  for (const mode of Object.keys(guardModes)) labels.add(mode);
  labels.add("team_by_id");
  labels.add("schedule_team_metadata");
  return Object.fromEntries([...labels].sort().map((label) => {
    const matching = run => run.statements.filter(s => guardModes[label]?.test(s.query) || classifySql(s.query) === label);
    return [label, {
      callsPerRequest: stats(runs.map((r) => matching(r).reduce((sum, s) => sum + s.calls, 0) / r.requests)),
      msPerRequest: stats(runs.map((r) => matching(r).reduce((sum, s) => sum + s.exec_ms, 0) / r.requests)),
    }];
  }));
};
const summary = [...groups.values()].map((runs) => ({
  scenario: runs[0].name, users: runs[0].users, repeats: runs.length,
  requests: runs.reduce((sum, r) => sum + r.requests, 0),
  logical: runs.reduce((sum, r) => sum + r.logical, 0),
  httpSuccess: runs.reduce((sum, r) => sum + r.httpSuccess, 0),
  validRuns: runs.filter((r) => r.valid).length,
  totalRps: stats(runs.map((r) => r.rps)),
  logicalReservationsPerSecond: stats(runs.map(r => r.logical * 1000 / r.elapsedMs)),
  sqlPerRequest: stats(runs.map((r) => r.sqlCalls / r.requests)),
  backendCpuCores: stats(runs.map((r) => (r.resources.current[0].cpuMicroseconds - r.resources.previous[0].cpuMicroseconds) / (r.elapsedMs * 1000))),
  postgresCpuCores: stats(runs.map((r) => (r.resources.current[1].cpuMicroseconds - r.resources.previous[1].cpuMicroseconds) / (r.elapsedMs * 1000))),
  backendMemoryMiB: stats(runs.flatMap((r) => [r.resources.previous[0].memoryBytes, r.resources.current[0].memoryBytes]).map((b) => b / 1048576)),
  postgresMemoryMiB: stats(runs.flatMap((r) => [r.resources.previous[1].memoryBytes, r.resources.current[1].memoryBytes]).map((b) => b / 1048576)),
  generatorCores: stats(runs.map((r) => (r.resources.generator.user + r.resources.generator.system) / (r.elapsedMs * 1000))),
  loopP95Ms: stats(runs.map((r) => r.resources.loopP95Ms)),
  poolSamples: runs.reduce((sum, r) => sum + r.resources.pool.length, 0),
  maxPoolActive: stats(runs.map((r) => Math.max(-1, ...r.resources.pool.map((s) => s[1]))).filter((n) => n >= 0)),
  maxPoolWaiting: stats(runs.map((r) => Math.max(-1, ...r.resources.pool.map((s) => s[2]))).filter((n) => n >= 0)),
  postgresSamples: runs.reduce((sum, r) => sum + r.resources.activity.length, 0),
  maxPostgresActive: stats(runs.map((r) => Math.max(-1, ...r.resources.activity.map((s) => s[1]))).filter((n) => n >= 0)),
  maxLockWaiters: stats(runs.map((r) => Math.max(-1, ...r.resources.activity.map((s) => s[2]))).filter((n) => n >= 0)),
  waitEvents: [...new Set(runs.flatMap((r) => r.resources.activity.flatMap((s) => Object.keys(s[3]))))].sort(),
  observerErrors: Math.max(...runs.map(r => r.resources.activityErrors.length)),
  selectedSql: selectedSql(runs),
  gcCountObserved: stats(runs.filter((r) => r.resources.pool.length >= 2)
    .map((r) => r.resources.pool.at(-1)[4] - r.resources.pool[0][4])),
  gcMsObserved: stats(runs.filter((r) => r.resources.pool.length >= 2)
    .map((r) => r.resources.pool.at(-1)[5] - r.resources.pool[0][5])),
  maxHeapMiB: stats(runs.filter((r) => r.resources.pool.length >= 1)
    .map((r) => Math.max(...r.resources.pool.map((s) => s[3])) / 1048576)),
  ...Object.fromEntries(["read", "personal", "team", "replay", "conflict", "unexpected"].map((kind) => [kind, category(runs, kind)])),
}));
const engine = { Version: environment.engine.Version, Os: environment.engine.Os, Arch: environment.engine.Arch,
  KernelVersion: environment.engine.KernelVersion };
const completion = runs.length === 1 ? runs[0].completion : {
  completed: true, trials: results.length, runs: runs.map(run => run.completion),
};
mkdirSync(destination, { recursive: true });
writeFileSync(join(destination, "performance-results.json"), JSON.stringify(
  { environment: { ...environment, engine }, completion, plans, summary }, null, 2) + "\n");
if (["controls", "opening"].includes(environment.mode)) process.exit(0);

const palette = { read1: ["#166534", "1 day"], read7: ["#1d4ed8", "7 days"], read31: ["#a12b4b", "31 days"] };
function graph(index, name, yName, value) {
  const readRuns = summary.filter((s) => Object.hasOwn(palette, s.scenario));
  const top = 1.1 * Math.max(...readRuns.map(value), 1);
  const left = 78 + 476 * index;
  const width = 350;
  const axis = 257;
  const high = 168;
  const xs = [1, 5, 10, 30];
  const x = (n) => left + xs.indexOf(n) * width / 3;
  const y = (n) => axis - (n / top) * high;
  let output = `<text x="${left}" y="57" class="subtitle">${name}</text>`;
  output += `<text x="${left}" y="78">${yName}</text>`;
  for (let j = 0; j <= 4; j++) {
    const tick = j * top / 4;
    output += `<path d="M ${left} ${y(tick)} h ${width}" stroke="#d1d5db"/>`;
    output += `<text x="${left-10}" y="${y(tick)+4}" text-anchor="end">${Math.round(tick)}</text>`;
  }
  for (const n of xs) output += `<text x="${x(n)}" y="281" text-anchor="middle">${n}</text>`;
  for (const [name, [color]] of Object.entries(palette)) {
    const series = readRuns.filter((s) => s.scenario === name);
    output += `<polyline fill="none" stroke="${color}" stroke-width="2.5" points="${series.map((s) => x(s.users)+","+y(value(s))).join(" ")}"/>`;
    for (const point of series) output += `<circle cx="${x(point.users)}" cy="${y(value(point))}" r="4" fill="${color}"/>`;
  }
  output += `<text x="${left+width/2}" y="308" text-anchor="middle">Concurrent users</text>`;
  return output;
}
const svg = `<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 980 366" role="img" aria-labelledby="title">
<title id="title">Schedule request latency and throughput on a synthetic local stack</title>
<style>text{font:13px sans-serif;fill:#243043}.subtitle{font-size:16px;font-weight:600}</style>
<rect width="980" height="366" fill="#f8fafc"/>
<text x="26" y="28" class="subtitle">Schedule API · median of repeated test runs</text>
${graph(0, "p95 response latency", "Milliseconds", (run) => run.read.p95?.median ?? 0)}
${graph(1, "Throughput", "Requests / second", (run) => run.totalRps.median)}
${Object.values(palette).map(([color, name], i) => `<circle cx="${358 + i*92}" cy="337" r="5" fill="${color}"/><text x="${369+i*92}" y="342">${name}</text>`).join("")}
</svg>\n`;
writeFileSync(join(destination, "performance-schedule.svg"), svg);
