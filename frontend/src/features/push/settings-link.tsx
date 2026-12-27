import type { ReactNode } from "react";

export const pushSettingsPath = "/notifications/settings";

// WindowClient.url can stay at the initial document after client-side routing.
// Enter the settings document directly so the worker can enforce its exact path.
export function PushSettingsLink({ children, className, current }: {
  children: ReactNode; className: string; current?: boolean;
}) {
  return <a href={pushSettingsPath} className={className} aria-current={current ? "page" : undefined}>{children}</a>;
}
