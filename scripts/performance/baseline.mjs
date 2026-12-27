import { execFile, execFileSync, spawn } from "node:child_process";
import { createHash, randomBytes, randomUUID } from "node:crypto";
import { Agent, request as httpRequest } from "node:http";
import { cpus, platform, release, totalmem } from "node:os";
import { performance, monitorEventLoopDelay } from "node:perf_hooks";
import { appendFileSync, mkdirSync, readFileSync, writeFileSync } from "node:fs";
import { fileURLToPath } from "node:url";
import { join, resolve } from "node:path";
import { setTimeout as pause } from "node:timers/promises";

const root = fileURLToPath(new URL("../../", import.meta.url));
const script = fileURLToPath(new URL("./", import.meta.url));
const pgImage = "postgres:17.11-bookworm@sha256:3645570cccdfa447589da9f57dd740faa29b30938e861289a5574b6ca6b03826";
const base = "bd1574b6d3b0b84f9b5368409bfc33db0f53ad89";
const database = "performance_baseline";
const seed = 52001;
const seedSql = readFileSync(join(script, "fixture.sql"), "utf8");
const verifySql = readFileSync(join(script, "verify.sql"), "utf8");
const scenarioNames = ["read1", "read7", "read31", "personal", "team", "same-asset", "mixed-conflict", "distinct", "mixed"];
const changingTables = new Map([
  ["notifications", "id"], ["notification_jobs", "id"], ["idempotency_requests", "id"],
  ["quota_entries", "id"], ["reservation_assets", "id"], ["reservations", "id"], ["reservation_operations", "id"],
]);
const instruments = ["VOCAL", "KEYBOARD", "ELECTRIC_GUITAR", "BASS", "DRUMS"];
const sha256 = (s) => createHash("sha256").update(s).digest("hex");
const dayAfter = (date, offset) => new Date(Date.parse(date) + offset * 86_400_000).toISOString().slice(0, 10);

function run(program, args, options = {}) {
  try {
    return execFileSync(program, args, { cwd: root, encoding: "utf8", stdio: ["pipe", "pipe", "pipe"],
      timeout: 180_000, maxBuffer: 16 * 1024 * 1024, ...options }).trim();
  } catch (error) {
    throw new Error(`${program} ${args[0]} failed (${error.status ?? error.code})`);
  }
}

function makeClient(port) {
  const agent = new Agent({ keepAlive: true, maxSockets: 1 });
  let cookie;
  let csrf;
  return {
    call(method, path, data, key) {
      if (!path.startsWith("/api/v1/") || /[\r\n]/.test(path)) throw new Error("Unexpected API path");
      const body = data === undefined ? undefined : JSON.stringify(data);
      const start = performance.now();
      return new Promise((done) => {
        const headers = { Accept: "application/json", "Accept-Encoding": "identity" };
        if (cookie) headers.Cookie = cookie;
        if (csrf && method !== "GET") headers[csrf.headerName] = csrf.token;
        if (key) headers["Idempotency-Key"] = key;
        if (body) Object.assign(headers, { "Content-Type": "application/json", "Content-Length": Buffer.byteLength(body) });
        const failed = (error) => done({ status: 0, code: error.code ?? "TRANSPORT", ms: performance.now() - start, bytes: 0 });
        const req = httpRequest({ host: "127.0.0.1", port, method, path, agent, headers,
          signal: AbortSignal.timeout(12_000) }, (res) => {
          const chunks = [];
          res.on("error", failed);
          res.on("data", (part) => chunks.push(part));
          res.on("end", () => {
            const b = Buffer.concat(chunks);
            const elapsed = performance.now() - start;
            const next = res.headers["set-cookie"]?.find((value) => value.startsWith("SESSION="));
            if (next) cookie = next.split(";", 1)[0];
            let json;
            try { json = JSON.parse(b); } catch { /* Response status and size are still recorded. */ }
            done({ status: res.statusCode, code: json?.error?.code, ms: elapsed, bytes: b.length, data: json?.data });
          });
        });
        req.on("error", failed);
        req.end(body);
      });
    },
    async login(loginId, password) {
      csrf = requireStatus(await this.call("GET", "/api/v1/auth/csrf"), 200, "CSRF before login");
      const member = requireStatus(await this.call("POST", "/api/v1/auth/login", { loginId, password }), 200, "login");
      csrf = requireStatus(await this.call("GET", "/api/v1/auth/csrf"), 200, "CSRF after login");
      return member;
    },
    close: () => agent.destroy(),
  };
}

