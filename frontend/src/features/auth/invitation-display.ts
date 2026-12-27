import type { RosterEntry } from "@/features/directory/types";
import type { Invitation, IssuedInvitation } from "./types";

/** The two queries may describe different commits. Restrict presentation by explicit IDs only. */
export function invitationDisplay(roster: RosterEntry[], records: Invitation[], issued: IssuedInvitation | null, asOf: number) {
  const bound = new Map(roster.map((entry) => [entry.id, entry]));
  const departed = new Set(roster.filter((entry) => entry.accountStatus === "WITHDRAWN").map((entry) => entry.userId));
  const unavailable = new Set(records.filter((row) => row.recipientWithdrawn || row.usedBy || row.status === "USED")
    .map((row) => row.rosterEntryId));
  const pendingRoster = roster.filter((entry) => entry.userId === null && entry.accountStatus === null && !unavailable.has(entry.id));
  const eligible = new Set(pendingRoster.map((entry) => entry.id));
  let nextExpiry = Infinity;
  const items = records.map((record) => {
    const expires = Date.parse(record.expiresAt);
    const row = record.status === "AVAILABLE" && !(expires > asOf)
      ? { ...record, status: "EXPIRED" as const } : record;
    if (row.status === "AVAILABLE") nextExpiry = Math.min(nextExpiry, expires);
    const entry = row.rosterEntryId ? bound.get(row.rosterEntryId) : undefined;
    const withdrawn = row.recipientWithdrawn || entry?.accountStatus === "WITHDRAWN" || Boolean(row.usedBy && departed.has(row.usedBy));
    const manageable = !withdrawn && !row.usedBy && (!row.rosterEntryId || eligible.has(row.rosterEntryId))
      && (row.status === "AVAILABLE" || row.status === "EXPIRED");
    const recipientName = withdrawn ? "탈퇴 회원" : manageable && row.status === "AVAILABLE"
      ? (entry?.name ?? row.recipientName) : "종료된 초대";
    return { ...row, recipientName, withdrawn, manageable };
  });
  const current = issued && items.find((item) => item.id === issued.id && item.rosterEntryId === issued.rosterEntryId
    && item.status === "AVAILABLE" && item.manageable);
  return { items, pendingRoster, nextExpiry, visible: current && issued && Date.parse(issued.expiresAt) > asOf ? { ...issued, recipientName: current.recipientName } : null };
}
