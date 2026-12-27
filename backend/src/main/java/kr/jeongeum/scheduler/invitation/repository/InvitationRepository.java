package kr.jeongeum.scheduler.invitation.repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import kr.jeongeum.scheduler.invitation.domain.Invitation;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

@Repository
public class InvitationRepository {
    private static final RowMapper<Invitation> MAPPER = (row, index) -> new Invitation(row.getLong("id"),
            row.getString("code_digest"), row.getString("recipient_name"), row.getLong("issued_by"),
            instant(row, "created_at"), instant(row, "expires_at"), instant(row, "used_at"),
            row.getObject("used_by", Long.class), instant(row, "revoked_at"), row.getLong("version"),
            row.getObject("roster_entry_id", Long.class), instant(row, "disposed_at"));
    // Never process a legacy closed account via an invite action or reveal that its token is usable.
    private static final String OPEN_RECIPIENT = """
             AND NOT EXISTS (SELECT 1 FROM roster_entries r JOIN users u ON u.id=r.user_id
                 WHERE r.id=i.roster_entry_id AND u.status='WITHDRAWN')
             AND NOT EXISTS (SELECT 1 FROM users u WHERE u.id=i.used_by AND u.status='WITHDRAWN')
            """;
    private final JdbcTemplate jdbc;

    private final boolean automaticInvitationDisposal;

    public InvitationRepository(JdbcTemplate jdbc,
            @Value("${jeongeum.privacy.enabled:false}") boolean automaticInvitationDisposal) {
        this.jdbc = jdbc;
        this.automaticInvitationDisposal = automaticInvitationDisposal;
    }

    public Optional<Invitation> findByDigest(String digest) {
        return jdbc.query("SELECT i.* FROM invitation_codes i WHERE i.code_digest = ?" + OPEN_RECIPIENT, MAPPER, digest)
                .stream().findFirst();
    }

    public Optional<Invitation> lockByDigest(String digest) {
        return jdbc.query("SELECT i.* FROM invitation_codes i WHERE i.code_digest = ?" + OPEN_RECIPIENT + " FOR UPDATE OF i", MAPPER, digest)
                .stream().findFirst();
    }

    public Optional<Invitation> lockById(long id) {
        return jdbc.query("SELECT i.* FROM invitation_codes i WHERE i.id = ?" + OPEN_RECIPIENT + " FOR UPDATE OF i", MAPPER, id)
                .stream().findFirst();
    }

    public Invitation insert(String digest, String recipientName, long issuedBy, Instant now, Instant expiresAt) {
        return insert(digest, recipientName, issuedBy, now, expiresAt, null);
    }

    public Invitation insert(String digest, String recipientName, long issuedBy, Instant now, Instant expiresAt, Long rosterId) {
        return jdbc.query("""
                INSERT INTO invitation_codes (code_digest, recipient_name, issued_by, created_at, expires_at, roster_entry_id, disposal_managed)
                VALUES (?, ?, ?, ?, ?, ?, ?) RETURNING *
                """, MAPPER, digest, recipientName, issuedBy, Timestamp.from(now), Timestamp.from(expiresAt),
                rosterId, automaticInvitationDisposal).getFirst();
    }

    public void use(long id, long memberId, Instant now) {
        jdbc.update("UPDATE invitation_codes SET used_at = ?, used_by = ?, version = version + 1 WHERE id = ?",
                Timestamp.from(now), memberId, id);
        disposeTerminal(id, now);
    }

    public void revoke(long id, Instant now) {
        jdbc.update("UPDATE invitation_codes SET revoked_at = ?, version = version + 1 WHERE id = ?",
                Timestamp.from(now), id);
        disposeTerminal(id, now);
    }