function requireStatus(result, status, action) {
  if (result.status !== status) throw new Error(`${action}: HTTP ${result.status} ${result.code ?? ""}`);
  return result.data;
}

function payload(date, blockCode, teamId, instrument = "VOCAL") {
  return teamId ? { subjectType: "TEAM", teamId, date, blockCode }
    : { subjectType: "PERSONAL", date, blockCode, instrumentCodes: [instrument] };
}

async function calendar(client, date, days) {
  return client.call("GET", `/api/v1/schedule?from=${date}&to=${dayAfter(date, days - 1)}`);
}

export function requireFixtureVersion(version) {
  if (version !== "14") throw new Error("Expected Flyway V14");
}

export async function seedBookings(clients, admin, teams, dates, blocks) {
  for (let d = 1; d < 31; d++) {
    const account = 30 + (seed + d * 7) % (clients.length - 30);
    const team = teams[account % 10];
    const day = dates[d];
    for (const body of [payload(day, blocks[0], null, instruments[(seed + d) % instruments.length]),
      payload(day, blocks[1], team), payload(day, blocks[2], null, "KEYBOARD")]) {
      const booked = requireStatus(await clients[account].call("POST", "/api/v1/reservations", body, randomUUID()), 201, "seed booking");
      if (body.blockCode === blocks[2] && d % 5 === 0) {
        const canceled = requireStatus(await clients[account].call("POST", `/api/v1/reservations/${booked.id}/cancel`,
          { expectedVersion: Number(booked.version) }, randomUUID()), 200, "seed cancel");
        if (canceled.status !== "CANCELED") throw new Error("Expected canceled seed reservation");
      } else if (body.blockCode === blocks[2] && d % 5 === 1) {
        requireStatus(await clients[account].call("PATCH", `/api/v1/reservations/${booked.id}`,
          { expectedVersion: Number(booked.version), date: day, blockCode: blocks[3], instrumentCodes: ["KEYBOARD"] }, randomUUID()),
        200, "seed change");
      }
    }
  }
  const effectiveDate = dates[7];
  const weekday = new Date(effectiveDate).getUTCDay() || 7;
  requireStatus(await admin.call("POST", "/api/v1/recurring-assignments",
    { teamId: teams[0], weekday, blockCode: blocks.at(-1), effectiveDate }, randomUUID()), 201, "fixed rehearsal");
  requireStatus(await admin.call("POST", "/api/v1/instrument-faults",
    { instrumentCode: "ACOUSTIC_GUITAR", description: "Synthetic fault", expectedAssetVersion: 0 }, randomUUID()), 201, "seed fault");
}

function trialPlan(name, users, dates, blocks, teams, quick) {
  if (name === "opening") {
    return Array.from({ length: users }, () => [{ read: true, date: dates[30], days: 1, requireOpen: true }]);
  }
  const day = dates[15];
  const writeSlots = blocks.slice(4, -1);
  const reads = Number(name.slice(4));
  if (name.startsWith("read")) {
    return Array.from({ length: users }, () => Array.from({ length: quick ? 3 : 80 }, () => ({ read: true, date: dates[0], days: reads })));
  }
  if (["same-asset", "mixed-conflict", "distinct"].includes(name)) {
    return Array.from({ length: users }, (_, i) => {
      const operations = Array.from({ length: quick ? 2 : 7 }, (_, round) => ({
        body: payload(dates[15 + round], writeSlots[name === "distinct" ? i : 0],
          name === "mixed-conflict" && i === 0 ? teams[0] : null),
        mayConflict: name !== "distinct",
      }));
      if (name === "distinct") {
        operations[0].key = randomUUID();
        operations.splice(1, 0, { ...operations[0], replay: true });
      }
      return operations;
    });
  }
  const count = name === "mixed" ? 30 : 117;
  const cleanSlots = [...writeSlots.slice(0, 10), ...blocks.slice(-4, -1)];
  return Array.from({ length: users }, (_, i) => {
    const operations = [];
    for (let n = i; n < count; n += users) {
      const date = name === "mixed" ? day : dates[15 + Math.floor(n / cleanSlots.length)];
      const block = cleanSlots[n % cleanSlots.length];
      const team = name === "team" || (name === "mixed" && n % 3 === 0);
      const body = name === "mixed"
        ? payload(date, writeSlots[n % 15], team ? teams[n % 10] : null, n < 15 ? "VOCAL" : "KEYBOARD")
        : payload(date, block, team ? teams[n % 10] : null);
      const write = { body, mayConflict: name === "mixed", account: n % 30 };
      if (name === "mixed") {
        const cycle = Array.from({ length: 4 }, () => ({ read: true, date: day, days: 1 }));
        cycle.splice(n % 5, 0, write);
        operations.push(...cycle);
      } else {
        operations.push(write);
      }
    }
    return operations;
  });
}

