import test from "node:test";
import assert from "node:assert/strict";
import { spawnSync } from "node:child_process";
import { fileURLToPath } from "node:url";
import { createHash } from "node:crypto";
import { mkdtemp, mkdir, readFile, readdir, rm, symlink, writeFile } from "node:fs/promises";
import os from "node:os";
import path from "node:path";
import {
  COMPONENTS, REPOSITORY, REQUIRED_JOBS, SOURCE, archiveFingerprint, artifactDirectory, assertLocalDocker, defaultIo, fail, formatReleaseFailure,
  githubGate, imageSummary, main, packageGate, parseArguments, prepare, publish, qaSummary,
  readManifest, registryToken, validateCandidate, validateContext, validateExisting,
} from "./production-image-release.mjs";

const sourceSha = "a".repeat(40);
const version = "v1.2.3-rc.1";
const ids = Object.fromEntries(COMPONENTS.map((component, index) => [component, `sha256:${String(index + 1).repeat(64)}`]));
const env = () => ({ GITHUB_EVENT_NAME: "workflow_dispatch", GITHUB_REF: "refs/heads/main",
  GITHUB_REPOSITORY: REPOSITORY, GITHUB_SHA: sourceSha, GITHUB_RUN_ID: "1001", GITHUB_RUN_ATTEMPT: "1",
  GITHUB_ACTOR: "fixture-actor", GITHUB_TOKEN: "fixture-token-not-a-real-credential" });
const context = () => ({ sourceSha, runId: "1001", runAttempt: 1 });
const options = () => ({ phase: "prepare", version, directory: "release-artifacts" });
// This fixture lists the actual container QA contract, independently of the release helper.
// Restart and restored-database API probes intentionally repeat the same six checks.
const containerChecks = [
  "random_synthetic_secrets_generated_privately", "resolved_configuration_cannot_mount_or_connect_development_data",
  "backend_nonroot", "frontend_nonroot", "caddy_nonroot", "database_and_application_ports_private",
  "all_four_workers_and_external_push_disabled", "qa_https_http_bind_only_loopback", "flyway_v1_through_v14_success",
  "canonical_22_time_blocks_preserve_existing_codes",
  "application_database_role_not_cluster_administrator", "https_certificate_trusted_and_database_up",
  "api_health_no_store_and_security_headers", "http_redirects_to_https", "production_frontend_login_page",
  "login_html_no_store_and_security_headers", "actual_next_static_asset_public_and_immutable",
  "client_forwarded_headers_do_not_break_tls_api_proxy", "push_worker_javascript_and_no_store",
  "anonymous_protected_api_denied", "missing_csrf_write_denied", "bootstrap_admin_login_secure_cookie",
  "last_active_administrator_protected", "preassigned_admin_applied_to_personal_invitation", "member_admin_api_denied",
  "existing_account_can_be_promoted", "existing_account_role_revocation_immediate", "team_membership_and_leader_assignment",
  "bookable_date_prepared_with_workers_off", "reservation_created_and_idempotent", "instrument_occupancy_conflict_preserved",
  "reservation_change_preserves_original_history", "reservation_cancel_succeeds", "team_reservation_created", "external_push_disabled",
  "backend_graceful_stop_before_restart", "frontend_graceful_stop_before_restart", "caddy_graceful_stop_before_restart",
  "restart_preserves_all_table_rows_sessions_sequences_flyway", "administrator_session_survives_restart",
  "member_session_and_team_survive_restart", "preassigned_admin_survives_restart", "confirmed_reservation_survives_restart",
  "reservation_lineage_survives_restart", "roster_link_and_signup_role_survive_restart", "backend_graceful_stop_before_dump",
  "frontend_graceful_stop_before_dump", "caddy_graceful_stop_before_dump", "separate_qa_database_restore_preserves_all_rows_sessions_sequences_flyway",
  "restore_is_same_qa_cluster_not_external_disaster_recovery", "restored_tables_owned_and_readable_by_non_superuser_application_role",
  "administrator_session_survives_restart", "member_session_and_team_survive_restart", "preassigned_admin_survives_restart",
  "confirmed_reservation_survives_restart", "reservation_lineage_survives_restart", "roster_link_and_signup_role_survive_restart",
  "restored_database_serves_existing_sessions_and_reservation_apis",
];
const qa = () => ({ passed: true, checks: [...containerChecks],
  cleanupVerified: true, resourcesKept: false, developmentDatabaseAccessed: false, actualPushSent: false,
  project: "private-fixture-project", secret: "must-not-be-exported", dumpPath: "must-not-be-exported" });
function rawImage(component) {
  return { Id: ids[component], Os: "linux", Architecture: "amd64", Config: { User: component === "frontend" ? "node" : "10001:10001",
    Labels: { "org.opencontainers.image.source": SOURCE, "org.opencontainers.image.revision": sourceSha,
      "org.opencontainers.image.version": version } } };
}
function manifest(config) {
  const raw = Buffer.from(JSON.stringify({ schemaVersion: 2, mediaType: "application/vnd.oci.image.manifest.v1+json",
    config: { mediaType: "application/vnd.oci.image.config.v1+json", digest: config, size: 123 }, layers: [] }));
  return { raw, digest: `sha256:${createHash("sha256").update(raw).digest("hex")}`, config };
}
const response = (body, status = 200, headers = {}) => new Response(typeof body === "string" || Buffer.isBuffer(body) ? body : JSON.stringify(body), { status, headers });
function assertCode(code) { return (error) => error.releaseCode === code && error.message === code; }

