-- Executed only by the runner against a newly created, guarded Docker volume.
INSERT INTO users (login_id, password_hash, display_name, global_role, status, created_at)
SELECT 'bench' || n, admin.password_hash, 'Synthetic ' || n, 'MEMBER', 'ACTIVE', admin.created_at
FROM generate_series(1, 39) n CROSS JOIN users admin WHERE admin.login_id = 'benchadmin';

INSERT INTO roster_entries (name, user_id)
SELECT display_name, id FROM users ORDER BY id;

INSERT INTO teams (name, kind)
SELECT 'Synthetic team ' || n, CASE WHEN n <= 5 THEN 'REGULAR' ELSE 'ADDITIONAL' END
FROM generate_series(1, 10) n ORDER BY n;

INSERT INTO team_memberships (team_id, roster_entry_id, role)
SELECT t.id, r.id, CASE WHEN r.id - 2 = t.id - 1 THEN 'LEADER' ELSE 'MEMBER' END
FROM roster_entries r JOIN teams t ON (r.id - 2) % 10 = t.id - 1;

INSERT INTO booking_days (reservation_date, status, opened_at, created_at, recurring_prepared)
SELECT d::date, 'OPEN', CURRENT_TIMESTAMP, CURRENT_TIMESTAMP, true
FROM generate_series(
  ((now() AT TIME ZONE 'Asia/Seoul')::date - 90)::timestamp,
  ((now() AT TIME ZONE 'Asia/Seoul')::date + 30)::timestamp, '1 day') d
ON CONFLICT (reservation_date) DO UPDATE SET status = 'OPEN', opened_at = CURRENT_TIMESTAMP, recurring_prepared = true;

-- One archived personal booking per past date. Actual change/cancel examples are
-- produced by the app API outside the timed phase.
WITH operations AS (
  INSERT INTO reservation_operations (kind, actor_kind, actor_user_id, occurred_at)
  SELECT 'CREATE', 'USER', u.id, (d.reservation_date::timestamp AT TIME ZONE 'Asia/Seoul') - interval '1 day'
  FROM booking_days d CROSS JOIN users u
  WHERE d.reservation_date < (now() AT TIME ZONE 'Asia/Seoul')::date AND u.login_id = 'bench39'
  RETURNING *
), inserted AS (
  INSERT INTO reservations
    (owner_type,purpose,owner_user_id,creator_user_id,reservation_date,time_block_code,block_start_minute,
     block_end_minute,duration_minutes,block_start_at,block_end_at,usable_from,origin_kind,created_at,created_operation_id)
  SELECT 'PERSONAL','PERSONAL',o.actor_user_id,o.actor_user_id,d.day,b.code,b.start_minute,b.end_minute,b.duration_minutes,
    ((d.day::timestamp + make_interval(mins=>b.start_minute)) AT TIME ZONE 'Asia/Seoul'),
    ((d.day::timestamp + make_interval(mins=>b.end_minute)) AT TIME ZONE 'Asia/Seoul'),
    ((d.day::timestamp + make_interval(mins=>b.start_minute)) AT TIME ZONE 'Asia/Seoul'),'MANUAL',o.occurred_at,o.id
  FROM operations o CROSS JOIN time_blocks b
  CROSS JOIN LATERAL (SELECT (o.occurred_at AT TIME ZONE 'Asia/Seoul')::date + 1 AS day) d
  WHERE b.code='B10' RETURNING *
)
INSERT INTO reservation_assets (reservation_id,reservation_date,time_block_code,asset_id,claim_kind,created_at)
SELECT i.id,i.reservation_date,i.time_block_code,a.id,'PERSONAL',i.created_at
FROM inserted i CROSS JOIN assets a WHERE a.code='VOCAL';

INSERT INTO quota_entries (reservation_id,operation_id,quota_date,owner_user_id,amount_minutes,entry_kind,created_at)
SELECT id,created_operation_id,reservation_date,owner_user_id,0,'RESERVE',created_at FROM reservations;