function summarize(samples) {
  const sizes = samples.map((r) => r.bytes);
  const times = samples.map((r) => r.ms).sort((a, b) => a - b);
  const quantile = (p) => times[Math.ceil(times.length * p) - 1] ?? null;
  const mean = (values) => values.length ? values.reduce((a, b) => a + b, 0) / values.length : null;
  return { samples: times.length, mean: mean(times), p50: quantile(0.5), p95: quantile(0.95),
    p99: quantile(0.99), meanBytes: mean(sizes) };
}

const categorize = (record, op) => {
  if (op.requireOpen && (record.data?.days?.length !== 1 || record.data.days[0].date !== op.date
    || record.data.days[0].openingStatus !== "OPEN")) return "unexpected";
  if (record.status === (op.read ? 200 : 201) && record.data) {
    return op.read ? "read" : op.replay ? "replay" : op.body.teamId ? "team" : "personal";
  }
  if (op.mayConflict && record.status === 409 && record.code === "RESERVATION_CONFLICT") return "conflict";
  return "unexpected";
};

async function executePlan(lanes, clients) {
  const samples = [];
  await Promise.all(lanes.map(async (operations, index) => {
    for (const op of operations) {
      const client = clients[op.account ?? index];
      const record = op.read ? await calendar(client, op.date, op.days)
        : await client.call("POST", "/api/v1/reservations", op.body, op.key ?? randomUUID());
      samples.push({ status: record.status, code: record.code, ms: record.ms, bytes: record.bytes,
        kind: categorize(record, op), responseId: !op.read && record.status === 201 ? record.data?.id : undefined });
    }
  }));
  return samples;
}

export { dayAfter, trialPlan, summarize, categorize };
function resetSql(boundary) {
  let sql = "BEGIN;\n";
  for (const [table, column] of changingTables) {
    sql += `DELETE FROM ${table} WHERE ${column} > ${boundary[table]};\n`;
    sql += `SELECT setval(pg_get_serial_sequence('${table}', '${column}'), greatest(1,${boundary[table]}), ${boundary[table] > 0});\n`;
  }
  return sql + "COMMIT;";
}

const activitySql = `SELECT json_build_array(
  (extract(epoch FROM clock_timestamp()) * 1000)::bigint,
  count(*) FILTER (WHERE state='active'),
  count(*) FILTER (WHERE wait_event_type='Lock'),
  coalesce(json_object_agg(wait_event, n) FILTER (WHERE wait_event IS NOT NULL), '{}'::json))
FROM (
  SELECT a.*,count(*) OVER (PARTITION BY wait_event) AS n
  FROM pg_stat_activity a WHERE datname=current_database() AND usename='benchapp'
) events;`;

function sampleActivity(dockerArgs, db) {
  const samples = [];
  const errors = [];
  const child = spawn("docker", [...dockerArgs, "exec", "-i", db, "psql", "-X", "-qAt", "-U", "postgres", "-d", database],
    { stdio: ["pipe", "pipe", "pipe"] });
  let buffer = "";
  child.stdout.setEncoding("utf8").on("data", (part) => {
    buffer += part;
    let end;
    while ((end = buffer.indexOf("\n")) >= 0) {
      const line = buffer.slice(0, end).trim();
      buffer = buffer.slice(end + 1);
      if (line.startsWith("[")) samples.push(JSON.parse(line));
    }
  });
  child.stderr.on("data", () => errors.push("pg_stat_activity observer stderr"));
  child.on("error", () => errors.push("pg_stat_activity observer failed to start"));
  child.stdin.on("error", () => errors.push("pg_stat_activity observer pipe failed"));
  child.stdin.end(activitySql.replace(/;$/, "") + "\n\\watch 0.2\n");
  return { samples, errors, close: () => child.kill() };
}

