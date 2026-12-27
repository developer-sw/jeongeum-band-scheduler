import type { QueryClient } from "@tanstack/react-query";
import type { Member } from "./types";

export const memberQueryKey = ["auth", "me"] as const;

export function clearAccountData(client: QueryClient) {
  // Removing a query cancels its pending work. Leave the observed identity query mounted.
  client.removeQueries({ predicate: (query) => !(query.queryKey.length === 2 && query.queryKey[0] === "auth" && query.queryKey[1] === "me") });
  client.getMutationCache().clear();
}

export async function replaceSessionCache(client: QueryClient, member: Member | null) {
  const canceled = client.cancelQueries();
  clearAccountData(client);
  client.setQueryData(memberQueryKey, member);
  await canceled;
}
