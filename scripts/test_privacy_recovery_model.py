"""No live paths or real records. Run with unittest discovery from the scripts directory."""
from copy import deepcopy
from dataclasses import replace
import unittest

from privacy_recovery_model import (Account, Booking, Decision, Delta, Hold, Image,
                                    IndependentProof, Link, Quarantine, reference)


class RecoveryModelTest(unittest.TestCase):
    def setUp(self):
        self.a, self.b, self.c = reference(), reference(), reference()
        self.team, self.leader, self.pending = reference(), reference(), reference()
        self.invite, self.device, self.transferred = reference(), reference(), reference()
        self.done, self.started, self.future, self.fixed = [reference() for _ in range(4)]
        self.source = Image(reference(), {self.a: Account(1, admin=True), self.b: Account(2, admin=True),
                                           self.c: Account(3)},
                            {self.team: Link(self.a, "TEAM", leader=True), self.leader: Link(self.b, "TEAM", leader=True),
                             self.pending: Link(self.c, "PLANNED"), self.invite: Link(self.c, "INVITE"),
                             self.device: Link(self.a, "DEVICE"), self.transferred: Link(self.a, "DEVICE")},
                            {self.done: Booking(self.a, 1, 9, 60), self.started: Booking(self.a, 10, 20, 60),
                             self.future: Booking(self.a, 11, 21, 60), self.fixed: Booking(self.a, 12, 22, 0, False)},
                            high_water=3)
        self.pristine = deepcopy(self.source)
        self.live = deepcopy(self.source)
        self.proof = IndependentProof(self.source.lineage)
        self.tag = self.proof.attest_original(self.source)
        self.business = {}
        self.gate = Quarantine()

    def event(self, action="WITHDRAW", subject=None, time=10):
        return Decision(reference(), subject or self.a, action, time)

    def publish(self, e=None, delta=None, fail=None):
        e = e or self.event()
        self.live = self.proof.decide(self.live, e, fail, delta)
        if delta:
            self.business[e.case] = delta
        return e

    def recover(self, **overrides):
        args = dict(proof=self.proof, image=self.source, original=self.tag,
                    records=list(self.proof.records), head=self.proof.latest, business=self.business)
        return self.gate.recover(**(args | overrides))

    def assert_closed(self):
        self.assertFalse(self.gate.public or self.gate.login or self.gate.workers or self.gate.sending)
        self.assertEqual(self.pristine, self.source)

    def blocked(self, **overrides):
        with self.assertRaises(Hold):
            self.recover(**overrides)
        self.assert_closed()

    def test_effective_instant_drives_exact_refunds_and_replays_are_idempotent(self):
        decision = self.publish()
        self.publish(decision)
        self.assertEqual(2, len(self.proof.records))
        self.proof.witness({})
        work = self.recover()
        self.assertEqual(work, self.recover())
        self.assertEqual([decision.case], work.applied)
        self.assertEqual(Account(1, "WITHDRAWN", False, False, False, False), work.people[self.a])
        self.assertFalse(work.links[self.team].live or work.links[self.team].leader)
        self.assertEqual(self.source.bookings[self.done], work.bookings[self.done])
        self.assertEqual(self.source.bookings[self.fixed], work.bookings[self.fixed])
        self.assertFalse(work.bookings[self.started].occupied or work.bookings[self.future].occupied)
        self.assertEqual((0, 60), (work.bookings[self.started].refunded, work.bookings[self.future].refunded))
        self.assert_closed()

    def test_ending_at_decision_is_history(self):
        self.publish(self.event(time=20))
        self.proof.witness({})
        work = self.recover()
        self.assertEqual(self.source.bookings[self.started], work.bookings[self.started])
        self.assertEqual(0, work.bookings[self.future].refunded)
        self.assertTrue(work.bookings[self.future].canceled)

    def test_outage_before_prepare_denies_access_and_blocks_old_valid_head_without_irreversible_erasure(self):
        head = self.proof.witness({})
        self.publish(fail="BEFORE_PREPARE")
        self.assertIn(self.a, self.proof.denied)
        self.assertTrue(self.live.people[self.a].raw)
        self.assertFalse(self.proof.records)
        with self.assertRaises(Hold):
            self.proof.witness({})
        self.blocked(head=head)

    def test_after_commit_loss_preserves_denial_and_does_not_confirm_an_intent(self):
        old = self.proof.witness({})
        e = self.publish(fail="AFTER_COMMIT")
        self.assertFalse(self.live.people[self.a].raw)
        self.assertIn(self.a, self.proof.denied)
        self.assertEqual([e.case], list(self.proof.open_cases))
        with self.assertRaises(Hold):
            self.proof.witness({})
        self.live = None  # total loss includes local outbox
        self.blocked(head=old)
        self.assertTrue(self.source.people[self.a].raw)

    def test_external_failure_can_be_reconciled_only_from_independent_commit_evidence(self):
        e = self.publish(fail="AFTER_COMMIT")
        self.assertIn(e.case, self.live.applied)
        receipt = self.proof.commit_receipt(e, self.live)
        self.proof.entry(e, "CONFIRMED", receipt=receipt)
        self.proof.witness({})
        self.assertFalse(self.recover().people[self.a].raw)

    def test_prepared_then_canceled_does_not_remove_legacy_content(self):
        self.publish(fail="DB_ABORT")
        self.assertEqual("CANCELED", self.proof.records[-1].result)
        self.proof.witness({})
        work = self.recover()
        self.assertTrue(work.people[self.a].raw)
        self.assertFalse(work.applied)
        self.assertEqual(self.source.bookings, work.bookings)
        self.assert_closed()

    def test_prepare_without_any_outcome_cannot_authorize_recovery(self):
        head = self.proof.witness({})
        self.proof.entry(self.event(), "PREPARED")
        self.blocked(head=head)

    def test_total_database_loss_with_independent_coverage_never_revives_legacy_access(self):
        self.publish()
        self.live = None
        self.proof.witness({})
        work = self.recover()
        self.assertEqual("WITHDRAWN", work.people[self.a].status)
        self.assertFalse(work.sessions or work.csrf or work.dispatch or work.leases)
        self.assertFalse(any(p.credential for p in work.people.values()))
        self.assertFalse(any(x.live for x in work.links.values() if x.kind in {"DEVICE", "INVITE"}))
        self.assert_closed()

    def test_no_backup_or_no_live_channel_is_a_hard_stop(self):
        self.publish()
        self.proof.witness({})
        self.blocked(original="")
        self.proof.witness_available = False
        self.blocked()

    def test_past_signed_head_and_matching_short_log_cannot_establish_freshness(self):
        self.publish(self.event("INVITE_END", self.invite))
        old = self.proof.witness({})
        old_records = list(self.proof.records)
        self.publish()
        self.proof.witness({})
        self.blocked(head=old, records=old_records)
        self.blocked(records=old_records)
        self.blocked(head=None)
        self.proof.records.pop()
        with self.assertRaises(Hold):
            self.proof.witness({})

    def test_modified_or_incomplete_entries_cannot_form_a_live_chain(self):
        self.publish()
        self.proof.witness({})
        a, b = self.proof.records
        for variant in ([a], [b], [a, a], [b, a], [a, b, b], [replace(a, previous="bad"), b],
                        [a, replace(b, decision=replace(b.decision, effective=99))],
                        [a, replace(b, result="CANCELED")], [a, replace(b, mac="0" * 64)]):
            with self.subTest(size=len(variant)):
                self.blocked(records=variant)

    def test_original_and_lineage_are_verified_before_projection(self):
        self.publish()
        self.proof.witness({})
        copy = deepcopy(self.source)
        copy.people[self.b].admin = False
        self.blocked(image=copy)
        self.blocked(image=replace(self.source, lineage=reference()))
        self.blocked(head=replace(self.proof.latest, generation=0))
        self.blocked(proof=IndependentProof(self.source.lineage))

    def test_opaque_reference_and_closed_vocabulary_are_mandatory(self):
        for e in (self.event(subject="same-login"), self.event(action="FREE_TEXT"), self.event(time=0)):
            with self.assertRaises(Hold):
                self.publish(e)
        self.assertEqual([], self.proof.records)

    def test_same_event_reference_cannot_identify_two_people_or_contradict_a_result(self):
        decision = self.publish()
        with self.assertRaises(Hold):
            self.proof.entry(replace(decision, subject=self.c), "PREPARED")
        with self.assertRaises(Hold):
            self.proof.entry(decision, "CANCELED")
        with self.assertRaises(Hold):
            self.proof.entry(self.event(), "CONFIRMED")

    def test_role_membership_invite_and_device_changes_are_resource_scoped(self):
        for scope, action in ((self.b, "ROLE_REMOVE"), (self.c, "ROLE_GRANT"), (self.leader, "LEADER_END"),
                              (self.team, "MEMBER_END"), (self.pending, "PLANNED_ROLE_END"),
                              (self.invite, "INVITE_END"), (self.device, "DEVICE_END"), (self.c, "CREDENTIAL_END")):
            self.publish(self.event(action, scope))
        self.publish(self.event("DEVICE_TRANSFER", self.transferred), Delta(self.transferred, self.c))
        self.publish()
        self.publish(self.event("ERASE"))
        self.proof.witness(self.business)
        work = self.recover()
        self.assertFalse(work.people[self.b].admin)
        self.assertTrue(work.people[self.c].admin)
        self.assertFalse(work.links[self.team].live or work.links[self.leader].leader)
        self.assertTrue(work.links[self.leader].live)
        self.assertFalse(work.links[self.pending].live or work.links[self.invite].live or work.links[self.device].live)
        self.assertEqual(self.c, work.links[self.transferred].owner)
        self.assertFalse(work.links[self.transferred].live)

    def test_restore_needs_current_closure_revocation_and_business_evidence_together(self):
        stale = self.proof.witness({})
        self.publish(self.event("ROLE_GRANT", self.c))
        self.publish(self.event("ROLE_REMOVE", self.b))
        self.publish()
        newcomer, booking = reference(), reference()
        self.publish(self.event("JOIN", newcomer), Delta(newcomer, newcomer, 4))
        event = self.publish(self.event("BOOK", booking), Delta(booking, newcomer, start=15, end=25))
        self.proof.witness(self.business)

        self.blocked(head=stale, records=[], business={})
        self.blocked(records=list(self.proof.records)[:-1])
        self.blocked(business={key: row for key, row in self.business.items() if key != event.case})
        self.blocked(business=self.business | {event.case: replace(self.business[event.case], owner=self.b)})

        work = self.recover()
        self.assertEqual(Account(1, "WITHDRAWN", False, False, False, False), work.people[self.a])
        self.assertFalse(work.people[self.b].admin)
        self.assertTrue(work.people[self.c].admin)
        self.assertEqual(newcomer, work.bookings[booking].owner)
        self.assertTrue(work.bookings[booking].occupied)
        self.assertEqual(60, work.bookings[self.future].refunded)
        self.assert_closed()

    def test_normal_post_backup_booking_and_new_subject_need_their_own_evidence(self):
        self.publish()
        newcomer, booking = reference(), reference()
        self.publish(self.event("JOIN", newcomer), Delta(newcomer, newcomer, 4))
        e = self.publish(self.event("BOOK", booking), Delta(booking, newcomer, start=15, end=25))
        self.proof.witness(self.business)
        self.blocked(business={})
        self.blocked(business=self.business | {e.case: replace(self.business[e.case], owner=self.b)})
        work = self.recover()
        self.assertEqual(4, work.people[newcomer].local_id)
        self.assertEqual(newcomer, work.bookings[booking].owner)
        self.assertTrue(work.bookings[booking].occupied)
        self.assertFalse(work.people[newcomer].admin)
        self.assert_closed()

    def test_witness_cannot_supply_business_rows_absent_from_the_recovery_packet(self):
        booking = reference()
        self.publish(self.event("BOOK", booking), Delta(booking, self.c, start=15, end=25))
        self.proof.witness({})
        self.blocked(business={})

    def test_reused_local_number_missing_reference_and_loss_of_final_admin_block_release(self):
        for number in (1, 3):
            newcomer = reference()
            with self.assertRaises(Hold):
                self.publish(self.event("JOIN", newcomer), Delta(newcomer, newcomer, number))
        with self.assertRaises(Hold):
            self.publish(self.event("WITHDRAW", reference()))
        self.assert_closed()

    def test_even_an_authenticated_effect_cannot_remove_the_only_remaining_administrator(self):
        self.publish()
        self.publish(self.event("PAUSE", self.b))
        self.proof.witness({})
        self.blocked()

    def test_nonzero_authenticated_boundary_prevents_double_application(self):
        self.publish()
        head = self.proof.witness({})
        self.source = replace(deepcopy(self.live), sequence=head.number, boundary=head.last)
        self.pristine = deepcopy(self.source)
        self.tag = self.proof.attest_original(self.source)
        self.publish(self.event("INVITE_END", self.invite))
        self.proof.witness({})
        work = self.recover()
        self.assertEqual(2, len(work.applied))
        self.assertEqual(60, work.bookings[self.future].refunded)
        wrong = replace(self.source, boundary="origin")
        self.blocked(image=wrong, original=self.proof.attest_original(wrong))

    def test_a_preparation_even_with_a_plausible_result_has_no_commit_authority(self):
        e = self.publish(fail="AFTER_COMMIT")
        for receipt in (None, "0" * 64):
            with self.assertRaises(Hold):
                self.proof.entry(e, "CONFIRMED", receipt=receipt)
        with self.assertRaises(Hold):
            self.proof.commit_receipt(e, self.pristine)
        other = self.publish(self.event("INVITE_END", self.invite), fail="AFTER_COMMIT")
        valid_elsewhere = self.proof.commit_receipt(other, self.live)
        with self.assertRaises(Hold):
            self.proof.entry(e, "CONFIRMED", receipt=valid_elsewhere)
        self.assertIn(e.case, self.proof.open_cases)
        self.blocked()

    def test_a_fresh_head_cannot_sanction_substituted_normal_business_rows(self):
        booking = reference()
        original = Delta(booking, self.c, start=10, end=20)
        event = self.publish(self.event("BOOK", booking), original)
        self.business[event.case] = replace(original, owner=self.b)
        self.proof.witness(self.business)
        self.blocked()

    def released(self):
        self.publish()
        h = self.proof.witness({})
        work = self.recover()
        published = self.recover(reconciled=self.proof.authorize(h, work, "reconciled"),
                                 approved=self.proof.authorize(h, work, "approved"))
        self.assertTrue(self.gate.public and self.gate.login)
        return published

    def test_previously_valid_publication_closes_on_loss_of_live_witness(self):
        self.released()
        self.proof.witness_available = False
        self.assert_closed()
        self.proof.witness_available = True
        self.assert_closed()

    def test_another_generation_invalidates_previous_permissions_without_retrying_restore(self):
        self.released()
        self.proof.witness({})
        self.assert_closed()

    def test_replacing_one_verified_record_after_review_invalidates_publication(self):
        self.released()
        self.proof.records[0] = replace(self.proof.records[0], result="CANCELED")
        self.assert_closed()

    def test_reappearing_session_or_changed_privilege_revokes_release(self):
        work = self.released()
        work.sessions = 1
        work.people[self.c].admin = True
        self.assert_closed()

    def test_signed_snapshot_past_a_close_must_still_match_independent_outcomes(self):
        self.publish()
        h = self.proof.witness({})
        covered = replace(deepcopy(self.live), sequence=h.number, boundary=h.last)
        self.assertEqual(60, self.recover(image=covered,
                                         original=self.proof.attest_original(covered)).bookings[self.future].refunded)
        for what in ("role", "refund", "status", "removed", "session_credential"):
            wrong = deepcopy(covered)
            if what == "role":
                wrong.people[self.a].admin = True
            elif what == "refund":
                wrong.bookings[self.future].refunded = 0
            elif what == "status":
                wrong.people[self.a].status = "ACTIVE"
            elif what == "removed":
                del wrong.bookings[self.started]
            else:
                wrong.people[self.a].credential = True
            with self.subTest(what=what):
                self.blocked(image=wrong, original=self.proof.attest_original(wrong))

    def test_an_altered_booking_time_must_not_recompute_a_different_refund(self):
        self.publish()
        self.proof.witness({})
        altered = deepcopy(self.source)
        altered.bookings[self.future].start = 10
        self.blocked(image=altered, original=self.proof.attest_original(altered))

    def test_mismatched_or_missing_closure_receipt_cannot_be_inferred_from_the_restore(self):
        event = self.publish()
        self.proof.witness({})
        receipt = self.proof._withdrawals.pop(event.case)
        self.blocked()
        self.proof._withdrawals[event.case] = replace(receipt, refunds=())
        self.blocked()

    def test_two_approvals_pin_both_verified_image_and_live_head(self):
        self.publish()
        head = self.proof.witness({})
        work = self.recover()
        self.assert_closed()
        review = self.proof.authorize(head, work, "reconciled")
        release = self.proof.authorize(head, work, "approved")
        self.blocked(reconciled=review)
        self.blocked(reconciled=review, approved=review)
        self.blocked(reconciled=True, approved=True)
        self.recover(reconciled=review, approved=release)
        self.assertTrue(self.gate.public and self.gate.login)
        self.assertFalse(self.gate.workers or self.gate.sending)
        self.proof.witness({})
        self.blocked(reconciled=review, approved=release)
