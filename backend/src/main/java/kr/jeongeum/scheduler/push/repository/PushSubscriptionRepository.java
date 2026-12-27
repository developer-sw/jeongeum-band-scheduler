package kr.jeongeum.scheduler.push.repository;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import kr.jeongeum.scheduler.push.api.PushSubscriptionResponse;
import kr.jeongeum.scheduler.push.service.PushInputs;
import kr.jeongeum.scheduler.auth.security.MemberPrincipal;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

@Repository
public class PushSubscriptionRepository {
    private static final RowMapper<Subscription> ITEM=(r,i) -> new Subscription(r.getLong("id"),r.getLong("user_id"),r.getString("endpoint"),
            r.getString("p256dh"),r.getString("auth"),r.getString("device_name"),r.getBoolean("active"),r.getString("session_digest"),
            r.getLong("binding_version"),r.getTimestamp("created_at").toInstant(),r.getTimestamp("updated_at").toInstant());
    private final JdbcTemplate jdbc;
    public PushSubscriptionRepository(JdbcTemplate jdbc) { this.jdbc=jdbc; }
    public boolean currentSession(long owner,String sessionId,Instant now) {
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS(SELECT 1 FROM spring_session WHERE session_id=? AND expiry_time>? AND principal_name=?)",
                Boolean.class,sessionId,now.toEpochMilli(),new MemberPrincipal(owner).toString()));
    }
    public void deleteSession(long owner,String sessionId) {
        jdbc.update("DELETE FROM spring_session WHERE session_id=? AND principal_name=?",sessionId,new MemberPrincipal(owner).toString());
    }
    public List<PushSubscriptionResponse> list(long owner,String sessionDigest) {
        return jdbc.query("""
                SELECT id, device_name, active, session_digest = ? AS current_device, binding_version, created_at, updated_at
                FROM push_subscriptions WHERE user_id = ? AND endpoint IS NOT NULL ORDER BY active DESC, updated_at DESC, id DESC LIMIT 50
                """, (row, index) -> new PushSubscriptionResponse(row.getString("id"), row.getString("device_name"),
                row.getBoolean("active"), row.getBoolean("current_device"), row.getString("binding_version"),
                row.getTimestamp("created_at").toInstant(), row.getTimestamp("updated_at").toInstant()), sessionDigest, owner);
    }
    public Optional<Subscription> lockEndpoint(String endpoint) {
        return jdbc.query("SELECT * FROM push_subscriptions WHERE endpoint=? FOR UPDATE",ITEM,endpoint).stream().findFirst();
    }
    public long activeCount(long owner) { return jdbc.queryForObject("SELECT count(*) FROM push_subscriptions WHERE user_id=? AND active",Long.class,owner); }
    public Subscription insert(long owner,String sessionDigest,PushInputs.Validated input,Instant now) {
        return jdbc.query("INSERT INTO push_subscriptions(user_id,endpoint,p256dh,auth,device_name,session_digest,created_at,updated_at) VALUES (?,?,?,?,?,?,?,?) RETURNING *",
                ITEM,owner,input.endpoint(),input.p256dh(),input.auth(),input.deviceName(),sessionDigest,Timestamp.from(now),Timestamp.from(now)).getFirst();
    }
    /** Reserve the ID only. Abandoned attempts leave gaps and cannot receive business notifications. */
    public long reserveSubscriptionId() {
        return jdbc.queryForObject("SELECT nextval(pg_get_serial_sequence('push_subscriptions','id'))", Long.class);
    }

    public Subscription insertConfirmed(long id, long owner, String digest, PushInputs.Validated input, Instant now) {
        return jdbc.query("""
                INSERT INTO push_subscriptions(id,user_id,endpoint,p256dh,auth,device_name,session_digest,created_at,updated_at)
                VALUES (?,?,?,?,?,?,?,?,?) RETURNING *
                """, ITEM, id, owner, input.endpoint(), input.p256dh(), input.auth(), input.deviceName(),
                digest, Timestamp.from(now), Timestamp.from(now)).getFirst();
    }

    public Subscription update(Subscription old,long owner,String sessionDigest,PushInputs.Validated input,Instant now,boolean rebind) {
        return jdbc.query("UPDATE push_subscriptions SET user_id=?,p256dh=?,auth=?,device_name=?,session_digest=?,active=true,deactivated_at=NULL,binding_version=binding_version+?,updated_at=? WHERE id=? RETURNING *",
                ITEM,owner,input.p256dh(),input.auth(),input.deviceName(),sessionDigest,rebind?1:0,Timestamp.from(now),old.id()).getFirst();
    }
    public boolean deactivateOwn(long owner,long id,Instant now) {
        if (jdbc.queryForList("SELECT id FROM push_subscriptions WHERE id=? AND user_id=? FOR UPDATE",
                Long.class, id, owner).isEmpty()) { return false; }
        deactivate(id,now); cancelJobs(id,now); return true;
    }
    public void deactivateSession(long owner,String digest,Instant now) {
        List<Long> ids=jdbc.queryForList("SELECT id FROM push_subscriptions WHERE user_id=? AND session_digest=? AND active FOR UPDATE",Long.class,owner,digest);
        for (long id:ids) { deactivate(id,now); cancelJobs(id,now); }
    }
    /** Retain only the FK target and an invalidated generation, including for previously inactive devices. */
    public int disposeUser(long owner, Instant now) {
        var rows = jdbc.query("""
                SELECT id,active FROM push_subscriptions
                WHERE user_id=? AND endpoint IS NOT NULL ORDER BY id FOR UPDATE
                """, (row, index) -> new Binding(row.getLong("id"), row.getBoolean("active")), owner);
        if (rows.isEmpty()) { return 0; }
        for (Binding row : rows) { cancelJobs(row.id(), now); }
        int count = jdbc.update("""
                UPDATE push_subscriptions SET endpoint=NULL, p256dh=NULL, auth=NULL, device_name=NULL,
                    session_digest=NULL, active=false, deactivated_at=COALESCE(deactivated_at,?),
                    binding_version=binding_version+1, updated_at=?
                WHERE user_id=? AND endpoint IS NOT NULL
                """, Timestamp.from(now), Timestamp.from(now), owner);
        if (count != rows.size()) { throw new IllegalStateException("Unexpected subscription count"); }
        return (int) rows.stream().filter(Binding::active).count();
    }

    public boolean withdrawnOwner(long id) {
        return Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT EXISTS(SELECT 1 FROM users WHERE id=? AND status='WITHDRAWN')", Boolean.class, id));
    }

    public boolean hasDisposedBindings() {
        return Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT EXISTS(SELECT 1 FROM push_subscriptions WHERE endpoint IS NULL)", Boolean.class));
    }

    private record Binding(long id, boolean active) {}

    public void expireBinding(long id,long version,Instant now) {
        int changed=jdbc.update("UPDATE push_subscriptions SET active=false,deactivated_at=?,binding_version=binding_version+1,updated_at=? WHERE id=? AND binding_version=? AND active",
                Timestamp.from(now),Timestamp.from(now),id,version);
        if (changed>0) { cancelJobs(id,now); }
    }
    public void cancelJobs(long id,Instant now) {
        jdbc.update("UPDATE notification_jobs SET status='CANCELED',canceled_at=?,updated_at=?,last_error_code='SUBSCRIPTION_DISABLED',lease_token=NULL,lease_expires_at=NULL WHERE subscription_id=? AND status IN ('PENDING','RETRY_WAIT','PROCESSING')",
                Timestamp.from(now),Timestamp.from(now),id);
    }
    private void deactivate(long id,Instant now) {
        jdbc.update("UPDATE push_subscriptions SET active=false,deactivated_at=?,binding_version=binding_version+1,updated_at=? WHERE id=? AND active",
                Timestamp.from(now),Timestamp.from(now),id);
    }
    public record Subscription(long id,long owner,String endpoint,String p256dh,String auth,String deviceName,boolean active,
            String sessionDigest,long bindingVersion,Instant createdAt,Instant updatedAt) {
        public PushSubscriptionResponse view(String session) {
            return new PushSubscriptionResponse(Long.toString(id),deviceName,active,sessionDigest != null && sessionDigest.equals(session),Long.toString(bindingVersion),createdAt,updatedAt);
        }
        @Override public String toString() { return "Subscription [id="+id+", active="+active+"]"; }
    }
}
