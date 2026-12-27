import { createElement } from "react";
import { renderToStaticMarkup } from "react-dom/server";
import { afterEach, describe, expect, it, vi } from "vitest";
import { ApiError, bindApiActor, resetApiSession } from "@/lib/api/client";
import { enableCurrentDevice, rememberPushBinding } from "./browser";
import { offerConfirmation, proofLifetime } from "./confirmation";
import { ConfirmationPanel } from "./confirmation-panel";
import { PushSettingsLink } from "./settings-link";
import type { PushBinding } from "./types";

const meta = { serverTime: "2026-12-20T03:00:00Z", timeZone: "Asia/Seoul" };
const key = Buffer.from([4, ...new Array(64).fill(1)]).toString("base64url");
const device = { endpoint: "https://push.example.invalid/synthetic", keys: { p256dh: "public", auth: "test" }, deviceName: "가상" };
const plan = { subscriptionId: "10", bindingVersion: "0" };
const result = { id: plan.subscriptionId, bindingVersion: "0", active: true, currentDevice: true, deviceName: "가상", createdAt: meta.serverTime, updatedAt: meta.serverTime };

afterEach(() => { rememberPushBinding(null); bindApiActor(null); resetApiSession(); });
function fixture() {
  bindApiActor("44");
  const state = {
    current: null as PushBinding | null,
    held: false,
    blocked: false,
    lost: false,
    offlineAfterConfirm: false,
    beforeCsrf: undefined as (() => void) | undefined,
    active: 0,
    statusZeroAfterConfirm: false,
    rejectConfirm: false,
    same: true,
    offered: true,
    recover: plan,
    requested: [] as string[],
  };
  const incoming: MessagePort[] = [];
  function postMessage(message: { type: string; expected?: PushBinding; binding?: PushBinding }, [port]: MessagePort[]) {
    if (message.type === "ARM_PROOF") {
      port.postMessage({ armed: true });
      incoming.push(port);
      if (!state.held) port.postMessage({ receipt: "v".repeat(43) });
      return;
    }
    let ok = true;
    if (message.type === "COMPARE_PUSH_BINDING") {
      ok = !state.blocked && message.expected?.subscriptionId === state.current?.subscriptionId && message.expected?.bindingVersion === state.current?.bindingVersion;
      if (ok) state.current = message.binding ?? null;
    }
    port.postMessage({ ok, binding: state.current });
    port.close();
  }
  const origin = "https://jeongeum.example";
  const registration = {
    active: { scriptURL: origin + "/push-sw.js", state: "activated", postMessage },
    update: async () => undefined,
    pushManager: { getSubscription: async () => state.same ? { toJSON: () => device } : null },
  } as unknown as ServiceWorkerRegistration;
  vi.stubGlobal("document", { visibilityState: "visible" });
  vi.stubGlobal("window", { location: { origin, pathname: "/notifications/settings" }, Notification: {}, isSecureContext: true, PushManager: {}, matchMedia: () => ({ matches: false }) });
  vi.stubGlobal("Notification", { permission: "granted" });
  vi.stubGlobal("navigator", {
    locks: { request: (_key: string, _opts: unknown, work: (value: object) => unknown) => work({}) },
    serviceWorker: { register: async () => registration }, onLine: true,
  });
  const response = (data: unknown, status = 200) => Response.json({ data, meta }, { status });
  const denied = () => Response.json({ error: { code: "PUSH_PROOF_REQUIRED" } }, { status: 409 });
  vi.stubGlobal("fetch", async (path: string, options: RequestInit) => {
    if (path.endsWith("/csrf")) state.beforeCsrf?.();
    if (path.endsWith("/csrf")) return response({ headerName: "X-CSRF-TOKEN", token: "test" });
    const operation = path.split("/").at(-1)!;
    const body = JSON.parse(String(options.body));
    state.requested.push(operation);
    expect(body.receipt !== undefined).toBe(operation === "received");
    expect(new Headers(options.headers).get("X-Jeongeum-Actor")).toBe("44");
    switch (operation) {
      case "push-subscriptions": return denied();
      case "eligible": return state.offered ? response("AVAILABLE") : denied();
      case "start": return response("WAITING", 202);
      case "received": return response(plan);
      case "confirm": {
        expect(body.accept).toBe(true);
        expect(state.current).toEqual(plan);
        if (state.rejectConfirm) return denied();
        state.active += 1;
        if (state.statusZeroAfterConfirm) throw new ApiError(0, "OFFLINE", "");
        if (state.lost) state.current = null;
        if (state.offlineAfterConfirm) throw new TypeError("offline");
        return response(result, 201);
      }
      case "recover": return response(state.recover);
      case "cancel": return response("CLOSED");
      default: throw new Error("Unexpected call");
    }
  });
  return {
    state, incoming, registration,
    offer: () => offerConfirmation(registration, device, new AbortController().signal),
  };
}

