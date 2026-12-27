"""Pre-restore and capture contracts for legacy and qualified private manifests."""
from importlib.util import module_from_spec, spec_from_file_location
from pathlib import Path
import unittest
from unittest.mock import patch
import hashlib
import json
import zlib


def module(name):
    spec = spec_from_file_location(name, Path(__file__).with_name(name + ".py"))
    result = module_from_spec(spec)
    spec.loader.exec_module(result)
    return result


def history(latest):
    return "flyway|" + ",".join(f"{n}:true" for n in range(1, latest + 1))


def fixture(line):
    # Hand-built synthetic structure only. No dump, secrets, owners or source manifest.
    return ("\n".join([f"table|public.fixture_{n}|0|{'0' * 32}" for n in range(39)] +
                      [f"sequence|public.example_{n}|1|f" for n in range(29)] + [line]) + "\n").encode()


# Object identities and reviewed PG 17.11 DDL from the clean V1..V14 project migrations.
TABLES = """
    announcements asset_incidents assets auth_bootstrap_guard booking_days
    directory_mutation_guard exchange_idempotency_requests exchange_instrument_allocations
    exchange_request_items exchange_requests flyway_schema_history idempotency_requests
    instrument_fault_idempotency_requests invitation_codes lifecycle_operations
    member_role_audit notice_idempotency_requests notification_jobs notifications
    push_subscriptions quota_entries recurring_assignment_revisions recurring_assignments
    recurring_idempotency_requests recurring_occurrence_reservations recurring_occurrences
    recurring_schedule_guard reservation_assets reservation_lineage reservation_operations
    reservations roster_entries spring_session spring_session_attributes team_memberships
    team_songs teams time_blocks users
""".split()
SEQUENCES = """
    announcements_id_seq asset_incidents_id_seq assets_id_seq
    exchange_idempotency_requests_id_seq exchange_request_items_id_seq exchange_requests_id_seq
    idempotency_requests_id_seq instrument_fault_idempotency_requests_id_seq
    invitation_codes_id_seq lifecycle_operations_id_seq member_role_audit_id_seq
    notice_idempotency_requests_id_seq notification_jobs_id_seq notifications_id_seq
    push_subscriptions_id_seq quota_entries_id_seq recurring_assignment_revisions_id_seq
    recurring_assignments_id_seq recurring_idempotency_requests_id_seq
    recurring_occurrences_id_seq reservation_assets_id_seq reservation_lineage_id_seq
    reservation_operations_id_seq reservations_id_seq roster_entries_id_seq
    team_memberships_id_seq team_songs_id_seq teams_id_seq users_id_seq
""".split()
FRESH = "67560c2097fb105b9abf591532b47067c69898f35ea12cde39d686cb7efc2403"
RESTORED = "84a1310bd9f138a9bc68a2699e6474e42892fecbc25be35298b6489e078ef9eb"
FROM_V12 = "22059c789fbac0292724ad7249384e3eb6900e10b8d26cb82c61645656f89faf"
CHECKSUMS = "613e62c19e30422a37d4a6f448e32bcf68a441782fe7cba1e1690eb323c23dac"


def qualified(layout=FRESH):
    tables = [f"table|public.{name}|0|{'0' * 32}" for name in TABLES]
    sequences = [f"sequence|public.{name}|1|f" for name in SEQUENCES]
    evidence = f"v14|{layout}|{CHECKSUMS}|true"
    return ("\n".join(tables + sequences + [history(14), evidence]) + "\n").encode()


class BackupContractTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.capture = module("production-backup")
        cls.qualification = module("operational-restore")

    def setUp(self):
        # Only replace the Linux root-owned module lookup in this offline unit fixture.
        lookup = patch.object(self.qualification, "core", return_value=self.capture)
        lookup.start()
        self.addCleanup(lookup.stop)

    def test_qualified_v14_capture(self):
        for layout in (FRESH, RESTORED, FROM_V12):
            self.assertTrue(self.capture.supported_flyway_history(qualified(layout).decode().splitlines()))

    def test_qualified_v14_restore(self):
        for layout in (FRESH, RESTORED, FROM_V12):
            self.assertEqual(70, len(self.qualification.validate_private_manifest(qualified(layout))))

    def test_restore_checks_the_target_independently_after_pg_restore(self):
        original = qualified()
        restored = qualified(RESTORED)
        compare = self.qualification.compare_private_manifest
        compare(original, restored.decode().splitlines())
        for changed in (restored.replace(RESTORED.encode(), b"0" * 64),
                        restored.replace(CHECKSUMS.encode(), b"f" * 64),
                        restored.replace(b"|true\n", b"|false\n"),
                        restored.replace(b"|0|", b"|1|", 1),
                        restored.replace(b"|1|f", b"|1|t", 1),
                        restored.replace(b"14:true", b"14:false"),
                        restored.rsplit(b"v14|", 1)[0]):
            self.assertNotEqual(restored, changed)
            with self.assertRaises(self.qualification.RestoreError):
                compare(original, changed.decode().splitlines())

    def test_checksum_witness_matches_repository_migrations(self):
        migrations = Path(__file__).resolve().parents[1] / "backend/src/main/resources/db/migration"
        chain = []
        for rank in range(1, 15):
            script, = migrations.glob(f"V{rank}__*.sql")
            content = "".join(script.read_text(encoding="utf-8-sig").splitlines()).encode()
            crc = zlib.crc32(content)
            if crc >= 2**31:
                crc -= 2**32
            chain.append([rank, str(rank), "SQL", script.name, crc, True])
        self.assertEqual(CHECKSUMS, hashlib.sha256(json.dumps(chain).encode()).hexdigest())

    def test_v14_missing_or_mismatched_contract_is_rejected(self):
        valid = qualified()
        for invalid in (
                valid.replace(b"table|public.users|", b"table|public.unknown|"),
                valid.replace(b"sequence|public.users_id_seq|", b"sequence|public.announcements_id_seq|"),
                valid.replace(CHECKSUMS.encode(), b"0" * 64),
                valid.replace(FRESH.encode(), b"f" * 64),
                valid.replace(b"|true\n", b"|false\n"),
                valid.replace(b"14:true", b"14:false"),
                valid.replace(b",14:true", b""),
                valid.replace(b",13:true", b""),
                valid.replace(b"14:true", b"14:true,15:true"),
                valid + valid.splitlines(keepends=True)[-1]):
            with self.subTest(case=hashlib.sha256(invalid).hexdigest()[:8]):
                self.assertNotEqual(invalid, valid)
                self.rejected(invalid)

    def test_legacy_12_and_13_chains(self):
        for n in (12, 13):
            snapshot = fixture(history(n))
            self.assertTrue(self.capture.supported_flyway_history(snapshot.decode().splitlines()))
            self.assertEqual(69, len(self.qualification.validate_private_manifest(snapshot)))

    def test_unqualified_14_is_denied_even_with_unchanged_counts(self):
        self.rejected(fixture(history(14)))

    def test_ambiguous_failed_missing_and_out_of_order_rows_are_denied(self):
        complete = history(13)
        for modified in (history(11), history(15), complete + ",unversioned:true", complete + ",13:true",
                         complete.replace("12:true,", ""), complete.replace("13:true", "13:false"),
                         complete.replace("12:true,13:true", "13:true,12:true"), complete + "\n" + complete):
            self.rejected(fixture(modified))

    def test_legacy_v13_does_not_claim_ddl_verification(self):
        # Current format does not pin names or DDL. Record that limitation explicitly.
        changed = fixture(history(13)).replace(b"fixture_1|", b"unexpected_object|")
        self.assertEqual(69, len(self.qualification.validate_private_manifest(changed)))
        self.assertTrue(self.capture.supported_flyway_history(changed.decode().splitlines()))
        self.assertNotEqual(changed, fixture(history(13)))

    def rejected(self, snapshot):
        self.assertFalse(self.capture.supported_flyway_history(snapshot.decode().splitlines()))
        with self.assertRaises(self.qualification.RestoreError):
            self.qualification.validate_private_manifest(snapshot)
