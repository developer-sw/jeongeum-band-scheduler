WITH claims AS (
    SELECT reservation_id, count(*) FILTER (WHERE released_at IS NULL) AS active
    FROM reservation_assets GROUP BY reservation_id
), violations AS (
    SELECT
      (SELECT count(*) FROM reservations r LEFT JOIN claims a ON r.id=a.reservation_id
       WHERE coalesce(a.active,0) <> CASE WHEN r.status <> 'CONFIRMED' THEN 0
         WHEN r.owner_type='TEAM' THEN 6 WHEN r.dual_asset_exception THEN 2 ELSE 1 END) AS wrong_claim_count,
      (SELECT count(*) FROM (
        SELECT reservation_date,time_block_code,asset_id FROM reservation_assets WHERE released_at IS NULL
        GROUP BY 1,2,3 HAVING count(*) > 1) a) AS double_claim,
      (SELECT count(*) FROM (
        SELECT quota_date,owner_user_id,team_id FROM quota_entries
        GROUP BY 1,2,3 HAVING sum(amount_minutes) NOT BETWEEN 0 AND 120) q) AS wrong_daily_quota,
      (SELECT count(*) FROM reservations r LEFT JOIN quota_entries q ON q.reservation_id=r.id AND q.entry_kind='RESERVE'
       WHERE q.reservation_id IS NULL OR q.amount_minutes <>
             CASE WHEN r.quota_exempt OR r.duration_minutes=90 THEN 0 ELSE 60 END)
      + (SELECT count(*) FROM reservations r JOIN quota_entries q ON q.reservation_id=r.id AND q.entry_kind='RELEASE'
         WHERE r.status NOT IN ('CANCELED','REPLACED') OR r.quota_exempt) AS wrong_reservation_ledger
)
SELECT json_build_object(
  'violations', row_to_json(violations),
  'reservations',(SELECT count(*) FROM reservations),
  'personal',(SELECT count(*) FROM reservations WHERE owner_type='PERSONAL' AND status='CONFIRMED'),
  'team',(SELECT count(*) FROM reservations WHERE owner_type='TEAM' AND status='CONFIRMED'),
  'canceled',(SELECT count(*) FROM reservations WHERE status='CANCELED'),
  'replaced',(SELECT count(*) FROM reservations WHERE status='REPLACED'),
  'operations',(SELECT count(*) FROM reservation_operations),
  'claims',(SELECT count(*) FROM reservation_assets WHERE released_at IS NULL),
  'quota',(SELECT count(*) FROM quota_entries),
  'idempotency',(SELECT count(*) FROM idempotency_requests),
  'notices',(SELECT count(*) FROM notifications),
  'jobs',(SELECT count(*) FROM notification_jobs),
  'fixed',(SELECT count(*) FROM recurring_occurrence_reservations WHERE is_current),
  'reservation_hash',(SELECT md5(string_agg(row_to_json(r)::text, E'\n' ORDER BY id)) FROM reservations r),
  'claim_hash',(SELECT md5(string_agg(row_to_json(a)::text, E'\n' ORDER BY id)) FROM reservation_assets a),
  'ledger_hash',(SELECT md5(string_agg(row_to_json(q)::text, E'\n' ORDER BY id)) FROM quota_entries q),
  'upcoming_occupied_slots',(SELECT count(DISTINCT (reservation_date,time_block_code))
    FROM reservations WHERE status='CONFIRMED' AND reservation_date >= (now() AT TIME ZONE 'Asia/Seoul')::date),
  'upcoming_open_days',(SELECT count(*) FROM booking_days WHERE status='OPEN'
    AND reservation_date >= (now() AT TIME ZONE 'Asia/Seoul')::date)) FROM violations;