async function fixture(t) {
  const root = await mkdtemp(path.join(os.tmpdir(), "jeongeum-release-test-"));
  t.after(() => rm(root, { recursive: true, force: true }));
  const commands = [], requests = [], registry = new Map(), published = new Set();
  const state = { dirty: false, mainSha: sourceSha, ciStatus: "completed", ciConclusion: "success", badJob: null,
    inspectChanges: null, failPushOnce: null, failPromotionOnce: null, packageStatus: null, packageVisibility: "private", packageLinked: true,
    repositoryVisibility: "public", packageRepository: REPOSITORY, missingPackages: new Set(), packageVisibilityAfterPush: {}, packageLinkedAfterPush: {},
    dockerEndpoint: "unix:///var/run/docker.sock", dockerOs: "linux" };
  const io = { root, tempRoot: root, env: env(), async exec(file, args, settings = {}) {
    commands.push({ file, args: [...args], settings });
    if (file === "git") return args[0] === "rev-parse" ? sourceSha : state.dirty ? " M fixture-file" : "";
    if (file === "pwsh") { await writeFile(args[args.indexOf("-ResultPath") + 1], JSON.stringify(qa())); return "private QA logs are never exported"; }
    if (file !== "docker") throw new Error("Unexpected fixture process");
    if (args[0] === "context" && args[1] === "inspect") return state.dockerEndpoint;
    if (args[0] === "info") return state.dockerOs;
    if (args[0] === "buildx" && args[1] === "build") return "fixture build";
    if (args[0] === "image" && args[1] === "inspect") {
      const component = COMPONENTS.find((item) => args[2].includes(`${item}:`) || args[2].includes(`/${item}@`));
      const value = rawImage(component);
      if (state.inspectChanges === component) value.Id = `sha256:${"f".repeat(64)}`;
      return JSON.stringify([value]);
    }
    if (args[0] === "image" && args[1] === "save") { await writeFile(args[args.indexOf("--output") + 1], "fixture-docker-save-archive"); return ""; }
    if (args[0] === "login") {
      assert.equal(settings.input, `${io.env.GITHUB_TOKEN}\n`);
      assert.ok(settings.env.DOCKER_CONFIG.startsWith(`${root}${path.sep}jeongeum-image-release-`));
      return "";
    }
    if (args[0] === "image" && ["load", "tag", "pull"].includes(args[1])) return "";
    if (args[0] === "image" && args[1] === "push") {
      const component = COMPONENTS.find((item) => args[2].includes(`/${item}:`));
      if (state.failPushOnce === component) { state.failPushOnce = null; fail("RELEASE_PROCESS_FAILED"); }
      const item = manifest(ids[component]);
      registry.set(`${component}:sha-${sourceSha}`, item);
      registry.set(`${component}:${item.digest}`, item);
      published.add(component);
      return "";
    }
    if (args[0] === "buildx" && args[1] === "imagetools") {
      const target = args[args.indexOf("--tag") + 1];
      const component = COMPONENTS.find((item) => target.includes(`/${item}:`));
      if (state.failPromotionOnce === component) { state.failPromotionOnce = null; fail("RELEASE_PROCESS_FAILED"); }
      registry.set(`${component}:${version}`, registry.get(`${component}:sha-${sourceSha}`));
      return "";
    }
    throw new Error("Unexpected fixture Docker arguments");
  }, async fetch(url, settings) {
    requests.push({ url, settings });
    assert.equal(settings.redirect, "error");
    const parsed = new URL(url);
    assert.ok(["api.github.com", "ghcr.io"].includes(parsed.hostname));
    if (parsed.hostname === "api.github.com") {
      if (parsed.pathname.endsWith(`/repos/${REPOSITORY}`)) return response({ full_name: REPOSITORY, default_branch: "main", visibility: state.repositoryVisibility, owner: { type: "User" } });
      if (parsed.pathname.endsWith("/git/ref/heads/main")) return response({ object: { sha: state.mainSha } });
      if (parsed.pathname.endsWith("/ci.yaml/runs")) return response({ workflow_runs: [{ id: 2002, event: "push", head_branch: "main", head_sha: sourceSha,
        path: ".github/workflows/ci.yaml", status: state.ciStatus, conclusion: state.ciConclusion }] });
      if (parsed.pathname.endsWith("/jobs")) return response({ jobs: REQUIRED_JOBS.map((name) => ({ name, status: "completed", conclusion: name === state.badJob ? "failure" : "success" })) });
      if (parsed.pathname.includes("/packages/container/")) {
        const component = COMPONENTS.find((item) => decodeURIComponent(parsed.pathname).endsWith(`/${item}`));
        if (state.packageStatus) return response({}, state.packageStatus);
        if (state.missingPackages.has(component) && !published.has(component)) return response({}, 404);
        const visibility = published.has(component) ? state.packageVisibilityAfterPush[component] ?? state.packageVisibility : state.packageVisibility;
        const linked = published.has(component) ? state.packageLinkedAfterPush[component] ?? state.packageLinked : state.packageLinked;
        return response({ visibility, repository: linked ? { full_name: state.packageRepository } : null });
      }
    }
    if (parsed.hostname === "ghcr.io" && parsed.pathname === "/token") return response({ token: "fixture-registry-bearer" });
    if (parsed.hostname === "ghcr.io" && parsed.pathname.includes("/manifests/")) {
      const parts = parsed.pathname.split("/");
      const item = registry.get(`${parts.at(-3)}:${parts.at(-1)}`);
      return item ? response(item.raw, 200, { "docker-content-digest": item.digest }) : response({}, 404);
    }
    throw new Error("Unexpected fixture URL");
  } };
  return { root, io, commands, requests, registry, published, state };
}
async function prepared(t, selected = {}) { const result = await fixture(t); await prepare({ ...options(), ...selected }, result.io); return result; }
const candidateFrom = (f) => readFile(path.join(f.root, "release-artifacts/candidate.json"), "utf8").then(JSON.parse);

