import { ApiError, captureApiSession, currentApiActor } from "@/lib/api/client";
import { requestProof, validPushDevice } from "./api";
import { rememberPushBinding, withBrowserLock, workerBinding } from "./browser";
import type { PushBinding, PushRegistration } from "./types";

export const proofLifetime = 120_000;
const held = () => new ApiError(409, "PUSH_PROOF_REQUIRED", "");
const samePlan = (current: PushBinding | null, plan: PushBinding) =>
  current?.subscriptionId === plan.subscriptionId && current.bindingVersion === plan.bindingVersion;
function checkPlan(value: unknown): PushBinding {
  const plan = value as Partial<PushBinding> | null;
  if (typeof plan?.subscriptionId !== "string" || !/^[1-9]\d*$/.test(plan.subscriptionId) || plan.bindingVersion !== "0") throw held();
  return { subscriptionId: plan.subscriptionId, bindingVersion: plan.bindingVersion };
}

// No service worker broadcast or persistent receipt. A visible, still-open settings tab
// must own this port. A packet can get here before the provider's HTTP response.
function listen(worker: ServiceWorker, flow: string, signal: AbortSignal) {
  const channel = new MessageChannel();
  const port = channel.port1;
  let armed = false;
  let deliver!: (receipt: string) => void;
  const delivery = new Promise<string>((resolve) => { deliver = resolve; });
  let detach: () => void;
  const ready = new Promise<void>((resolve, reject) => {
    const timer = setTimeout(() => reject(held()), 5000);
    const abort = () => { clearTimeout(timer); reject(held()); deliver(""); };
    signal.addEventListener("abort", abort, { once: true });
    detach = () => { clearTimeout(timer); signal.removeEventListener("abort", abort); port.onmessage = null; };
    port.onmessage = ({ data }) => {
      if (signal.aborted) return;
      clearTimeout(timer);
      if (!armed) {
        if (data?.armed !== true) { reject(held()); return; }
        armed = true;
        resolve();
      } else if (typeof data?.receipt === "string" && /^[A-Za-z0-9_-]{43}$/.test(data.receipt)) {
        deliver(data.receipt);
        port.close();
      }
    };
    worker.postMessage({ type: "ARM_PROOF", flow }, [channel.port2]);
  });
  return { ready, delivery, close() { detach(); port.postMessage("CANCEL"); port.close(); } };
}

export async function offerConfirmation(registration: ServiceWorkerRegistration, device: PushRegistration, signal: AbortSignal) {
  const checkSession = captureApiSession();
  const worker = registration.active;
  if (!worker || !navigator.locks || !currentApiActor()) throw held();
  const check = (signal: AbortSignal) => {
    checkSession(signal);
    if (registration.active !== worker || document.visibilityState !== "visible" ||
        window.location.pathname !== "/notifications/settings" || Notification.permission !== "granted") throw held();
  };
  const verify = async (signal: AbortSignal) => {
    check(signal);
    const data = (await registration.pushManager.getSubscription())?.toJSON();
    check(signal);
    if (data?.endpoint !== device.endpoint || data.keys?.p256dh !== device.keys.p256dh || data.keys?.auth !== device.keys.auth) throw held();
  };
  await verify(signal);
  if (await requestProof(crypto.randomUUID(), { operation: "eligible", device }, signal) !== "AVAILABLE") throw held();
  check(signal);

  // Each explicit request creates a new tab-local flow. Nothing is sent by an offer.
  return () => {
    const flow = crypto.randomUUID();
    const controller = new AbortController();
    const { signal } = controller;
    const deadline = performance.now() + proofLifetime;
    let started = false;
    let plan: PushBinding | null = null;
    let submitting = false;
    let submitted = false;
    function fresh() {
      check(signal);
      if (performance.now() >= deadline) throw held();
    }
    async function receive() {
      if (started) throw held();
      started = true;
      await verify(signal);
      if (await workerBinding(registration, "READ")) throw held();
      fresh();
      const channel = listen(worker!, flow, signal);
      try {
        await channel.ready;
        await verify(signal);
        fresh();
        if (await requestProof(flow, { operation: "start", device, accept: true }, signal) !== "WAITING") throw held();
        const receipt = await channel.delivery;
        await verify(signal);
        fresh();
        plan = checkPlan(await requestProof(flow, { operation: "received", device, receipt }, signal));
        fresh();
      } finally { channel.close(); }
    }
    function cancel() {
      if (signal.aborted) return;
      controller.abort();
      if (!started || submitted) return;
      try {
        checkSession();
        void requestProof(flow, { operation: "cancel" }).catch(() => { /* The server deadline still applies. */ });
      } catch { /* Do not send a cancellation as a different user. */ }
    }
    async function save(expected: PushBinding) {
      const existing = await workerBinding(registration, "READ");
      check(signal);
      if (!existing) await workerBinding(registration, expected, null);
      if (!samePlan(await workerBinding(registration, "READ"), expected)) throw held();
    }
    async function confirm() {
      const expected = plan;
      if (!expected || submitting || submitted) throw held();
      submitting = true;
      try {
        await withBrowserLock(async (exclusive) => {
          if (!exclusive) throw held();
          await verify(signal);
          fresh();
          let preparing = false;
          try {
            try { await save(expected); }
            catch { throw new ApiError(0, "PROOF_STORAGE", ""); }
            await verify(signal);
            fresh();
            preparing = true;
            const result = await requestProof(flow, {
              operation: "confirm", device, planned: expected.subscriptionId, accept: true,
            }, signal, () => {
              fresh();
              submitted = true;
            });
            if (!validPushDevice(result) || !result.active || !result.currentDevice ||
                result.id !== expected.subscriptionId || result.bindingVersion !== expected.bindingVersion) throw held();
            await verify(signal);
            if (!samePlan(await workerBinding(registration, "READ"), expected)) throw held();
            check(signal);
            rememberPushBinding(expected);
          } catch (error) {
            // Once fetch was attempted, even a network error cannot prove non-delivery.
            if (submitted) throw new ApiError(0, "PROOF_RECOVERY", "");
            const cleanup = workerBinding(registration, null, expected);
            if (preparing) {
              // Only retry manually after removing our own plan under the same browser lock.
              await cleanup;
              await verify(signal);
              fresh();
              throw new ApiError(0, "PROOF_NOT_SENT", "");
            }
            await cleanup.catch(() => {});
            throw error;
          }
        });
      } finally { submitting = false; }
    }
    async function recover() {
      const expected = plan;
      if (!submitted || !expected || submitting) throw held();
      await withBrowserLock(async (exclusive) => {
        if (!exclusive) throw held();
        await verify(signal);
        const result = await requestProof(flow, { operation: "recover", device, planned: expected.subscriptionId }, signal);
        if (!samePlan(checkPlan(result), expected)) throw held();
        await verify(signal);
        await save(expected);
        await verify(signal);
        rememberPushBinding(expected);
      });
    }
    return { receive, confirm, recover, cancel };
  };
}

export type ConfirmationOffer = Awaited<ReturnType<typeof offerConfirmation>>;
