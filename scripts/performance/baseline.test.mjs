import test from "node:test";
import assert from "node:assert/strict";
import { categorize, dayAfter, requireFixtureVersion, seedBookings, summarize, trialPlan } from "./baseline.mjs";

const dates = Array.from({ length: 31 }, (_, i) => dayAfter("2026-12-01", i));
const blocks = Array.from({ length: 22 }, (_, i) => "B" + String(i + 1).padStart(2, "0"));
const teams = Array.from({ length: 10 }, (_, i) => String(i + 1));

test("the fixture requires exactly Flyway V14", () => {
  requireFixtureVersion("14");
  for (const version of ["", "13", "15", "140"]) {
    assert.throws(() => requireFixtureVersion(version), /Expected Flyway V14/);
  }
});

test("six seed cancellations send only the booked version and distinct idempotency keys", async () => {
  const keys = new Set();
  const client = {
    async call(method, path, body, key) {
      if (path.endsWith("/cancel")) {
        assert.equal(method, "POST");
        assert.equal(path, "/api/v1/reservations/42/cancel");
        assert.deepEqual(body, { expectedVersion: 7 });
        assert.ok(key);
        keys.add(key);
        return { status: 200, data: { status: "CANCELED" } };
      }
      return { status: method === "PATCH" ? 200 : 201, data: { id: "42", version: "7" } };
    },
  };
  await seedBookings(Array(39).fill(client), client, teams, dates, blocks);
  assert.equal(keys.size, 6);
});

test("a cold-date burst requires the requested date to be open for every reader", () => {
  const lanes = trialPlan("opening", 5, dates, blocks, teams, false);
  assert.equal(lanes.length, 5);
  const op = { read: true, date: dates[30], days: 1, requireOpen: true };
  for (const lane of lanes) assert.deepEqual(lane, [op]);
  const response = (date, openingStatus) => ({ status: 200, data: { days: [{ date, openingStatus }] } });
  assert.equal(categorize(response(dates[30], "OPEN"), op), "read");
  assert.equal(categorize(response(dates[30], "PREPARING"), op), "unexpected");
  assert.equal(categorize(response(dates[0], "OPEN"), op), "unexpected");
});

test("read workloads preserve closed concurrency and inclusive date widths", () => {
  const plan = trialPlan("read31", 30, dates, blocks, teams, false);
  assert.equal(plan.length, 30);
  assert.ok(plan.every((lane) => lane.length === 80 && lane.every((op) => op.days === 31)));
  assert.equal(dayAfter("2026-12-31", 1), "2027-01-01");
});

test("clean writes use unique slots and valid membership at every concurrency", () => {
  for (const count of [1, 5, 10, 30]) {
    for (const name of ["team", "personal"]) {
      const writes = trialPlan(name, count, dates, blocks, teams, false).flat();
      assert.equal(writes.length, 117);
      assert.equal(new Set(writes.map((op) => op.body.date + op.body.blockCode)).size, 117);
      for (const op of writes) {
        if (name === "team") assert.equal(op.body.teamId, teams[op.account % teams.length]);
        assert.equal(op.mayConflict, false);
      }
    }
  }
});

test("mixed workload and intentional replay preserve the requested logical counts", () => {
  const mixed = trialPlan("mixed", 30, dates, blocks, teams, false).flat();
  assert.equal(mixed.filter((op) => op.read).length, 120);
  assert.equal(mixed.filter((op) => op.body).length, 30);
  assert.equal(new Set(mixed.map((op) => op.date ?? op.body.date)).size, 1);
  const lane = trialPlan("distinct", 5, dates, blocks, teams, false)[0];
  assert.equal(lane[0].key, lane[1].key);
  assert.deepEqual(lane[0].body, lane[1].body);
  assert.equal(categorize({status: 201, data: { id: "1" }}, lane[1]), "replay");
});

test("only expected reservation conflicts count separately and empty quantiles are null", () => {
  const operation = { mayConflict: true, body: {} };
  assert.equal(categorize({ status: 409, code: "RESERVATION_CONFLICT" }, operation), "conflict");
  assert.equal(categorize({ status: 409, code: "DAILY_LIMIT_EXCEEDED" }, operation), "unexpected");
  assert.equal(categorize({ status: 500 }, operation), "unexpected");
  assert.equal(summarize([]).p99, null);
  assert.equal(summarize([4, 1, 3, 2].map((ms) => ({ ms, bytes: 2 }))).p95, 4);
});
