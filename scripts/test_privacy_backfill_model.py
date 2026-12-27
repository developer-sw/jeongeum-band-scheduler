from dataclasses import replace
import unittest

from privacy_backfill_model import Item, Simulation, Snapshot, Subject, preview
from privacy_recovery_model import Hold, reference


class BackfillTest(unittest.TestCase):
    def setUp(self):
        self.first, self.second, self.new, self.paused, self.pending, self.later = [reference() for _ in range(6)]
        self.subjects = (Subject(self.first, "WITHDRAWN", 1), Subject(self.second, "WITHDRAWN", 3),
                         Subject(self.new, "ACTIVE", 2), Subject(self.paused, "INACTIVE", 0),
                         Subject(self.pending, "PENDING", 0), Subject(self.later, "WITHDRAWN", 5, False))
        self.items = tuple(Item(reference(), p.ref, kind) for p in self.subjects
                           for kind in ("ROSTER", "INVITE", "INBOX", "BINDING", "AUDIT", "PUBLIC", "LEDGER"))
        self.source = Snapshot(reference(), self.subjects, self.items)
        self.runner = Simulation()
        self.plan = preview(self.source)
        self.scope, self.ticket = self.authorize(self.plan)

    def authorize(self, plan):
        review = self.runner.review(plan, plan.exceptions)
        scope = self.runner.scope(plan, review)
        return scope, self.runner.approval(plan, scope)

    def step(self, snapshot, **kwargs):
        return self.runner.step(snapshot, self.plan, self.scope, self.ticket, **kwargs)

    def test_read_only_zero_and_only_approved_legacy_rows(self):
        zero = replace(self.source, subjects=self.subjects[2:], items=self.items[14:])
        plan = preview(zero)
        self.assertEqual((), plan.cases)
        self.assertEqual((), plan.counts)
        self.assertIs(zero, self.runner.step(zero, plan, *self.authorize(plan)))
        self.assertEqual({"SUBJECT": 2, "INVITE": 2, "BINDING": 2, "INBOX": 2, "ROSTER": 2}, dict(self.plan.counts))
        self.assertEqual(self.source, Snapshot(self.source.lineage, self.subjects, self.items))

    def test_no_repeated_withdrawal_and_persons_rejoining_or_waiting_are_untouched(self):
        work = self.step(self.step(self.source))
        self.assertEqual(2, work.historical_withdrawals)
        self.assertEqual(self.source.business_revisions, work.business_revisions)
        self.assertEqual(self.subjects[2:], work.subjects[2:])
        for before, after in zip(self.items, work.items):
            if before.kind in {"PUBLIC", "AUDIT", "LEDGER"} or before.owner not in {self.first, self.second}:
                self.assertEqual(before, after)
            else:
                self.assertFalse(after.payload)
                self.assertEqual(before.version + 1, after.version)
        self.assertIs(work, self.step(work))

    def test_review_excludes_unattributed_conflicting_or_disputed_members(self):
        orphan = Item(reference(), None, "INVITE")
        conflict = Item(reference(), self.first, "INVITE", roster_owner=self.new)
        disputed = Item(reference(), self.second, "BINDING", disputed=True)
        plan = preview(replace(self.source, items=self.items + (orphan, conflict, disputed)))
        self.assertEqual((), plan.cases)
        self.assertEqual(5, len(plan.exceptions))
        with self.assertRaises(Hold):
            self.runner.review(plan, ())
        self.assertEqual(plan.original, self.runner.step(plan.original, plan, *self.authorize(plan)))

    def test_hold_unverified_effect_and_partial_state_never_enter_the_scope(self):
        for delta in (dict(protected=True), dict(active_rights=True), dict(confirmed_at=None), dict(payload=False)):
            copy = replace(self.source, subjects=(replace(self.subjects[0], **delta),) + self.subjects[1:])
            plan = preview(copy)
            self.assertEqual([self.second], [key for key, _ in plan.cases])
            self.assertTrue(plan.exceptions)
            result = self.runner.step(copy, plan, *self.authorize(plan))
            self.assertEqual(copy.subjects[0], result.subjects[0])

    def test_approvals_are_bound_to_a_complete_immutable_plan(self):
        wrong = replace(self.plan, counts=(("SUBJECT", 1),))
        for scope, ticket, plan in ((None, None, self.plan), (self.scope, None, self.plan),
                                    (self.scope, self.scope, self.plan), (self.scope, self.ticket, wrong),
                                    (self.scope, self.ticket, replace(self.plan, cases=self.plan.cases[::-1]))):
            with self.assertRaises(Hold):
                self.runner.step(self.source, plan, scope, ticket)
        with self.assertRaises(Hold):
            Simulation().step(self.source, self.plan, self.scope, self.ticket)

    def test_precommit_status_change_new_item_transfer_or_row_version_drift_stops_everything(self):
        for change in (replace(self.source, subjects=(replace(self.subjects[0], status="ACTIVE"),) + self.subjects[1:]),
                       replace(self.source, subjects=(replace(self.subjects[0], version=8),) + self.subjects[1:]),
                       replace(self.source, items=self.items + (Item(reference(), self.first, "INBOX"),)),
                       replace(self.source, items=self.items[:-1]),
                       replace(self.source, items=(replace(self.items[0], owner=self.new),) + self.items[1:]),
                       replace(self.source, lineage=reference())):
            with self.assertRaises(Hold):
                self.step(change)
            self.assertEqual((), change.completed)

    def test_under_or_over_count_never_commits_a_partial_case(self):
        for fault in ("FEWER", "EXTRA", "INTERRUPTED"):
            with self.assertRaises(Hold):
                self.step(self.source, fault=fault)
            self.assertTrue(all(s.payload for s in self.source.subjects))
            self.assertEqual((), self.source.completed)

    def test_resume_uses_only_committed_cases_and_cannot_skip_work(self):
        first = self.step(self.source)
        self.assertEqual(1, len(first.completed))
        with self.assertRaises(Hold):
            self.step(first, fault="INTERRUPTED")
        for invalid in (replace(first, batch=None), replace(first, completed=()), replace(first, items=self.source.items),
                        replace(first, completed=(self.plan.cases[1][0],))):
            with self.assertRaises(Hold):
                self.step(invalid)
        self.assertEqual(self.step(self.step(self.source)), self.step(first))

    def test_uncertain_cutover_and_wrong_flag_types_fail_closed_even_when_python_equality_matches(self):
        for value in (None, "False", 1):
            first = replace(self.subjects[0], prior_to_rollout=value)
            with self.assertRaises(Hold):
                preview(replace(self.source, subjects=(first,) + self.subjects[1:]))
        invalid = replace(self.items[0], disputed=0)
        modified = replace(self.source, items=(invalid,) + self.items[1:])
        with self.assertRaises(Hold):
            preview(modified)
        with self.assertRaises(Hold):
            self.step(modified)

    def test_reused_keys_and_unknown_item_types_stop_before_review(self):
        for item in (self.items[1], Item(reference(), self.first, "UNKNOWN"),
                     Item(self.new, self.first, "ROSTER"), Item(reference(), "same-name", "INVITE")):
            with self.assertRaises(Hold):
                preview(replace(self.source, items=self.items + (item,)))