test("CLI accepts only manual phases, strict version and fixed artifact directory", () => {
  assert.equal(parseArguments(["prepare", "--version", "v0.0.0", "--directory", "release-artifacts"]).version, "v0.0.0");
  assert.equal(parseArguments(["publish", "--version", version, "--directory", "release-artifacts"]).phase, "publish");
  assert.equal(parseArguments(["publish", "--version", version, "--directory", "release-artifacts"]).visibility, "private");
  for (const visibility of ["private", "public"]) {
    assert.equal(parseArguments(["publish", "--version", version, "--directory", "release-artifacts", "--visibility", visibility]).visibility, visibility);
  }
  for (const visibility of ["", "PUBLIC", "internal", "public;echo", "public\n"]) {
    assert.throws(() => parseArguments(["publish", "--version", version, "--directory", "release-artifacts", "--visibility", visibility]), assertCode("RELEASE_ARGUMENTS_REJECTED"));
  }
  assert.throws(() => parseArguments(["publish", "--version", version, "--directory", "release-artifacts", "--public", "public"]), assertCode("RELEASE_ARGUMENTS_REJECTED"));
  const longest = `v${"1".repeat(75)}.0.0`;
  assert.equal(longest.length, 80);
  assert.equal(parseArguments(["prepare", "--version", longest, "--directory", "release-artifacts"]).version, longest);
  assert.throws(() => parseArguments(["prepare", "--version", `v${"1".repeat(76)}.0.0`, "--directory", "release-artifacts"]), assertCode("RELEASE_ARGUMENTS_REJECTED"));
  for (const bad of ["latest", "main", "1.2.3", "v01.2.3", "v1.2.3+build", "v1.2.3-rc.01", "v1.2.3;echo", "v1.2.3\n"]) {
    assert.throws(() => parseArguments(["prepare", "--version", bad, "--directory", "release-artifacts"]), assertCode("RELEASE_ARGUMENTS_REJECTED"));
  }
  for (const bad of ["../release-artifacts", "release-artifacts/sub", "/release-artifacts"]) {
    assert.throws(() => parseArguments(["prepare", "--version", version, "--directory", bad]), assertCode("RELEASE_ARGUMENTS_REJECTED"));
  }
});
test("CLI defaults to all and accepts only the supported publication scopes", () => {
  const args = ["publish", "--version", version, "--directory", "release-artifacts"];
  assert.equal(parseArguments(args).scope, "all");
  assert.equal(parseArguments([...args, "--scope", "all"]).scope, "all");
  assert.equal(parseArguments([...args, "--visibility", "public", "--scope", "backend"]).scope, "backend");
  assert.equal(parseArguments([...args, "--scope", "backend", "--visibility", "public"]).visibility, "public");
  for (const flags of [["--scope"], ["--scope", ""], ["--scope", "frontend"], ["--scope", "BACKEND"],
    ["--scope", "constructor"], ["--scope", "backend;echo"], ["--scope", "all", "--scope", "backend"]]) {
    assert.throws(() => parseArguments([...args, ...flags]), assertCode("RELEASE_ARGUMENTS_REJECTED"));
  }
});
test("direct API rejects an invalid scope before checkout, Docker or network", async (t) => {
  const f = await fixture(t);
  for (const scope of [null, ["backend"], "constructor", "frontend"]) {
    await assert.rejects(prepare({ ...options(), scope }, f.io), assertCode("RELEASE_SCOPE_REJECTED"));
    await assert.rejects(publish({ ...options(), scope }, f.io), assertCode("RELEASE_SCOPE_REJECTED"));
  }
  assert.deepEqual(f.commands, []);
  assert.deepEqual(f.requests, []);
});
test("release context denies PR, fork, non-main, short SHA and remote Docker overrides", () => {
  assert.equal(validateContext(env()).sourceSha, sourceSha);
  for (const patch of [{ GITHUB_EVENT_NAME: "pull_request" }, { GITHUB_REF: "refs/heads/codex/test" }, { GITHUB_REPOSITORY: "other/repo" },
    { GITHUB_SHA: "a".repeat(7) }, { GITHUB_TOKEN: "" }, { GITHUB_RUN_ID: "" }, { GITHUB_ACTOR: "bad/actor" },
    { DOCKER_HOST: "tcp://remote" }, { DOCKER_CONTEXT: "remote-production" }, { ECE_KEYLOG: "1" }]) {
    assert.throws(() => validateContext({ ...env(), ...patch }));
  }
});
test("invalid direct visibility selections stop before checkout, Docker or network", async (t) => {
  const f = await fixture(t);
  for (const visibility of [null, "internal", "PUBLIC"]) {
    await assert.rejects(prepare({ ...options(), visibility }, f.io), assertCode("RELEASE_VISIBILITY_REJECTED"));
    await assert.rejects(publish({ ...options(), visibility }, f.io), assertCode("RELEASE_VISIBILITY_REJECTED"));
  }
  assert.equal(f.commands.length, 0);
  assert.equal(f.requests.length, 0);
});
test("Docker guard permits only local Linux sockets and rejects remote active contexts", async (t) => {
  const f = await fixture(t);
  for (const endpoint of ["unix:///var/run/docker.sock", "unix:///home/runner/.docker/run/docker.sock", "npipe:////./pipe/docker_engine"]) {
    f.state.dockerEndpoint = endpoint;
    await assertLocalDocker(f.io);
  }
  for (const endpoint of ["tcp://127.0.0.1:2375", "ssh://fixture-host", "https://fixture-host:2376", "unix://relative.sock", "unix:///var/run/docker.sock\nssh://fixture-host", ""]) {
    f.state.dockerEndpoint = endpoint;
    await assert.rejects(assertLocalDocker(f.io), assertCode("RELEASE_REMOTE_DOCKER_REJECTED"));
  }
  f.state.dockerEndpoint = "unix:///var/run/docker.sock";
  f.state.dockerOs = "windows";
  await assert.rejects(assertLocalDocker(f.io), assertCode("RELEASE_LINUX_DOCKER_REQUIRED"));
  assert.equal(f.requests.length, 0);
  assert.ok(f.commands.every(({ file, args }) => file === "docker" && ["context", "info"].includes(args[0])));
});
test("output directory refuses existing preparations", async (t) => {
  const f = await fixture(t);
  await artifactDirectory(f.root, "release-artifacts", true);
  await assert.rejects(artifactDirectory(f.root, "release-artifacts", true), assertCode("RELEASE_DIRECTORY_ALREADY_EXISTS"));
});
test("output directory refuses symlinks or Windows junctions", async (t) => {
  const f = await fixture(t);
  await mkdir(path.join(f.root, "other"));
  try { await symlink(path.join(f.root, "other"), path.join(f.root, "release-artifacts"), process.platform === "win32" ? "junction" : "dir"); }
  catch (error) { if (["EPERM", "EACCES"].includes(error.code)) { t.skip("Symlink creation requires platform permission"); return; } throw error; }
  await assert.rejects(artifactDirectory(f.root, "release-artifacts"), assertCode("RELEASE_PATH_REJECTED"));
});
test("QA export allowlist excludes private project, paths and secret fields", () => {
  const safe = qaSummary(qa());
  assert.equal(safe.checkCount, 58);
  assert.equal(JSON.stringify(safe).includes("must-not-be-exported"), false);
  assert.equal("project" in safe, false);
  for (const patch of [{ passed: false }, { cleanupVerified: false }, { resourcesKept: true }, { actualPushSent: true }, { developmentDatabaseAccessed: true },
    { checks: qa().checks.slice(1) }, { checks: [...qa().checks.slice(1), "bad/path"] },
    { checks: [...qa().checks.slice(1), "backend_nonroot"] },
    { checks: Array(58).fill("backend_nonroot") }]) assert.throws(() => qaSummary({ ...qa(), ...patch }));
  assert.equal(qa().checks.filter((name) => name === "administrator_session_survives_restart").length, 2);
  assert.equal(qaSummary({ ...qa(), checks: qa().checks.reverse() }).checkCount, 58);
});
test("release proof requires V14 and preserves the multiplicity of restart and restore checks", () => {
  const stale = qa();
  stale.checks[stale.checks.indexOf("flyway_v1_through_v14_success")] = "flyway_v1_through_v13_success";
  assert.throws(() => qaSummary(stale), assertCode("RELEASE_QA_CHECKS_REJECTED"));
  const unbalanced = qa();
  unbalanced.checks[unbalanced.checks.indexOf("administrator_session_survives_restart")] = "member_session_and_team_survive_restart";
  assert.throws(() => qaSummary(unbalanced), assertCode("RELEASE_QA_CHECKS_REJECTED"));
});
test("image metadata rejects root, wrong architecture, revision and mutable repositories", () => {
  assert.equal(imageSummary("backend", rawImage("backend"), context(), version).repository, `ghcr.io/${REPOSITORY}/backend`);
  for (const patch of [{ Id: "short" }, { Os: "windows" }, { Architecture: "arm64" }, { Config: { ...rawImage("backend").Config, User: "0:1000" } },
    { Config: { ...rawImage("backend").Config, User: "root" } }, { Config: { ...rawImage("backend").Config, Labels: {} } }]) {
    assert.throws(() => imageSummary("backend", { ...rawImage("backend"), ...patch }, context(), version));
  }
  assert.throws(() => imageSummary("unknown", rawImage("backend"), context(), version));
});
test("main gate requires current exact source and every required completed CI job", async (t) => {
  const f = await fixture(t);
  assert.equal((await githubGate(f.io, f.io.env, context())).proof.jobs.length, 4);
  f.state.mainSha = "b".repeat(40);
  await assert.rejects(githubGate(f.io, f.io.env, context()), assertCode("RELEASE_MAIN_SHA_MOVED"));
  f.state.mainSha = sourceSha;
  f.state.ciStatus = "in_progress";
  await assert.rejects(githubGate(f.io, f.io.env, context()), assertCode("RELEASE_CI_SUCCESS_REQUIRED"));
  f.state.ciStatus = "completed";
  for (const job of REQUIRED_JOBS) { f.state.badJob = job; await assert.rejects(githubGate(f.io, f.io.env, context()), assertCode("RELEASE_CI_JOBS_NOT_SUCCESSFUL")); }
});
test("repository visibility is explicit, validated and returned to package preflight", async (t) => {
  const f = await fixture(t);
  for (const visibility of ["public", "private", "internal"]) {
    f.state.repositoryVisibility = visibility;
    assert.equal((await githubGate(f.io, f.io.env, context())).repositoryVisibility, visibility);
  }
  for (const visibility of [undefined, null, "PUBLIC", "unknown"]) {
    f.state.repositoryVisibility = visibility;
    await assert.rejects(githubGate(f.io, f.io.env, context()), assertCode("RELEASE_REPOSITORY_REJECTED"));
  }
});
test("dirty worktree and invalid CLI stop before build or network activity", async (t) => {
  const f = await fixture(t);
  f.state.dirty = true;
  await assert.rejects(prepare(options(), f.io), assertCode("RELEASE_CHECKOUT_DIRTY"));
  assert.equal(f.requests.length, 0);
  assert.equal(f.commands.some((item) => item.file === "docker"), false);
  await assert.rejects(main(["prepare", "--version", "latest", "--directory", "release-artifacts"], f.io));
});
test("prepare builds three labelled single-platform images, QA checks identity, and exports only three safe files", async (t) => {
  const f = await prepared(t);
  const directory = path.join(f.root, "release-artifacts");
  assert.deepEqual((await readdir(directory)).sort(), ["candidate.json", "images.tar", "qa-summary.json"]);
  const candidate = await candidateFrom(f);
  const safeQa = JSON.parse(await readFile(path.join(directory, "qa-summary.json"), "utf8"));
  validateCandidate(candidate, safeQa, context(), version);
  assert.equal(candidate.schemaVersion, 2);
  assert.equal(candidate.visibility, "private");
  assert.equal(candidate.archive.sha256, (await archiveFingerprint(path.join(directory, "images.tar"))).sha256);
  assert.equal(JSON.stringify(candidate).includes(f.io.env.GITHUB_TOKEN), false);
  assert.equal(JSON.stringify(safeQa).includes("private-fixture"), false);
  const builds = f.commands.filter((item) => item.args[0] === "buildx" && item.args[1] === "build");
  assert.equal(builds.length, 3);
  assert.ok(builds.every(({ args }) => args.includes("--provenance=false") && args.includes("--sbom=false") && args.includes("linux/amd64")));
  assert.equal(f.commands.some((item) => item.args.includes("push") || item.args.includes("login")), false);
});
test("Backend preparation still tests all three images and saves only the tested Backend image", async (t) => {
  const f = await fixture(t);
  const result = await prepare({ ...options(), scope: "backend" }, f.io);
  assert.equal(result.imageCount, 1);
  const builds = f.commands.filter(({ args }) => args[0] === "buildx" && args[1] === "build");
  assert.deepEqual(builds.map(({ args }) => args.at(-2)), COMPONENTS.map((component) => "jeongeum-" + component + ":production-qa"));
  const qaIndex = f.commands.findIndex(({ file, args }) => file === "pwsh" && args.includes("-SkipBuild"));
  assert.ok(qaIndex > 0);
  const inspectionTags = (commands) => commands.filter(({ args }) => args[0] === "image" && args[1] === "inspect").map(({ args }) => args[2]);
  assert.deepEqual(inspectionTags(f.commands.slice(0, qaIndex)), builds.map(({ args }) => args.at(-2)));
  assert.deepEqual(inspectionTags(f.commands.slice(qaIndex + 1)), builds.map(({ args }) => args.at(-2)));
  const save = f.commands.find(({ args }) => args[0] === "image" && args[1] === "save");
  assert.deepEqual(save.args.slice(4), ["jeongeum-backend:production-qa"]);
  const candidate = await candidateFrom(f);
  assert.equal(candidate.schemaVersion, 3);
  assert.equal(candidate.publicationScope, "backend");
  assert.deepEqual(candidate.images.map(({ component }) => component), ["backend"]);
  validateCandidate(candidate, qaSummary(qa()), context(), version, "private", "backend");
  assert.ok(f.requests.every(({ url }) => new URL(url).hostname === "api.github.com" && !url.includes("/packages/")));
});
test("prepare never overwrites an existing artifact directory", async (t) => {
  const f = await fixture(t);
  await mkdir(path.join(f.root, "release-artifacts"));
  await assert.rejects(prepare(options(), f.io), assertCode("RELEASE_DIRECTORY_ALREADY_EXISTS"));
  assert.equal(f.commands.some((item) => item.file === "docker" && !["context", "info"].includes(item.args[0])), false);
});
test("prepare rejects a remote active Docker context before builds, QA or network calls", async (t) => {
  const f = await fixture(t); f.state.dockerEndpoint = "ssh://production-host";
  await assert.rejects(prepare(options(), f.io), assertCode("RELEASE_REMOTE_DOCKER_REJECTED"));
  assert.equal(f.requests.length, 0);
  assert.equal(f.commands.some(({ file, args }) => file === "pwsh" || (file === "docker" && args[0] !== "context")), false);
  assert.equal((await readdir(f.root)).includes("release-artifacts"), false);
});
test("QA image replacement is detected before saving release artifacts", async (t) => {
  const f = await fixture(t);
  const original = f.io.exec;
  f.io.exec = async (...args) => { const result = await original(...args); if (args[0] === "pwsh") f.state.inspectChanges = "backend"; return result; };
  await assert.rejects(prepare(options(), f.io), assertCode("RELEASE_TESTED_IMAGE_CHANGED"));
  assert.equal(f.commands.some((item) => item.args[1] === "save"), false);
});
test("publish verifies archive before any network, Docker login or load", async (t) => {
  const f = await prepared(t);
  await writeFile(path.join(f.root, "release-artifacts/images.tar"), "tampered");
  f.commands.length = 0; f.requests.length = 0;
  await assert.rejects(publish(options(), f.io), assertCode("RELEASE_ARCHIVE_HASH_MISMATCH"));
  assert.equal(f.requests.length, 0);
  assert.equal(f.commands.some((item) => item.file === "docker"), false);
});
test("publish rejects a remote active Docker context before credentials, load or registry access", async (t) => {
  const f = await prepared(t); f.state.dockerEndpoint = "tcp://production-host:2375";
  f.commands.length = 0; f.requests.length = 0;
  await assert.rejects(publish(options(), f.io), assertCode("RELEASE_REMOTE_DOCKER_REJECTED"));
  assert.equal(f.requests.length, 0);
  assert.equal(f.commands.some(({ file, args }) => file === "docker" && args[0] !== "context"), false);
  assert.equal((await readdir(path.join(f.root, "release-artifacts"))).includes("release.json"), false);
});
test("candidate rejects changed run/source/version, unknown fields and repository injection", async (t) => {
  const f = await prepared(t);
  const candidate = await candidateFrom(f);
  const safe = qaSummary(qa());
  for (const patch of [{ runId: "9999" }, { sourceSha: "b".repeat(40) }, { version: "v9.9.9" }, { visibility: "public" }, { visibility: "internal" }, { schemaVersion: 1 }, { unexpected: "private" }]) {
    assert.throws(() => validateCandidate({ ...candidate, ...patch }, safe, context(), version));
  }
  const injected = structuredClone(candidate);
  injected.images[0].repository = "ghcr.io/attacker/other";
  assert.throws(() => validateCandidate(injected, safe, context(), version), assertCode("RELEASE_TESTED_IMAGE_CHANGED"));
  validateCandidate(candidate, safe, { ...context(), runAttempt: 2 }, version);
  assert.throws(() => validateCandidate(candidate, safe, { ...context(), runAttempt: 0 }, version));
});
test("prepare and publish visibility must match the candidate before any registry or Docker access", async (t) => {
  for (const visibility of ["private", "public"]) {
    const f = await prepared(t, { visibility });
    const candidate = await candidateFrom(f);
    const other = visibility === "private" ? "public" : "private";
    assert.equal(candidate.visibility, visibility);
    validateCandidate(candidate, qaSummary(qa()), context(), version, visibility);
    assert.throws(() => validateCandidate(candidate, qaSummary(qa()), context(), version, other), assertCode("RELEASE_CANDIDATE_CONTEXT_REJECTED"));
    f.commands.length = 0; f.requests.length = 0;
    await assert.rejects(publish({ ...options(), visibility: other }, f.io), assertCode("RELEASE_CANDIDATE_CONTEXT_REJECTED"));
    assert.equal(f.requests.length, 0);
    assert.equal(f.commands.some(({ file }) => file === "docker"), false);
  }
});
test("prepare and publish scopes must match before registry, Docker or credential access", async (t) => {
  for (const scope of ["all", "backend"]) {
    const f = await prepared(t, { scope });
    const other = scope === "all" ? "backend" : "all";
    f.commands.length = 0;
    f.requests.length = 0;
    await assert.rejects(publish({ ...options(), scope: other }, f.io), assertCode("RELEASE_CANDIDATE_SCOPE_MISMATCH"));
    assert.deepEqual(f.requests, []);
    assert.ok(f.commands.every(({ file }) => file === "git"));
  }
});
test("Backend candidates reject injected components and altered source or digest proof", async (t) => {
  const f = await prepared(t, { scope: "backend" });
  const full = await prepared(t);
  const fullCandidate = await candidateFrom(full);
  const original = await candidateFrom(f);
  const candidatePath = path.join(f.root, "release-artifacts/candidate.json");
  const invalid = [
    [{ ...original, images: fullCandidate.images }, "RELEASE_IMAGES_REJECTED"],
    [{ ...original, images: [fullCandidate.images[1]] }, "RELEASE_TESTED_IMAGE_CHANGED"],
    [{ ...original, sourceSha: "b".repeat(40) }, "RELEASE_CANDIDATE_CONTEXT_REJECTED"],
    [{ ...original, archive: { ...original.archive, sha256: "b".repeat(64) } }, "RELEASE_ARCHIVE_HASH_MISMATCH"],
  ];
  for (const [candidate, code] of invalid) {
    await writeFile(candidatePath, JSON.stringify(candidate));
    f.commands.length = 0;
    f.requests.length = 0;
    await assert.rejects(publish({ ...options(), scope: "backend" }, f.io), assertCode(code));
    assert.deepEqual(f.requests, []);
    assert.ok(f.commands.every(({ file }) => file === "git"));
  }
});
test("Backend-only publication touches only Backend package endpoints, tags and release output", async (t) => {
  const scope = "backend";
  const f = await prepared(t, { scope, visibility: "public" });
  f.state.packageVisibility = "public";
  f.commands.length = 0;
  f.requests.length = 0;
  const selected = { ...options(), scope, visibility: "public" };
  assert.equal((await publish(selected, f.io)).imageCount, 1);
  const manifestDigest = f.registry.get("backend:" + version).digest;
  const reference = "ghcr.io/" + REPOSITORY + "/backend@" + manifestDigest;
  const dir = path.join(f.root, "release-artifacts");
  const release = JSON.parse(await readFile(path.join(dir, "release.json"), "utf8"));
  assert.equal(release.schemaVersion, 3);
  assert.equal(release.publicationScope, "backend");
  assert.equal(release.sourceSha, sourceSha);
  assert.deepEqual(release.images, [{ component: "backend", imageId: ids.backend, digest: manifestDigest, reference }]);
  assert.equal(await readFile(path.join(dir, "release.env"), "utf8"), "BACKEND_IMAGE=" + reference + "\n");
  const dockerCommands = f.commands.filter(({ file }) => file === "docker");
  assert.equal(dockerCommands.filter(({ args }) => args[0] === "image" && args[1] === "push").length, 1);
  assert.equal(dockerCommands.filter(({ args }) => args[0] === "buildx" && args[1] === "imagetools").length, 1);
  assert.ok(dockerCommands.every(({ args }) => args.every((arg) => !/(frontend|caddy)/.test(arg))));
  const packageRequests = f.requests.map(({ url }) => new URL(url))
    .filter(({ hostname, pathname }) => hostname === "ghcr.io" || pathname.includes("/packages/"));
  assert.ok(packageRequests.some(({ pathname }) => pathname.includes("/packages/")));
  assert.ok(packageRequests.some(({ pathname }) => pathname === "/token"));
  assert.ok(packageRequests.every((url) => /backend/.test(decodeURIComponent(url.href)) && !/(frontend|caddy)/.test(decodeURIComponent(url.href))));
  f.commands.length = 0;
  await publish(selected, f.io);
  assert.ok(f.commands.every(({ args }) => args[1] !== "push" && args[1] !== "imagetools"));
});
test("Backend-only publication refuses conflicting tags and changed digest pull before promotion", async (t) => {
  for (const conflict of ["sha", "version"]) {
    const f = await prepared(t, { scope: "backend" });
    const tag = conflict === "sha" ? "sha-" + sourceSha : version;
    f.registry.set("backend:" + tag, manifest(ids.frontend));
    await assert.rejects(publish({ ...options(), scope: "backend" }, f.io),
      assertCode(conflict === "sha" ? "RELEASE_SHA_TAG_CONFLICT" : "RELEASE_VERSION_TAG_CONFLICT"));
    assert.ok(f.commands.every(({ args }) => args[0] !== "login" && args[1] !== "push" && args[1] !== "imagetools"));
  }
  const f = await prepared(t, { scope: "backend" });
  const exec = f.io.exec;
  f.io.exec = async (file, args, settings) => {
    const result = await exec(file, args, settings);
    if (file === "docker" && args[0] === "image" && args[1] === "inspect" && args[2].includes("@sha256:")) {
      return JSON.stringify([{ ...rawImage("backend"), Id: ids.frontend }]);
    }
    return result;
  };
  await assert.rejects(publish({ ...options(), scope: "backend" }, f.io), assertCode("RELEASE_TESTED_IMAGE_CHANGED"));
  assert.ok(f.commands.every(({ args }) => args[1] !== "imagetools"));
  assert.ok(!(await readdir(path.join(f.root, "release-artifacts"))).includes("release.json"));
});
test("package metadata distinguishes approved bootstrap context, missing readback and authentication failure", async (t) => {
  const f = await fixture(t);
  f.state.missingPackages.add("backend");
  await packageGate(f.io, f.io.env, "User", "backend", true, "private");
  await assert.rejects(packageGate(f.io, f.io.env, "User", "backend", false, "private"), assertCode("RELEASE_PACKAGE_READBACK_REQUIRED"));
  await assert.rejects(packageGate(f.io, f.io.env, "User", "backend", true, "public"), assertCode("RELEASE_PRIVATE_PACKAGE_BOOTSTRAP_REQUIRED"));
  f.state.packageStatus = 401;
  await assert.rejects(packageGate(f.io, f.io.env, "User", "backend", true, "public"), assertCode("RELEASE_GITHUB_AUTH_REJECTED"));
  f.state.packageStatus = 403;
  await assert.rejects(packageGate(f.io, f.io.env, "User", "backend", true, "public"), assertCode("RELEASE_GITHUB_AUTH_REJECTED"));
});
test("existing package privacy and repository link failures have distinct safe error codes", async (t) => {
  const f = await fixture(t);
  for (const visibility of ["public", "internal", undefined]) {
    f.state.packageVisibility = visibility;
    await assert.rejects(packageGate(f.io, f.io.env, "User", "backend", true, "public"), assertCode("RELEASE_PACKAGE_PRIVACY_REJECTED"));
  }
  f.state.packageVisibility = "private"; f.state.packageLinked = false;
  await assert.rejects(packageGate(f.io, f.io.env, "User", "backend", true, "public"), assertCode("RELEASE_PACKAGE_REPOSITORY_REJECTED"));
  f.state.packageLinked = true; f.state.packageRepository = "other-owner/other-repository";
  await assert.rejects(packageGate(f.io, f.io.env, "User", "backend", true, "public"), assertCode("RELEASE_PACKAGE_REPOSITORY_REJECTED"));
});
test("explicit public policy requires exact public metadata and never changes private package visibility", async (t) => {
  const f = await fixture(t);
  for (const visibility of ["private", "internal", undefined, "unknown"]) {
    f.state.packageVisibility = visibility;
    await assert.rejects(packageGate(f.io, f.io.env, "User", "backend", true, "public", "public"), assertCode("RELEASE_PACKAGE_PRIVACY_REJECTED"));
  }
  f.state.packageVisibility = "public";
  await packageGate(f.io, f.io.env, "User", "backend", true, "public", "public");
  assert.ok(f.requests.every(({ settings }) => settings.method === undefined));
  assert.equal(f.commands.length, 0);
});
test("a missing package on the public source stops every registry write even in the third component", async (t) => {
  for (const component of COMPONENTS) {
    const f = await prepared(t);
    f.state.missingPackages.add(component);
    f.commands.length = 0;
    await assert.rejects(publish(options(), f.io), assertCode("RELEASE_PRIVATE_PACKAGE_BOOTSTRAP_REQUIRED"));
    assert.equal(f.published.size, 0);
    assert.equal(f.commands.some(({ args }) => args[0] === "login" || args[0] === "buildx" || args[0] === "image"), false);
    assert.equal((await readdir(path.join(f.root, "release-artifacts"))).includes("release.json"), false);
  }
});
test("registry reads distinguish tag 404 and auth 401; reject index and digest spoofing", async () => {
  const io = { async fetch() { return response({}, 404); } };
  assert.equal(await readManifest(io, "backend", version, "fixture"), null);
  io.fetch = async () => response({}, 401);
  await assert.rejects(readManifest(io, "backend", version, "fixture"), assertCode("RELEASE_REGISTRY_AUTH_REJECTED"));
  io.fetch = async () => response({}, 403);
  await assert.rejects(readManifest(io, "backend", version, "fixture"), assertCode("RELEASE_REGISTRY_AUTH_REJECTED"));
  const item = manifest(ids.backend);
  io.fetch = async () => response(item.raw, 200, { "docker-content-digest": `sha256:${"f".repeat(64)}` });
  await assert.rejects(readManifest(io, "backend", version, "fixture"), assertCode("RELEASE_REGISTRY_DIGEST_MISMATCH"));
  const raw = Buffer.from(JSON.stringify({ schemaVersion: 2, mediaType: "application/vnd.oci.image.index.v1+json", manifests: [] }));
  io.fetch = async () => response(raw, 200, { "docker-content-digest": `sha256:${createHash("sha256").update(raw).digest("hex")}` });
  await assert.rejects(readManifest(io, "backend", version, "fixture"), assertCode("RELEASE_REGISTRY_SINGLE_MANIFEST_REQUIRED"));
  await assert.rejects(readManifest(io, "backend", "latest", "fixture"), assertCode("RELEASE_REGISTRY_REF_REJECTED"));
});
test("registry authentication never follows an untrusted challenge or redirect", async () => {
  for (const status of [302, 401, 403]) {
    const calls = [];
    const io = { async fetch(url, settings) {
      calls.push({ url, settings });
      return response({}, status, { location: "https://untrusted.invalid/steal-token",
        "www-authenticate": 'Bearer realm="https://untrusted.invalid/token",service="ghcr.io"' });
    } };
    await assert.rejects(registryToken(io, env(), "backend"), assertCode("RELEASE_REGISTRY_AUTH_REJECTED"));
    assert.equal(calls.length, 1);
    const target = new URL(calls[0].url);
    assert.equal(target.origin, "https://ghcr.io");
    assert.equal(target.pathname, "/token");
    assert.equal(target.searchParams.get("scope"), `repository:${REPOSITORY}/backend:pull`);
    assert.equal(calls[0].settings.redirect, "error");
    assert.equal(calls[0].url.includes(env().GITHUB_TOKEN), false);
  }
});
test("existing immutable tag contract accepts identical digest/config only", () => {
  const item = manifest(ids.backend);
  validateExisting(item, item, ids.backend);
  assert.throws(() => validateExisting({ ...item, config: ids.frontend }, null, ids.backend), assertCode("RELEASE_SHA_TAG_CONFLICT"));
  assert.throws(() => validateExisting(null, item, ids.backend), assertCode("RELEASE_VERSION_TAG_CONFLICT"));
  assert.throws(() => validateExisting(item, { ...item, digest: `sha256:${"f".repeat(64)}` }, ids.backend), assertCode("RELEASE_VERSION_TAG_CONFLICT"));
});
test("successful publish preflights all tags, uses stdin-only auth, digest pulls and version promotion", async (t) => {
  const f = await prepared(t); f.commands.length = 0; f.requests.length = 0;
  await publish(options(), f.io);
  const files = await readdir(path.join(f.root, "release-artifacts"));
  assert.ok(files.includes("release.json") && files.includes("release.env"));
  const release = JSON.parse(await readFile(path.join(f.root, "release-artifacts/release.json"), "utf8"));
  assert.equal(release.schemaVersion, 2);
  assert.equal(release.visibility, "private");
  assert.equal(release.images.length, 3);
  const environment = await readFile(path.join(f.root, "release-artifacts/release.env"), "utf8");
  assert.equal(environment.trim().split("\n").length, 3);
  assert.ok(environment.trim().split("\n").every((line) => /^(BACKEND|FRONTEND|CADDY)_IMAGE=ghcr\.io\/developer-sw\/jeongeum-band-scheduler\/(backend|frontend|caddy)@sha256:[a-f0-9]{64}$/.test(line)));
  assert.equal(f.commands.filter((item) => item.args[1] === "push").length, 3);
  assert.equal(f.commands.filter((item) => item.args[1] === "pull").length, 3);
  const promotions = f.commands.filter((item) => item.args[1] === "imagetools");
  assert.equal(promotions.length, 3);
  assert.ok(promotions.every((item) => item.args.includes("--prefer-index=false")));
  assert.ok(f.commands.every((item) => !JSON.stringify(item.args).includes(f.io.env.GITHUB_TOKEN)));
  assert.equal((await readdir(f.root)).some((name) => name.startsWith("jeongeum-image-release-")), false);
  assert.equal(JSON.stringify(release).includes("fixture-token"), false);
});
test("explicit public publication succeeds and resumes without overwriting prior version references", async (t) => {
  const f = await prepared(t, { visibility: "public" });
  f.state.packageVisibility = "public";
  const prior = manifest(ids.backend);
  f.registry.set("backend:v1.0.0-rc.1", prior);
  await publish({ ...options(), visibility: "public" }, f.io);
  const release = JSON.parse(await readFile(path.join(f.root, "release-artifacts/release.json"), "utf8"));
  assert.equal(release.visibility, "public");
  assert.equal(release.schemaVersion, 2);
  assert.equal(f.commands.filter(({ args }) => args[1] === "push").length, 3);
  assert.ok(COMPONENTS.every((component) => f.registry.has(`${component}:${version}`)));
  assert.strictEqual(f.registry.get("backend:v1.0.0-rc.1"), prior);
  f.commands.length = 0; f.io.env.GITHUB_RUN_ATTEMPT = "2";
  await publish({ ...options(), visibility: "public" }, f.io);
  assert.equal(f.commands.some(({ args }) => args[1] === "push" || args[1] === "imagetools"), false);
});
test("private remains the default and public selection does not convert existing private packages", async (t) => {
  for (const visibility of ["private", "public"]) {
    const f = await prepared(t, { visibility });
    f.state.packageVisibility = visibility === "private" ? "public" : "private";
    f.commands.length = 0;
    const selected = visibility === "private" ? options() : { ...options(), visibility };
    await assert.rejects(publish(selected, f.io), assertCode("RELEASE_PACKAGE_PRIVACY_REJECTED"));
    assert.equal(f.commands.some(({ args }) => args[0] === "login" || args[0] === "image" || args[0] === "buildx"), false);
    assert.equal(f.published.size, 0);
    assert.ok(f.requests.every(({ settings }) => settings.method === undefined));
  }
});
test("explicit public bootstrap still checks the selected visibility immediately after each SHA push", async (t) => {
  for (const [index, component] of COMPONENTS.entries()) {
    const f = await prepared(t, { visibility: "public" });
    f.state.packageVisibility = "public";
    f.state.missingPackages = new Set(COMPONENTS);
    f.state.packageVisibilityAfterPush[component] = "private";
    f.commands.length = 0;
    await assert.rejects(publish({ ...options(), visibility: "public" }, f.io), assertCode("RELEASE_PACKAGE_PRIVACY_REJECTED"));
    assert.equal(f.commands.filter(({ args }) => args[1] === "push").length, index + 1);
    assert.equal(f.commands.some(({ args }) => args[1] === "imagetools"), false);
    assert.equal((await readdir(path.join(f.root, "release-artifacts"))).includes("release.json"), false);
  }
});
test("a private source can bootstrap missing packages while retaining private linked readback", async (t) => {
  const f = await prepared(t);
  f.state.repositoryVisibility = "private";
  f.state.missingPackages = new Set(COMPONENTS);
  await publish(options(), f.io);
  assert.equal(f.published.size, 3);
  assert.equal((await readdir(path.join(f.root, "release-artifacts"))).includes("release.json"), true);
});
test("publish refreshes registry credentials for later reads after long-running image operations", async (t) => {
  const f = await prepared(t);
  const originalFetch = f.io.fetch;
  let nextToken = 0, unusedToken = null, manifestReads = 0;
  f.io.fetch = async (url, settings) => {
    const parsed = new URL(url);
    if (parsed.hostname === "ghcr.io" && parsed.pathname.includes("/manifests/")) {
      manifestReads++;
      if (unusedToken === null || settings.headers.Authorization !== `Bearer ${unusedToken}`) return response({}, 401);
      unusedToken = null;
    }
    const result = await originalFetch(url, settings);
    if (parsed.hostname === "ghcr.io" && parsed.pathname === "/token") {
      unusedToken = `fixture-short-lived-${++nextToken}`;
      return response({ token: unusedToken });
    }
    return result;
  };
  await publish(options(), f.io);
  assert.ok(manifestReads > COMPONENTS.length * 2);
  assert.equal(nextToken, manifestReads);
  assert.equal((await readdir(path.join(f.root, "release-artifacts"))).includes("release.json"), true);
});
test("a conflict in the third component prevents all registry writes", async (t) => {
  const f = await prepared(t);
  f.registry.set(`caddy:sha-${sourceSha}`, manifest(ids.backend));
  f.commands.length = 0;
  await assert.rejects(publish(options(), f.io), assertCode("RELEASE_SHA_TAG_CONFLICT"));
  assert.equal(f.commands.some((item) => item.args[0] === "login" || item.args[1] === "push"), false);
});
test("partial SHA push failure keeps existing refs and retries the same archive idempotently", async (t) => {
  const f = await prepared(t); f.commands.length = 0; f.state.failPushOnce = "frontend";
  await assert.rejects(publish(options(), f.io), assertCode("RELEASE_PROCESS_FAILED"));
  assert.ok(f.registry.has(`backend:sha-${sourceSha}`));
  assert.equal(f.registry.has(`backend:${version}`), false);
  assert.equal((await readdir(path.join(f.root, "release-artifacts"))).includes("release.json"), false);
  assert.equal((await readdir(f.root)).some((name) => name.startsWith("jeongeum-image-release-")), false);
  f.io.env.GITHUB_RUN_ATTEMPT = "2";
  await publish(options(), f.io);
  assert.equal(f.commands.filter((item) => item.args[1] === "push" && item.args[2].includes("/backend:")).length, 1);
  assert.ok(COMPONENTS.every((component) => f.registry.has(`${component}:${version}`)));
});
test("partial version promotion failure is resumed without overwriting a successful version", async (t) => {
  const f = await prepared(t); f.commands.length = 0; f.state.failPromotionOnce = "frontend";
  await assert.rejects(publish(options(), f.io), assertCode("RELEASE_PROCESS_FAILED"));
  assert.ok(f.registry.has(`backend:${version}`));
  f.io.env.GITHUB_RUN_ATTEMPT = "2";
  await publish(options(), f.io);
  assert.equal(f.commands.filter((item) => item.args[1] === "imagetools" && item.args.some((arg) => arg.includes(`/backend:${version}`))).length, 1);
  assert.equal(f.commands.filter((item) => item.args[1] === "push").length, 3);
});
test("fully completed publication is idempotent and never pushes or promotes again", async (t) => {
  const f = await prepared(t); await publish(options(), f.io);
  f.commands.length = 0; f.io.env.GITHUB_RUN_ATTEMPT = "2";
  await publish(options(), f.io);
  assert.equal(f.commands.some((item) => item.args[1] === "push" || item.args[1] === "imagetools"), false);
});
test("each SHA push stops immediately on public readback before later images or version promotion", async (t) => {
  for (const [index, component] of COMPONENTS.entries()) {
    const f = await prepared(t);
    f.state.packageVisibilityAfterPush[component] = "public";
    f.commands.length = 0;
    await assert.rejects(publish(options(), f.io), assertCode("RELEASE_PACKAGE_PRIVACY_REJECTED"));
    assert.equal(f.commands.filter(({ args }) => args[1] === "push").length, index + 1);
    assert.equal(f.commands.some(({ args }) => args[1] === "imagetools"), false);
    assert.equal(f.registry.has(`${component}:sha-${sourceSha}`), true);
    assert.equal(f.registry.has(`${component}:${version}`), false);
    assert.equal((await readdir(path.join(f.root, "release-artifacts"))).some((file) => file === "release.json" || file === "release.env"), false);
    assert.equal((await readdir(f.root)).some((name) => name.startsWith("jeongeum-image-release-")), false);
  }
});
test("each SHA push stops immediately on unlinked readback and preserves the original candidate", async (t) => {
  for (const [index, component] of COMPONENTS.entries()) {
    const f = await prepared(t);
    const originalCandidate = await candidateFrom(f);
    f.state.packageLinkedAfterPush[component] = false;
    f.commands.length = 0;
    await assert.rejects(publish(options(), f.io), assertCode("RELEASE_PACKAGE_REPOSITORY_REJECTED"));
    assert.equal(f.commands.filter(({ args }) => args[1] === "push").length, index + 1);
    assert.equal(f.commands.some(({ args }) => args[1] === "imagetools"), false);
    assert.equal((await readdir(path.join(f.root, "release-artifacts"))).includes("release.json"), false);
    assert.deepEqual(await candidateFrom(f), originalCandidate);
    assert.equal((await readdir(f.root)).some((name) => name.startsWith("jeongeum-image-release-")), false);
  }
});