const sqlStats = `SELECT coalesce(json_agg(row_to_json(q)), '[]') FROM (
  SELECT queryid::text, calls::int, rows::int, round(total_exec_time::numeric,3) AS exec_ms,
    shared_blks_hit::int, shared_blks_read::int, left(query,500) AS query
  FROM pg_stat_statements WHERE userid=(SELECT oid FROM pg_roles WHERE rolname='benchapp')
    AND dbid=(SELECT oid FROM pg_database WHERE datname=current_database())
  ORDER BY total_exec_time DESC
) q;`;

function counters(docker, ids) {
  return ids.map((id) => {
    const cpu = docker(["exec", id, "cat", "/sys/fs/cgroup/cpu.stat"]).match(/(?:^|\n)usage_usec (\d+)/);
    return { cpuMicroseconds: Number(cpu?.[1]),
      memoryBytes: Number(docker(["exec", id, "cat", "/sys/fs/cgroup/memory.current"])) };
  });
}

function makeAgent(out) {
  const classes = join(out, "classes");
  mkdirSync(classes);
  const manifest = join(out, "probe-manifest.txt");
  const jar = join(out, "pool-probe.jar");
  writeFileSync(manifest, "Premain-Class: PoolProbe\n");
  run("javac", ["--release", "21", "-d", classes, join(script, "PoolProbe.java")]);
  run("jar", ["--create", "--file", jar, "--manifest", manifest, "-C", classes, "."]);
  return jar;
}

