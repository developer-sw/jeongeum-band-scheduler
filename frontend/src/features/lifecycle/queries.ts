import type { QueryClient, QueryKey } from "@tanstack/react-query";
import { memberQueryKey } from "@/features/auth/session-cache";

const containsIdentity = (key: QueryKey) =>
  key[0] === "admin" && ["members", "roster", "invitations"].includes(String(key[1]))
  || key[0] === "directory" && key[2] === "team";

export async function refreshLifecycle(client: QueryClient) {
  // Reset discards names even on a failed fetch. Each active query should be fetched only once.
  await Promise.all([
    client.resetQueries({ predicate: ({ queryKey }) => containsIdentity(queryKey) }, { cancelRefetch: true }),
    client.invalidateQueries({ predicate: ({ queryKey }) => !containsIdentity(queryKey)
      && ["admin", "directory", "reservations", "exchanges", "notifications", "push"].includes(String(queryKey[0])) }),
    client.invalidateQueries({ queryKey: memberQueryKey }),
  ]);
}