const secretFixture = "SENSITIVE_fixture_token_path_and_arguments";
const sampleProcess = { operation: "image_build", component: "backend", phase: "prepare" };

function expectDiagnostic(phase, component, operation, classification, exit = "37", code = "RELEASE_PROCESS_FAILED") {
  return (error) => {
    assert.equal(formatReleaseFailure(error),
      code + " phase=" + phase + " component=" + component + " operation=" + operation + " exit=" + exit + " classification=" + classification);
    return true;
  };
}

test("child failures report the actual phase, operation and component at every command boundary", async (t) => {
  const cases = [
    ["git rev-parse", "checkout_revision"], ["git status", "checkout_status"], ["docker context inspect", "docker_context"],
    ["docker info", "docker_info"], ["docker buildx build", "image_build"], ["docker image inspect", "image_inspect"],
    ["pwsh -NoProfile", "synthetic_qa"], ["docker image save", "archive_save"], ["docker login", "registry_login"],
    ["docker image load", "archive_load"], ["docker image tag", "sha_tag"], ["docker image push", "sha_push"],
    ["docker image pull", "digest_pull"], ["docker buildx imagetools", "version_promote"],
  ];
  const releaseOptions = { ...options(), scope: "backend" };
  for (const [prefix, operation] of cases) {
    const publishing = ["registry_login", "archive_load", "sha_tag", "sha_push", "digest_pull", "version_promote"].includes(operation);
    const phase = publishing ? "publish" : "prepare";
    const components = ["image_build", "image_inspect"].includes(operation) ? COMPONENTS
      : ["archive_save", "archive_load", "sha_tag", "sha_push", "digest_pull", "version_promote"].includes(operation) ? ["backend"] : ["stack"];
    for (const component of components) {
      await t.test([phase, operation, component].join(" "), async (t) => {
        const f = publishing ? await prepared(t, releaseOptions) : await fixture(t);
        const normal = f.io.exec;
        let failed = false;
        f.io.exec = (file, args, settings) => {
          assert.equal(failed, false, "must stop after failed command");
          if ([file, ...args].join(" ").startsWith(prefix + " ") &&
              (!["image_build", "image_inspect"].includes(operation) || args.includes("jeongeum-" + component + ":production-qa"))) {
            failed = true;
            return defaultIo(f.root).exec(process.execPath, ["-e", "console.error(process.argv[1]); process.exitCode=37", secretFixture], settings);
          }
          return normal(file, args, settings);
        };
        await assert.rejects((publishing ? publish : prepare)(releaseOptions, f.io),
          expectDiagnostic(phase, component, operation, "nonzero_exit"));
      });
    }
  }
});