async function runMain(args) {
  if (args.length > 1 || (args.length === 1 && !["--quick", "--pilot", "--build", "--controls", "--opening"].includes(args[0]))) {
    throw new Error("Usage: node scripts/performance/baseline.mjs [--quick|--pilot|--build|--controls|--opening]");
  }
  const quick = args[0] === "--quick";
  const pilot = args[0] === "--pilot";
  const controls = args[0] === "--controls";
  const opening = args[0] === "--opening";
  const localGit = (args) => run("git", args);
  const commit = localGit(["rev-parse", "HEAD"]);
  const appTree = localGit(["rev-parse", "HEAD:backend"]);
  if (localGit(["diff", "--name-only", "HEAD", "--", "backend"]) || localGit(["status", "--short", "--untracked-files=all", "--", "backend"])) {
    throw new Error("Commit or remove backend changes before measuring");
  }
  const dockerArgs = [];
  const context = run("docker", ["context", "show"]);
  const ctx = JSON.parse(run("docker", ["context", "inspect", context]))[0];
  const host = ctx?.Endpoints?.docker?.Host;
  if (!/^(?:npipe:\/\/\/\/\.\/pipe\/dockerDesktopLinuxEngine|unix:\/\/\/var\/run\/docker\.sock|unix:\/\/\/[^\r\n]*\/\.docker\/desktop\/docker\.sock)$/.test(host ?? "")) {
    throw new Error("A local Docker socket is required");
  }
  if (process.env.DOCKER_HOST || process.env.DOCKER_CONTEXT) throw new Error("Unset Docker endpoint overrides");
  dockerArgs.push("--context", context);
  const docker = (args, options) => run("docker", [...dockerArgs, ...args], options);
  const tag = `jeongeum-performance-backend:${commit.slice(0, 12)}`;
  let image;
  try { image = JSON.parse(docker(["image", "inspect", tag]))[0]; } catch { /* A missing image is built below. */ }
  if (!image || args[0] === "--build") {
    docker(["build", "--platform", "linux/amd64", "--label", `io.jeongeum.performance.source=${commit}`,
      "--tag", tag, "./backend"], { timeout: 900_000 });
    image = JSON.parse(docker(["image", "inspect", tag]))[0];
  }
  if (image.Config?.Labels?.["io.jeongeum.performance.source"] !== commit || image.Architecture !== "amd64") {
    throw new Error("Backend image source or architecture mismatch");
  }
  // Docker Desktop may not resolve tag@digest locally. Check the tag's digest before running by ID.
  const pg = JSON.parse(docker(["image", "inspect", pgImage.split("@")[0]]))[0];
  if (!pg.RepoDigests?.some((d) => d.split("@")[1] === pgImage.split("@")[1])) throw new Error("PostgreSQL digest mismatch");
  const runId = randomBytes(6).toString("hex");
  const label = `io.jeongeum.performance.run=${runId}`;
  const prefix = `jeongeum-bench-${runId}`;
  const out = join(root, ".local", "performance", `${new Date().toISOString().replaceAll(":", "-")}-${runId}`);
  mkdirSync(out, { recursive: true });
  const write = (name, value) => writeFileSync(join(out, name), JSON.stringify(value, null, 2) + "\n");
  const jar = makeAgent(out);
  const network = `${prefix}-net`;
  const volume = `${prefix}-pg`;
  const adminPassword = randomBytes(20).toString("hex");
  const dbPassword = randomBytes(20).toString("hex");
  const password = randomBytes(20).toString("hex");
  const secretsDir = join(out, "synthetic-secrets");
  mkdirSync(secretsDir);
  const secret = (file, value) => {
    const path = join(secretsDir, file);
    writeFileSync(path, value, { mode: 0o600 });
    return path;
  };
  const dbSecret = secret("db", dbPassword);
  const superSecret = secret("admin", adminPassword);
  const bind = (from, to) => ["--mount", `type=bind,source=${from},target=${to},readonly`];
  const common = ["--network", network, "--label", label, "--pull", "never"];
  const dbEnv = ["-e", `APP_DB_URL=jdbc:postgresql://postgres:5432/${database}`,
    "-e", "APP_DB_USERNAME=benchapp", "-e", "APP_DB_PASSWORD_FILE=/run/secrets/synthetic-db", "-e", "TZ=UTC"];
  const identifiers = [];
  let newNetwork = false;
  let newVolume = false;
  let activity;
  const clients = [];
  try {
    docker(["network", "create", "--label", label, network]);
    newNetwork = true;
    docker(["volume", "create", "--label", label, volume]);
    newVolume = true;
    const db = docker(["run", "-d", ...common, "--name", `${prefix}-db`, "--network-alias", "postgres",
      "--cpus", "0.75", "--memory", "768m", "--memory-swap", "768m",
      "--mount", `type=volume,source=${volume},target=/var/lib/postgresql/data`,
      ...bind(resolve(root, "deploy/postgres/init-app.sh"), "/docker-entrypoint-initdb.d/10-init-app.sh"),
      ...bind(dbSecret, "/run/secrets/synthetic-db"), ...bind(superSecret, "/run/secrets/synthetic-super"),
      "-e", `POSTGRES_DB=${database}`, "-e", "POSTGRES_USER=postgres", "-e", "POSTGRES_INITDB_ARGS=--auth-host=scram-sha-256",
      "-e", "POSTGRES_PASSWORD_FILE=/run/secrets/synthetic-super", "-e", "APP_DB_USERNAME=benchapp",
      "-e", "APP_DB_PASSWORD_FILE=/run/secrets/synthetic-db", "-e", "TZ=UTC", pg.Id,
      "-c", "timezone=UTC", "-c", "log_timezone=UTC", "-c", "shared_preload_libraries=pg_stat_statements",
      "-c", "pg_stat_statements.track=top"]);
    identifiers.push(db);
    const sql = (query) => docker(["exec", "-i", db, "psql", "-X", "-qAt", "-v", "ON_ERROR_STOP=1", "-U", "postgres", "-d", database], { input: query });
    async function waitFor(check, stage, attempts = 60) {
      for (let n = 0; n < attempts; n++) {
        try { if (await check()) return; } catch { /* Startup is in progress. */ }
        await pause(1000);
      }
      throw new Error(stage + " readiness timeout");
    }
    await waitFor(() => sql("SELECT count(*) FROM pg_roles WHERE rolname='benchapp';") === "1"
      && docker(["exec", db, "pg_isready", "-h", "127.0.0.1", "-d", database]).includes("accepting"), "PostgreSQL");
    const bootstrap = docker(["run", "-d", ...common, "--name", `${prefix}-bootstrap`, "--cpus", "1.25",
      "--memory", "1280m", "--memory-swap", "1280m", ...dbEnv, ...bind(dbSecret, "/run/secrets/synthetic-db"),
      ...bind(secret("login", password), "/run/secrets/synthetic-login"), "-e", "APP_BOOTSTRAP_PASSWORD_FILE=/run/secrets/synthetic-login",
      "-e", "APP_BOOTSTRAP_LOGIN_ID=benchadmin", "-e", "APP_BOOTSTRAP_DISPLAY_NAME=Synthetic administrator",
      "-e", "SPRING_PROFILES_ACTIVE=bootstrap-admin", image.Id]);
    identifiers.push(bootstrap);
    if (docker(["wait", bootstrap]) !== "0") throw new Error("Synthetic administrator bootstrap failed");
    console.log("Synthetic database and administrator ready");
    requireFixtureVersion(sql("SELECT version FROM flyway_schema_history WHERE success AND version IS NOT NULL ORDER BY installed_rank DESC LIMIT 1;"));
    sql("CREATE EXTENSION pg_stat_statements;\nBEGIN;\n" + seedSql + "\nCOMMIT;");
    const jvm = "-XX:MaxRAMPercentage=50.0 -XX:+ExitOnOutOfMemoryError -javaagent:/tmp-probe/pool-probe.jar=/tmp/pool.tsv";
    const app = docker(["run", "-d", ...common, "--name", `${prefix}-app`, "--cpus", "1.25",
      "--memory", "1280m", "--memory-swap", "1280m", "--read-only", "--tmpfs", "/tmp", "--cap-drop", "ALL",
      "--security-opt", "no-new-privileges:true", "--no-healthcheck", "-p", "127.0.0.1::8080",
      ...dbEnv, ...bind(dbSecret, "/run/secrets/synthetic-db"), ...bind(jar, "/tmp-probe/pool-probe.jar"),
      "-e", "APP_TRUSTED_PROXY_REGEX=(?!)", "-e", `JAVA_TOOL_OPTIONS=${jvm}`, image.Id,
      "--spring.datasource.hikari.register-mbeans=true", "--spring.datasource.hikari.pool-name=PerformanceBaseline"]);
    identifiers.push(app);
    const inspected = JSON.parse(docker(["inspect", app]))[0];
    const mapping = inspected.NetworkSettings.Ports["8080/tcp"];
    if (inspected.Config.Labels["io.jeongeum.performance.run"] !== runId || inspected.Image !== image.Id
      || mapping?.length !== 1 || mapping[0].HostIp !== "127.0.0.1" || !/^\d{1,5}$/.test(mapping[0].HostPort)
      || Object.keys(inspected.NetworkSettings.Networks).join() !== network) {
      throw new Error("Refused to send requests to a target outside the guarded stack");
    }
    const port = Number(mapping[0].HostPort);
    const admin = makeClient(port);
    clients.push(admin);
    await waitFor(async () => (await admin.call("GET", "/api/v1/health")).status === 200, "Backend", 75);
    console.log("Backend ready; preparing synthetic sessions and reservations");
    await admin.login("benchadmin", password);
    for (let n = 1; n <= 39; n++) {
      const client = makeClient(port);
      clients.push(client);
      await client.login(`bench${n}`, password);
    }
    const members = clients.slice(1);
    const today = sql("SELECT (now() AT TIME ZONE 'Asia/Seoul')::date;");
    const dates = Array.from({ length: 31 }, (_, i) => dayAfter(today, i));
    const blocks = sql("SELECT code FROM time_blocks ORDER BY start_minute;").split(/\r?\n/);
    const teams = sql("SELECT id FROM teams ORDER BY id;").split(/\r?\n/);
    if (blocks.length !== 22 || teams.length !== 10) throw new Error("Unexpected fixture size");
    await seedBookings(members, admin, teams, dates, blocks);
    sql(`UPDATE booking_days SET status='PREPARING', opened_at=NULL, recurring_prepared=false
      WHERE reservation_date=DATE '${dates[30]}';`);
    requireStatus(await calendar(members[0], dates[30], 1), 200, "prepare fixture date");
    sql("ANALYZE;");
    const baseline = JSON.parse(sql(verifySql));
    if (Object.values(baseline.violations).some(Boolean) || !baseline.canceled || !baseline.replaced || !baseline.fixed
      || baseline.upcoming_open_days !== 31) {
      throw new Error("Invalid fixture invariants: " + JSON.stringify(baseline.violations));
    }
    const boundary = JSON.parse(sql(`SELECT json_build_object(${[...changingTables].map(([table, column]) =>
      `'${table}', (SELECT coalesce(max(${column}),0) FROM ${table})`).join(",")});`));
    const plans = {};
    const plan = (body) => JSON.parse(sql("BEGIN; SET LOCAL ROLE benchapp; EXPLAIN (ANALYZE, BUFFERS, FORMAT JSON) " + body + "; ROLLBACK;"))[0];
    for (const days of [1, 7, 31]) {
      plans["read" + days] = plan(`SELECT * FROM reservations WHERE reservation_date BETWEEN DATE '${today}'
        AND DATE '${dayAfter(today, days - 1)}' ORDER BY reservation_date, block_start_minute, id`);
    }
    plans.dateLock = plan(`SELECT CASE WHEN recurring_prepared THEN status ELSE 'PREPARING' END
      FROM booking_days WHERE reservation_date=DATE '${dates[15]}' FOR UPDATE`);
    write("plans.json", plans);
    const meta = {
      commit, appTree, baselineReference: base, seed, date: today,
      mode: quick ? "quick" : pilot ? "pilot" : controls ? "controls" : opening ? "opening" : "full",
      host: { os: platform(), release: release(), cpu: cpus()[0].model, logicalCPUs: cpus().length, memoryBytes: totalmem(),
        node: process.version, generator: "Windows/Docker host, IPv4 loopback, direct HTTP to Backend" },
      engine: JSON.parse(docker(["version", "--format", "{{json .Server}}"])),
      backend: { imageId: image.Id, manifestDigests: image.RepoDigests, jvm, cpus: 1.25, memoryMiB: 1280, pool: 5, waitMs: 5000,
        runtime: docker(["exec", app, "sh", "-c",
          'unset JAVA_TOOL_OPTIONS; java -XX:MaxRAMPercentage=50.0 -XshowSettings:vm -version 2>&1'], { timeout: 15_000 }) },
      postgres: { ref: pgImage, imageId: pg.Id, cpus: 0.75, memoryMiB: 768,
        settings: JSON.parse(sql(`SELECT json_object_agg(name,setting||coalesce(' '||unit,'')) FROM pg_settings
          WHERE name IN ('server_version','shared_buffers','effective_cache_size','max_connections',
          'work_mem','timezone','shared_preload_libraries','pg_stat_statements.track');`)) },
      baseline,
    };
    write("environment.json", meta);
    console.log(`Fixture verified: ${out}`);
    activity = sampleActivity(dockerArgs, db);
    const repeats = quick || pilot ? 1 : 3;
    const results = [];
    const scenarios = quick ? ["read1", "personal", "team", "same-asset", "mixed-conflict", "mixed"]
      : controls ? ["mixed-read-control", "mixed-write-control", "mixed"] : opening ? ["opening"] : scenarioNames;
    for (const name of scenarios) {
      const levels = quick ? [5] : pilot ? [10] : ["same-asset", "mixed-conflict", "distinct"].includes(name) ? [5, 10] : [1, 5, 10, 30];
      for (const count of levels) {
        const lanes = name.endsWith("-control")
          ? trialPlan("mixed", count, dates, blocks, teams, quick).map((lane) =>
            lane.filter((op) => name === "mixed-read-control" ? op.read : op.body))
          : trialPlan(name, count, dates, blocks, teams, quick);
        const warmup = lanes.map((lane) => lane.slice(0, name.startsWith("read") ? 5 : 1));
        await executePlan(warmup, members);
        sql(resetSql(boundary));
        for (let repeat = 1; repeat <= repeats; repeat++) {
          if (JSON.stringify(JSON.parse(sql(verifySql))) !== JSON.stringify(baseline)) throw new Error("Fixture not restored");
          if (opening) {
            // One cold date per burst, reset outside the measured interval in the disposable fixture.
            sql(`UPDATE booking_days SET recurring_prepared=false, status='PREPARING', opened_at=NULL
                 WHERE reservation_date=DATE '${dates[30]}';`);
          }
          sql("SELECT pg_stat_statements_reset();");
          const previous = counters(docker, [app, db]);
          const lag = monitorEventLoopDelay({ resolution: 10 });
          lag.enable();
          const generatorStart = process.cpuUsage();
          const start = Date.now();
          const elapsedStart = performance.now();
          const samples = await executePlan(lanes, members);
          const elapsed = performance.now() - elapsedStart;
          const end = Date.now();
          const generator = process.cpuUsage(generatorStart);
          lag.disable();
          const statements = JSON.parse(sql(sqlStats));
          const current = counters(docker, [app, db]);
          const pool = docker(["exec", app, "cat", "/tmp/pool.tsv"]).split(/\r?\n/).map((line) => line.split("\t").map(Number));
          const groups = Object.fromEntries(["read", "personal", "team", "replay", "conflict", "unexpected"].map((key) => {
            const group = summarize(samples.filter((sample) => sample.kind === key));
            return [key, { ...group, rps: group.samples * 1000 / elapsed }];
          }));
          const successfulWrites = samples.filter((sample) => ["personal", "team", "replay"].includes(sample.kind));
          const logical = new Set(successfulWrites.map((r) => r.responseId)).size;
          const after = JSON.parse(sql(verifySql));
          const valid = after.reservations - baseline.reservations === logical
            && after.personal - baseline.personal === groups.personal.samples
            && after.team - baseline.team === groups.team.samples
            && after.claims - baseline.claims === groups.personal.samples + 6 * groups.team.samples
            && Object.values(after.violations).every((n) => n === 0);
          const row = { name, users: count, repeat, requests: samples.length, elapsedMs: elapsed, rps: samples.length * 1000 / elapsed,
            groups, logical, httpSuccess: groups.read.samples + successfulWrites.length,
            sqlCalls: statements.reduce((sum, q) => sum + q.calls, 0), statements, valid, after,
            resources: { previous, current, generator, loopP95Ms: lag.count ? lag.percentile(95) / 1e6 : null,
              activity: activity.samples.filter(([time]) => time >= start && time <= end),
              pool: pool.filter(([time]) => time >= start && time <= end), activityErrors: [...activity.errors] } };
          results.push(row);
          appendFileSync(join(out, "requests.jsonl"), JSON.stringify({ name, count, repeat, samples }) + "\n");
          write("results.json", results);
          console.log(`${name} ${count} x${repeat}: ${samples.length} requests, ${groups.unexpected.samples} unexpected, DB ${valid}`);
          if (!valid || groups.unexpected.samples) {
            const labels = samples.filter((r) => r.kind === "unexpected").map((r) => [r.status, r.code]);
            throw new Error("Trial failed: " + JSON.stringify(labels.slice(0, 5)));
          }
          sql(resetSql(boundary));
        }
      }
    }
    const final = JSON.parse(sql(verifySql));
    if (JSON.stringify(final) !== JSON.stringify(baseline)) throw new Error("Final fixture differs");
    write("completion.json", { completed: true, trials: results.length, invariantChecks: final.violations,
      checksums: Object.fromEntries(["environment.json","results.json","requests.jsonl","plans.json"].map((f) => [f, sha256(readFileSync(join(out, f)))])) });
  } catch (error) {
    write("failure.json", { stage: error.message, completed: false });
    for (const [index, id] of identifiers.entries()) {
      try { writeFileSync(join(out, `startup-${index}.private.log`), docker(["logs", id], { stdio: ["pipe", "pipe", "ignore"] })); }
      catch { /* Failure record is already available. */ }
    }
    throw error;
  } finally {
    activity?.close();
    for (const client of clients) client.close();
    const cleanup = [];
    for (const id of identifiers.reverse()) {
      if (!/^[a-f0-9]{64}$/.test(id)) continue;
      try { docker(["rm", "-f", id]); } catch { cleanup.push("container cleanup failed"); }
    }
    if (newNetwork) {
      try { docker(["network", "rm", network]); } catch { cleanup.push("network cleanup failed"); }
    }
    if (newVolume) {
      try { docker(["volume", "rm", volume]); } catch { cleanup.push("volume cleanup failed"); }
    }
    write("cleanup.json", { cleanup });
  }
}

if (process.argv[1] && resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  runMain(process.argv.slice(2)).catch((error) => { console.error(error.message); process.exitCode = 1; });
}