    public boolean pendingForRoster(long rosterId) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM invitation_codes WHERE roster_entry_id = ? AND used_at IS NULL AND revoked_at IS NULL)
                """, Boolean.class, rosterId));
    }

    public void bindRoster(long id, long rosterId) {
        jdbc.update("UPDATE invitation_codes SET roster_entry_id = ?, version = version + 1 WHERE id = ?", rosterId, id);
    }

    public void revokePendingForRoster(long rosterId, Instant now) {
        List<Long> revoked = jdbc.queryForList("""
                UPDATE invitation_codes SET revoked_at = ?, version = version + 1
                WHERE roster_entry_id = ? AND used_at IS NULL AND revoked_at IS NULL RETURNING id
                """, Long.class, Timestamp.from(now), rosterId);
        for (long id : revoked) { disposeTerminal(id, now); }
    }

    private void disposeTerminal(long id, Instant now) {
        if (!automaticInvitationDisposal) { return; }
        jdbc.update("""
                UPDATE invitation_codes i SET recipient_name=NULL, code_digest=NULL, disposed_at=?
                WHERE i.id=? AND i.disposed_at IS NULL AND (i.used_at IS NOT NULL OR i.revoked_at IS NOT NULL)
                    AND EXISTS (SELECT 1 FROM roster_entries r WHERE r.id=i.roster_entry_id
                        AND (i.used_by IS NULL OR r.user_id IS NULL OR r.user_id=i.used_by))
                """ + OPEN_RECIPIENT, Timestamp.from(now), id);
    }

    /** No name joins. A conflicting user/roster pair needs review; issuer alone never identifies a recipient. */
    public void disposeForWithdrawnRecipient(long user, Instant now) {
        jdbc.update("""
                UPDATE invitation_codes i SET recipient_name=NULL, code_digest=NULL, disposed_at=?,
                    revoked_at=CASE WHEN used_at IS NULL AND revoked_at IS NULL AND expires_at>?
                                    THEN ? ELSE revoked_at END, version=version+1
                WHERE i.disposed_at IS NULL AND (
                    (i.used_by=? AND i.roster_entry_id IS NULL)
                    OR ((i.used_by IS NULL OR i.used_by=?) AND EXISTS (
                        SELECT 1 FROM roster_entries r WHERE r.id=i.roster_entry_id AND r.user_id=?)))
                """, Timestamp.from(now), Timestamp.from(now), Timestamp.from(now), user, user, user);
    }

    /** Only newly managed, bound, still unclaimed invitations. Preserve EXPIRED and reissue via the roster. */
    public int disposeExpired(Instant now) {
        if (!automaticInvitationDisposal) { return 0; }
        return jdbc.update("""
                UPDATE invitation_codes SET recipient_name=NULL, code_digest=NULL, disposed_at=?, version=version+1
                WHERE id IN (SELECT i.id FROM invitation_codes i JOIN roster_entries r ON r.id=i.roster_entry_id
                    WHERE i.disposal_managed AND i.disposed_at IS NULL AND i.used_at IS NULL AND i.revoked_at IS NULL
                    AND i.expires_at<=? AND r.user_id IS NULL ORDER BY i.id LIMIT 100 FOR UPDATE OF i)
                """, Timestamp.from(now), Timestamp.from(now));
    }

    public record Listed(Invitation invitation, boolean recipientWithdrawn) {}

    public List<Listed> page(Long beforeId, int limit, Instant now) {
        return jdbc.query("""
                SELECT i.id, NULL AS code_digest, i.issued_by, i.created_at, i.expires_at, i.used_at, i.used_by,
                    i.revoked_at, i.version, i.roster_entry_id, i.disposed_at,
                    COALESCE(u.status='WITHDRAWN' OR linked.status='WITHDRAWN', FALSE) AS recipient_withdrawn,
                    CASE WHEN u.status='WITHDRAWN' OR linked.status='WITHDRAWN' THEN '탈퇴 회원'
                         WHEN i.used_at IS NOT NULL OR i.revoked_at IS NOT NULL OR i.expires_at<=?
                              OR i.disposed_at IS NOT NULL THEN '종료된 초대'
                         ELSE i.recipient_name END AS recipient_name
                FROM invitation_codes i LEFT JOIN roster_entries r ON r.id=i.roster_entry_id
                LEFT JOIN users linked ON linked.id=r.user_id LEFT JOIN users u ON u.id=i.used_by
                WHERE (?::bigint IS NULL OR i.id<?) ORDER BY i.id DESC LIMIT ?
                """, (row, index) -> new Listed(MAPPER.mapRow(row, index), row.getBoolean("recipient_withdrawn")),
                Timestamp.from(now), beforeId, beforeId, limit);
    }

    private static Instant instant(ResultSet row, String name) throws SQLException {
        Timestamp value = row.getTimestamp(name);
        return value == null ? null : value.toInstant();
    }
}
