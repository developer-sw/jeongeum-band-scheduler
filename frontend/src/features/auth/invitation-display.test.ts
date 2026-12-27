import { describe, expect, it } from "vitest";
import type { RosterEntry } from "@/features/directory/types";
import { invitationDisplay } from "./invitation-display";
import type { Invitation, IssuedInvitation } from "./types";

const entry: RosterEntry = { id: "11", version: 1, name: "PRIV-INV-roster", userId: null, loginId: null,
  displayName: null, accountStatus: null, signupGlobalRole: "GLOBAL_ADMIN", leaderTeams: [] };
const row: Invitation = { id: "12", rosterEntryId: "11", usedBy: null, recipientName: "PRIV-INV-display",
  status: "AVAILABLE", createdAt: "2026-10-19T00:00:00Z", expiresAt: "2026-10-26T00:00:00Z",
  usedAt: null, revokedAt: null, recipientWithdrawn: false };
const asOf = Date.parse(row.createdAt);
const issued: IssuedInvitation = { ...row, status: "AVAILABLE", token: "PRIV-INV-once" };

describe("independent roster and invitation queries", () => {
  it("requires the same current unused invitation and the same pending roster before showing a code", () => {
    const current = invitationDisplay([entry], [row], issued, asOf);
    expect(current.visible?.token).toBe(issued.token);
    expect(current.visible?.recipientName).toBe(entry.name);
    expect(invitationDisplay([entry], [], issued, asOf).visible).toBeNull();
    expect(invitationDisplay([entry], [{ ...row, id: "99" }], issued, asOf).visible).toBeNull();
    expect(invitationDisplay([], [row], issued, asOf).visible).toBeNull();
  });
  it.each(["USED", "REVOKED", "EXPIRED"] as const)("never shows the old token after %s", (status) => {
    const result = invitationDisplay([entry], [{ ...row, status }], issued, asOf);
    expect(result.visible).toBeNull();
    expect(result.items[0].recipientName).toBe("종료된 초대");
    expect(result.items[0].manageable).toBe(status === "EXPIRED");
  });
  it.each([true, false])("either query can report the withdrawal first (%s)", (first) => {
    const result = invitationDisplay([first ? entry : { ...entry, userId: "2", accountStatus: "WITHDRAWN" }],
      [first ? { ...row, recipientWithdrawn: true } : row], issued, asOf);
    expect(result.items[0].recipientName).toBe("탈퇴 회원");
    expect(result.items[0].manageable).toBe(false);
    expect(result.pendingRoster).toHaveLength(0);
    expect(JSON.stringify(result)).not.toContain("PRIV-");
  });
  it("hides the one-time token and recipient at the deadline even without a response", () => {
    const expiry = Date.parse(row.expiresAt);
    const active = invitationDisplay([entry], [row], issued, expiry - 1);
    expect(active.nextExpiry).toBe(expiry);
    expect(active.visible?.token).toBe(issued.token);
    for (const expiresAt of [row.expiresAt, "invalid"]) {
      const expired = invitationDisplay([entry], [{ ...row, expiresAt }], issued, expiry);
      expect(expired.nextExpiry).toBe(Infinity);
      expect(expired.visible).toBeNull();
      expect(expired.items[0]).toMatchObject({ status: "EXPIRED", recipientName: "종료된 초대", manageable: true });
      expect(expired.pendingRoster).toEqual([entry]);
    }
  });
  it("protects a different unlinked recipient with the same name", () => {
    const result = invitationDisplay([{ ...entry, id: "88", userId: "2", accountStatus: "WITHDRAWN" }, entry], [row], issued, asOf);
    expect(result.pendingRoster).toEqual([entry]);
    expect(result.visible?.token).toBe(issued.token);
    expect(result.items[0].manageable).toBe(true);
  });
});
