-- Structural change only. No existing withdrawal, invitation or subscription is processed here.
-- Keep the non-partial UNIQUE(login_id) used by INSERT ... ON CONFLICT (login_id).
ALTER TABLE users
    ALTER COLUMN login_id DROP NOT NULL,
    ALTER COLUMN display_name DROP NOT NULL,
    ALTER COLUMN password_hash DROP NOT NULL,
    ADD CONSTRAINT users_credentials_complete CHECK (
        (login_id IS NOT NULL AND display_name IS NOT NULL AND password_hash IS NOT NULL)
        OR (status='WITHDRAWN' AND withdrawn_at IS NOT NULL AND global_role='MEMBER'
            AND login_id IS NULL AND display_name IS NULL AND password_hash IS NULL));

-- Legacy WITHDRAWN rows can still have credentials. A migration must not treat them as new decisions.
-- Reject a pre-V14 writer attempting a new, incomplete closure or reopening any closed identity.
CREATE FUNCTION enforce_closed_identity() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF (TG_OP = 'UPDATE' AND OLD.status = 'WITHDRAWN' AND NEW IS DISTINCT FROM OLD)
        OR (NEW.status = 'WITHDRAWN' AND NEW.login_id IS NOT NULL) THEN
        RAISE EXCEPTION 'Closed identity is immutable' USING ERRCODE='23514';
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER users_closed_identity BEFORE INSERT OR UPDATE ON users
    FOR EACH ROW EXECUTE FUNCTION enforce_closed_identity();

ALTER TABLE roster_entries ALTER COLUMN name DROP NOT NULL,
    ADD CONSTRAINT roster_closed_name CHECK (name IS NOT NULL OR
        (user_id IS NOT NULL AND signup_global_role='MEMBER'));

CREATE FUNCTION enforce_closed_roster() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    closed BOOLEAN;
    erased BOOLEAN;
BEGIN
    IF TG_OP='UPDATE' AND OLD.user_id IS NOT NULL AND OLD.user_id IS DISTINCT FROM NEW.user_id THEN
        RAISE EXCEPTION 'Linked roster cannot be reassigned' USING ERRCODE='23514';
    END IF;
    IF NEW.user_id IS NOT NULL THEN
        SELECT status='WITHDRAWN', login_id IS NULL INTO closed, erased FROM users WHERE id=NEW.user_id;
        IF (NEW.name IS NULL) IS DISTINCT FROM erased
            OR (closed AND (NOT erased OR TG_OP='INSERT' OR OLD.user_id IS NULL)) THEN
            RAISE EXCEPTION 'Invalid closed roster' USING ERRCODE='23514';
        END IF;
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER roster_closed_identity BEFORE INSERT OR UPDATE ON roster_entries
    FOR EACH ROW EXECUTE FUNCTION enforce_closed_roster();

ALTER TABLE invitation_codes
    ALTER COLUMN code_digest DROP NOT NULL,
    ALTER COLUMN recipient_name DROP NOT NULL,
    ADD COLUMN disposal_managed BOOLEAN NOT NULL DEFAULT FALSE,
    ADD COLUMN disposed_at TIMESTAMPTZ,
    ADD CONSTRAINT invitation_disposal_consistent CHECK (
        (disposed_at IS NULL AND recipient_name IS NOT NULL AND code_digest IS NOT NULL)
        OR (disposed_at IS NOT NULL AND recipient_name IS NULL AND code_digest IS NULL
            AND (roster_entry_id IS NOT NULL OR used_by IS NOT NULL)
            AND (used_at IS NOT NULL OR revoked_at IS NOT NULL OR expires_at<=disposed_at)));

ALTER TABLE push_subscriptions
    ALTER COLUMN endpoint DROP NOT NULL,
    ALTER COLUMN p256dh DROP NOT NULL,
    ALTER COLUMN auth DROP NOT NULL,
    ALTER COLUMN device_name DROP NOT NULL,
    ALTER COLUMN session_digest DROP NOT NULL,
    ADD CONSTRAINT push_credentials_complete CHECK (
        (endpoint IS NOT NULL AND p256dh IS NOT NULL AND auth IS NOT NULL
            AND device_name IS NOT NULL AND session_digest IS NOT NULL)
        OR (NOT active AND deactivated_at IS NOT NULL AND endpoint IS NULL AND p256dh IS NULL
            AND auth IS NULL AND device_name IS NULL AND session_digest IS NULL));

ALTER TABLE notifications
    ALTER COLUMN title DROP NOT NULL,
    ALTER COLUMN body DROP NOT NULL,
    ALTER COLUMN target_path DROP NOT NULL,
    ADD CONSTRAINT notification_content_complete CHECK (
        (title IS NOT NULL AND body IS NOT NULL AND target_path IS NOT NULL)
        OR (title IS NULL AND body IS NULL AND target_path IS NULL AND read_at IS NULL));

-- A live person's payload cannot be cleared and a closed person cannot receive a new one.
-- Check only paths creating or changing ownership/content, not reads or ordinary mark-as-read.
CREATE FUNCTION enforce_personal_payload() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    closed BOOLEAN;
    erased BOOLEAN;
    empty_payload BOOLEAN;
BEGIN
    IF TG_TABLE_NAME='push_subscriptions' THEN
        empty_payload := NEW.endpoint IS NULL;
    ELSE
        empty_payload := NEW.title IS NULL;
    END IF;
    SELECT status='WITHDRAWN', login_id IS NULL INTO closed, erased FROM users WHERE id=NEW.user_id;
    IF empty_payload IS DISTINCT FROM erased
        OR (closed AND (NOT erased OR TG_OP='INSERT' OR NEW.user_id IS DISTINCT FROM OLD.user_id))
        OR (TG_OP='UPDATE' AND NEW.user_id IS DISTINCT FROM OLD.user_id
            AND EXISTS (SELECT 1 FROM users WHERE id=OLD.user_id AND status='WITHDRAWN')) THEN
        RAISE EXCEPTION 'Invalid payload owner' USING ERRCODE='23514';
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER push_payload_owner BEFORE INSERT OR UPDATE OF user_id, endpoint ON push_subscriptions
    FOR EACH ROW EXECUTE FUNCTION enforce_personal_payload();
CREATE TRIGGER notification_payload_owner BEFORE INSERT OR UPDATE OF user_id, title ON notifications
    FOR EACH ROW EXECUTE FUNCTION enforce_personal_payload();

-- Payload-less history cannot be rebound, rewritten or marked read by old clients.
CREATE FUNCTION protect_disposed_payload() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'Disposed payload is immutable' USING ERRCODE='23514';
END $$;
CREATE TRIGGER push_disposed BEFORE UPDATE ON push_subscriptions
    FOR EACH ROW WHEN (OLD.endpoint IS NULL) EXECUTE FUNCTION protect_disposed_payload();
CREATE TRIGGER notification_disposed BEFORE UPDATE ON notifications
    FOR EACH ROW WHEN (OLD.title IS NULL) EXECUTE FUNCTION protect_disposed_payload();
-- An expired, disposed invitation may still be revoked during replacement. Its payload cannot return.
CREATE TRIGGER invitation_disposed BEFORE UPDATE ON invitation_codes
    FOR EACH ROW WHEN (OLD.disposed_at IS NOT NULL AND
        (NEW.disposed_at IS DISTINCT FROM OLD.disposed_at OR NEW.used_by IS DISTINCT FROM OLD.used_by
            OR NEW.roster_entry_id IS DISTINCT FROM OLD.roster_entry_id))
    EXECUTE FUNCTION protect_disposed_payload();
