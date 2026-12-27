"use client";

import { useEffect } from "react";
import { useSession } from "@/features/auth/session-provider";
import { getPushDevices } from "./api";
import { pushWorker, rememberPushBinding, withBrowserLock, workerBinding } from "./browser";
import { restorePendingPushClick, watchPushClicks } from "./click-navigation";

/** Existing browser binding is never silently assigned to a new account. */
export function PushSessionBoundary() {
  const { member, loading } = useSession();
  const memberId = member?.id ?? null;
  useEffect(() => {
    if (loading) return;
    rememberPushBinding(null);
    if (!memberId) return;
    const controller = new AbortController();
    // A prepared binding is briefly absent from the server list. Never clear it mid-confirmation.
    void withBrowserLock(async () => {
      const registration = await pushWorker();
      if (!registration || controller.signal.aborted) return;
      const binding = await workerBinding(registration, "READ");
      if (!binding || controller.signal.aborted) return;
      const list = await getPushDevices(controller.signal);
      if (controller.signal.aborted) return;
      if (list.subscriptions.some((device) => device.active && device.currentDevice && device.id === binding.subscriptionId && device.bindingVersion === binding.bindingVersion)) {
        rememberPushBinding(binding);
        await restorePendingPushClick(controller.signal);
      } else {
        await workerBinding(registration, null, binding);
      }
    }).catch(() => { /* An anonymous or stale tab cannot delete another session's binding. */ });
    return () => { controller.abort(); rememberPushBinding(null); };
  }, [memberId, loading]);
  useEffect(() => {
    if (loading || !memberId) return;
    const controller = new AbortController();
    let running = false;
    let again = false;
    const recover = async () => {
      if (controller.signal.aborted) return;
      if (running) { again = true; return; }
      running = true;
      try {
        do {
          again = false;
          await withBrowserLock(() => restorePendingPushClick(controller.signal));
        } while (again && !controller.signal.aborted);
      } catch { /* Native click navigation remains available when recovery cannot read storage. */ }
      finally { running = false; }
    };
    const unsubscribe = watchPushClicks(() => { void recover(); });
    return () => { controller.abort(); unsubscribe(); };
  }, [memberId, loading]);
  return null;
}