describe("Explicit verification before first subscription activation", () => {
  it("opens the settings document with a native link so the worker sees the same route", () => {
    const link = PushSettingsLink({ children: "알림 설정", className: "settings", current: true });
    expect(link.type).toBe("a");
    expect(link.props.href).toBe("/notifications/settings");
    expect(link.props.onClick).toBeUndefined();
    expect(link.props["aria-current"]).toBe("page");
  });
  it("makes no verification call by default and suppresses the offer for a retained address", async () => {
    const f = fixture();
    const held = { code: "PUSH_PROOF_REQUIRED" };
    await expect(enableCurrentDevice(key, device.deviceName)).rejects.toMatchObject(held);
    expect(f.state.requested).toEqual(["push-subscriptions"]);
    f.state.offered = false;
    const offered = vi.fn();
    await expect(enableCurrentDevice(key, device.deviceName, undefined, async () => offered(await f.offer()))).rejects.toMatchObject(held);
    expect(offered).not.toHaveBeenCalled();
    expect(f.state.requested).toEqual(["push-subscriptions", "push-subscriptions", "eligible"]);
  });
  it("warns before sending and separates receipt from an explicit, single activation", async () => {
    const f = fixture();
    const offer = await f.offer();
    const html = renderToStaticMarkup(createElement(ConfirmationPanel, { offer, onFinish: vi.fn() }));
    expect(html).toContain("공유 기기나 잠금 화면에 앱 이름과 도착 시각");
    expect(html).toContain("확인 알림 1건 받기");
    expect(html).not.toContain("이 기기 연결 확정");
    expect(html).not.toContain(device.endpoint);
    const active = offer();
    await expect(active.confirm()).rejects.toMatchObject({ status: 409 });
    expect(f.state.requested).toEqual(["eligible"]);
    await active.receive();
    expect(f.state.requested).toEqual(["eligible", "start", "received"]);
    expect(f.state.current).toBeNull();
    const answers = await Promise.allSettled([active.confirm(), active.confirm()]);
    expect(answers.map(answer => answer.status)).toEqual(["fulfilled", "rejected"]);
    expect(f.state.current).toEqual(plan);
    expect(f.state.requested.filter(op => op === "confirm")).toHaveLength(1);
    active.cancel();
  });
  it("never confirms mere provider acceptance or reuses a cancelled delivery in a later request", async () => {
    const f = fixture();
    f.state.held = true;
    const offer = await f.offer();
    const first = offer();
    const outcome = expect(first.receive()).rejects.toBeDefined();
    await vi.waitFor(() => expect(f.state.requested).toContain("start"));
    await expect(first.confirm()).rejects.toMatchObject({ status: 409 });
    first.cancel();
    await outcome;
    const second = offer();
    const next = second.receive();
    await vi.waitFor(() => expect(f.incoming).toHaveLength(2));
    f.incoming[0].postMessage({ receipt: "x".repeat(43) });
    await expect(second.confirm()).rejects.toMatchObject({ status: 409 });
    f.incoming[1].postMessage({ receipt: "v".repeat(43) });
    await next;
    expect(f.state.requested.filter(op => op === "received")).toHaveLength(1);
    expect(f.state.requested).not.toContain("confirm");
    second.cancel();
  });
  it.each(["session", "subscription", "hidden", "worker", "expired", "other binding"])("preserves existing state if the request changes before confirm (%s)", async (change) => {
    const f = fixture();
    const active = (await f.offer())();
    await active.receive();
    if (change === "session") bindApiActor("45");
    if (change === "subscription") f.state.same = false;
    if (change === "hidden") Object.assign(document, { visibilityState: "hidden" });
    if (change === "worker") Object.assign(f.registration, { active: null });
    if (change === "expired") vi.spyOn(performance, "now").mockReturnValue(performance.now() + proofLifetime);
    if (change === "other binding") f.state.current = { ...plan, subscriptionId: "111" };
    const before = f.state.current;
    await expect(active.confirm()).rejects.toBeDefined();
    expect(f.state.requested).not.toContain("confirm");
    expect(f.state.current).toEqual(before);
    active.cancel();
  });
  it("refuses to activate after a failed local write and permits an explicit retry before expiry", async () => {
    const f = fixture();
    const active = (await f.offer())();
    await active.receive();
    f.state.blocked = true;
    await expect(active.confirm()).rejects.toMatchObject({ code: "PROOF_STORAGE" });
    expect(f.state.requested).not.toContain("confirm");
    expect(f.state.current).toBeNull();
    f.state.blocked = false;
    await active.confirm();
    expect(f.state.current).toEqual(plan);
    active.cancel();
  });
  it.each(["offline", "csrf"])("removes only the unsent plan and allows manual confirm after %s", async (failure) => {
    const f = fixture();
    const active = (await f.offer())();
    await active.receive();
    if (failure === "offline") Object.assign(navigator, { onLine: false });
    else f.state.beforeCsrf = () => { throw new TypeError("CSRF unavailable"); };
    const code = await active.confirm().catch((error: unknown) => error instanceof ApiError ? error.code : "unknown");
    expect({
      code, binding: Boolean(f.state.current), active: f.state.active,
      posts: f.state.requested.filter(op => op === "confirm").length,
    }).toEqual({ code: "PROOF_NOT_SENT", binding: false, active: 0, posts: 0 });
    Object.assign(navigator, { onLine: true });
    f.state.beforeCsrf = undefined;
    expect(f.state.requested).toEqual(["eligible", "start", "received"]);
    await active.confirm();
    expect(f.state.requested).toEqual(["eligible", "start", "received", "confirm"]);
    expect(f.state.active).toBe(1);
    expect(f.state.current).toEqual(plan);
    active.cancel();
  });
  it.each(["session", "account", "subscription", "hidden", "worker", "other binding"])("stops when %s changes during failed preparation", async (change) => {
    const f = fixture();
    const active = (await f.offer())();
    await active.receive();
    const other = { ...plan, bindingVersion: "1" };
    f.state.beforeCsrf = () => {
      if (change === "session") resetApiSession();
      if (change === "account") bindApiActor("45");
      if (change === "subscription") f.state.same = false;
      if (change === "hidden") Object.assign(document, { visibilityState: "hidden" });
      if (change === "worker") Object.assign(f.registration, { active: null });
      if (change === "other binding") f.state.current = other;
      throw new TypeError("CSRF unavailable");
    };
    const failure = await active.confirm().catch((error: unknown) => error);
    expect(failure).toBeInstanceOf(Error);
    expect(failure).not.toMatchObject({ code: "PROOF_NOT_SENT" });
    expect(failure).not.toMatchObject({ code: "PROOF_RECOVERY" });
    expect(f.state.current).toEqual(change === "other binding" ? other : change === "worker" ? plan : null);
    expect(f.state.requested).not.toContain("confirm");
    expect(f.state.active).toBe(0);
    active.cancel();
  });
  it("never renews the deadline when preparation fails just before expiry", async () => {
    const f = fixture();
    const now = vi.spyOn(performance, "now").mockReturnValue(0);
    const active = (await f.offer())();
    await active.receive();
    now.mockReturnValue(proofLifetime - 1);
    Object.assign(navigator, { onLine: false });
    await expect(active.confirm()).rejects.toMatchObject({ code: "PROOF_NOT_SENT" });
    Object.assign(navigator, { onLine: true });
    now.mockReturnValue(proofLifetime);
    await expect(active.confirm()).rejects.toMatchObject({ code: "PUSH_PROOF_REQUIRED" });
    expect(f.state.current).toBeNull();
    expect(f.state.requested).toEqual(["eligible", "start", "received"]);
    active.cancel();
  });
  it("does not retry or discard a binding after a rejected confirmation POST", async () => {
    const f = fixture();
    const active = (await f.offer())();
    await active.receive();
    f.state.rejectConfirm = true;
    await expect(active.confirm()).rejects.toMatchObject({ code: "PROOF_RECOVERY" });
    expect(f.state.current).toEqual(plan);
    await expect(active.confirm()).rejects.toBeDefined();
    expect(f.state.requested.filter(op => op === "confirm")).toHaveLength(1);
    expect(f.state.active).toBe(0);
    active.cancel();
  });
  it.each(["storage", "response", "status zero"])("repairs only the same binding after lost %s without a second activation", async (loss) => {
    const f = fixture();
    const active = (await f.offer())();
    await active.receive();
    f.state.lost = loss === "storage";
    f.state.offlineAfterConfirm = loss === "response";
    f.state.statusZeroAfterConfirm = loss === "status zero";
    await expect(active.confirm()).rejects.toMatchObject({ code: "PROOF_RECOVERY" });
    const previous = f.state.current;
    f.state.recover = { ...plan, subscriptionId: "22" };
    await expect(active.recover()).rejects.toBeDefined();
    expect(f.state.current).toEqual(previous);
    f.state.recover = plan;
    await active.recover();
    await expect(active.confirm()).rejects.toBeDefined();
    expect(f.state.current).toEqual(plan);
    expect(f.state.requested.filter(op => op === "confirm")).toHaveLength(1);
    expect(f.state.active).toBe(1);
    expect(f.state.requested.filter(op => op === "start")).toHaveLength(1);
    active.cancel();
  });
});
