package kr.jeongeum.scheduler;

import org.springframework.jdbc.core.JdbcTemplate;

/** State-only fixtures for testing guards against inactive and historical actors.
 * End-to-end withdrawal tests must use the administrator endpoint. */
final class AccountStatusFixture {
    private AccountStatusFixture() {}

    static void close(JdbcTemplate jdbc, long memberId, String status) {
        String sql = switch (status) {
            case "INACTIVE" -> "UPDATE users SET status='INACTIVE', version=version+1 WHERE id=?";
            case "WITHDRAWN" -> """
                    UPDATE users SET status='WITHDRAWN', withdrawn_at=CURRENT_TIMESTAMP,
                        global_role='MEMBER', login_id=NULL, password_hash=NULL, display_name=NULL,
                        version=version+1 WHERE id=?
                    """;
            default -> throw new IllegalArgumentException("Expected a non-active fixture");
        };
        if (jdbc.update(sql, memberId) != 1) { throw new AssertionError("Fixture member missing"); }
    }
}