test("only fixed classifications escape the subprocess boundary", async (t) => {
  const f = await fixture(t);
  const real = defaultIo(f.root, { ...process.env, DIAGNOSTIC_FIXTURE: secretFixture });
  const failedGradle = '#16 ERROR: process "/bin/sh -c ./gradlew --no-daemon bootJar && test -s app.jar" did not complete successfully: exit code: 1';
  for (const [operation, component, message, classification] of [
    ["image_build", "backend", "#8 17.3 E: Failed to fetch https://invalid/dists/jammy/InRelease " + secretFixture, "apt_index_failed"],
    ["image_build", "backend", "#8 17.3 E: Failed to fetch https://invalid/pool/a/curl.deb " + secretFixture, "apt_package_download_failed"],
    ["image_build", "backend", "#16 1.0 Exception in thread \"main\" java.io.IOException: Downloading from https://invalid/gradle.zip failed: " + secretFixture + "\n" + failedGradle, "gradle_distribution_download_failed"],
    ["image_build", "backend", "#16 1.0 java.net.UnknownHostException: " + secretFixture + "\n#16 1.0 \tat org.gradle.wrapper.Download.fetch(Source.java:1)\n" + failedGradle, "gradle_distribution_download_failed"],
    ["image_build", "backend", "#16 1.0 Caused by: java.io.IOException: Server returned HTTP response code: 503 for URL: https://invalid/\n#16 1.0  at org.gradle.wrapper.Download.fetch(Source.java:1)\n" + failedGradle, "gradle_distribution_download_failed"],
    ["image_build", "backend", "#16 1.1 Verification of Gradle distribution failed!\n" + failedGradle, "gradle_distribution_invalid"],
    ["image_build", "backend", "#16 6.3   > Could not resolve all files for configuration ':compileClasspath'.\r\n" + failedGradle, "gradle_dependency_resolution_failed"],
    ["image_build", "backend", "#16 8.3 /private/" + secretFixture + ".java:12: error: missing symbol\n" + failedGradle, "gradle_compile_failed"],
    ["image_build", "backend", "#16 1.0 java.io.IOException: Downloading from https://invalid/gradle.zip failed: timeout\n#16 8.3 Test.java:4: error: missing symbol\n" + failedGradle, "gradle_compile_failed"],
    ["image_build", "backend", "#9 8.3 /another/File.java:12: error: unrelated\n#16 1.0 Downloading https://invalid/gradle.zip\n" + failedGradle, "gradle_step_failed"],
    ["image_build", "backend", "#16 8.3 /private/A.java:12: error: ignored in canceled vertex\n#16 CANCELED", "nonzero_exit"],
    ["image_build", "backend", "#12 0.5 E: Failed to fetch https://invalid/" + secretFixture, "apt_fetch_failed"],
    ["image_build", "backend", "#12 0.5 E: Version '21.0.13.1+2-1~22.04.1' for 'openjdk-21-jdk-headless' was not found", "jdk_version_not_found"],
    ["image_build", "backend", "#12 0.5 E: Unable to locate package openjdk-21-jdk-headless", "jdk_not_located"],
    ["image_build", "backend", "158.3 E: Unable to correct problems, you have held broken packages.", "apt_dependencies_unsatisfied"],
    ["image_build", "backend", "#4 RUN echo E: Unable to locate package openjdk-21-jdk-headless", "nonzero_exit"],
    ["image_build", "frontend", "E: Failed to fetch https://invalid/" + secretFixture, "nonzero_exit"],
    ["image_build", "backend", "W: Failed to fetch https://invalid/" + secretFixture, "nonzero_exit"],
    ["synthetic_qa", "stack", "Production QA failed: QA_HTTP_PHASE_FAILED. See the private QA directory.", "qa_http_failed"],
    ["synthetic_qa", "stack", "Production QA failed: QA_PROCESS_EXIT_FAILED. See the private QA directory.", "qa_child_failed"],
    ["synthetic_qa", "stack", "Production QA failed: QA_" + secretFixture + ". See the private QA directory.", "nonzero_exit"],
  ]) {
    const program = "process.stdin.resume(); console.log(process.env.DIAGNOSTIC_FIXTURE); console.error(process.cwd()); " +
      (operation === "synthetic_qa" ? "console.log" : "console.error") + "(process.argv[1]); process.exitCode=37";
    await assert.rejects(real.exec(process.execPath, ["-e", program, message], { phase: "prepare", operation, component, input: secretFixture }),
      expectDiagnostic("prepare", component, operation, classification));
  }
  assert.equal(formatReleaseFailure(Object.assign(new Error(secretFixture), { releaseCode: "RELEASE_SECRET", diagnostic: secretFixture })),
    "RELEASE_UNEXPECTED_FAILURE");
  await assert.rejects(real.exec(secretFixture, [], sampleProcess),
    expectDiagnostic("prepare", "backend", "image_build", "start_failed", "none", "RELEASE_PROCESS_START_FAILED"));
  await assert.rejects(real.exec(process.execPath, ["-e", "setInterval(()=>{}, 1000)"], { ...sampleProcess, timeout: 50 }),
    expectDiagnostic("prepare", "backend", "image_build", "timeout", "none", "RELEASE_PROCESS_TIMEOUT"));
  await assert.rejects(real.exec(process.execPath, ["-e", "process.stdout.write('x'.repeat(8388609))"], sampleProcess),
    expectDiagnostic("prepare", "backend", "image_build", "stdout_limit", "0"));
  if (process.platform !== "win32") {
    await assert.rejects(real.exec(process.execPath, ["-e", "process.kill(process.pid, 'SIGTERM')"], sampleProcess),
      expectDiagnostic("prepare", "backend", "image_build", "signal", "none"));
  }
});

test("Linux CLI emits only the fixed diagnostic line when the checkout subprocess fails", { skip: process.platform !== "linux" }, async (t) => {
  const f = await fixture(t);
  const git = path.join(f.root, "git");
  await writeFile(git, "#!/bin/sh\necho '$SENSITIVE_fixture_stdout'\necho '$SENSITIVE_fixture_stderr' >&2\nexit 73\n", { mode: 0o700 });
  const cli = fileURLToPath(new URL("./production-image-release.mjs", import.meta.url));
  const result = spawnSync(process.execPath, [cli, "prepare", "--version", version, "--directory", "release-artifacts"],
    { env: { ...env(), PATH: f.root }, encoding: "utf8" });
  assert.equal(result.status, 1);
  assert.equal(result.stdout, "");
  assert.equal(result.stderr, "RELEASE_PROCESS_FAILED phase=prepare component=stack operation=checkout_revision exit=73 classification=nonzero_exit\n");
});
