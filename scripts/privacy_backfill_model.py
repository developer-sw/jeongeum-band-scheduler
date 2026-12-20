"""In-memory decision model, never an operational backfill. No SQL, URLs, files or account fields."""
from collections import Counter
from dataclasses import asdict, dataclass, replace
from secrets import token_bytes

from privacy_recovery_model import Hold, digest, opaque, require, sign


@dataclass(frozen=True)
class Subject:
    ref: str
    status: str
    version: int
    prior_to_rollout: bool = True
    confirmed_at: int | None = 10
    protected: bool = False
    # Version-only synthetic evidence. Never store the credentials, texts or device material here.
    payload: bool = True
    active_rights: bool = False


@dataclass(frozen=True)
class Item:
    ref: str
    owner: str | None
    kind: str
    version: int = 0
    roster_owner: str | None = None
    payload: bool = True
    disputed: bool = False


@dataclass(frozen=True)
class Snapshot:
    lineage: str
    subjects: tuple[Subject, ...]
    items: tuple[Item, ...]
    # Sentinels stand for protected ledgers, unrelated normal activity and historical close calls.
    business_revisions: tuple[int, ...] = (2, 3, 5)
    historical_withdrawals: int = 2
    batch: str | None = None
    completed: tuple[str, ...] = ()


@dataclass(frozen=True)
class Plan:
    original: Snapshot
    cases: tuple[tuple[str, tuple[str, ...]], ...]
    exceptions: tuple[tuple[str, str], ...]
    counts: tuple[tuple[str, int], ...]

    @property
    def fingerprint(self):
        return digest(asdict(self))


KINDS = {"ROSTER", "INVITE", "INBOX", "BINDING"}
UNTOUCHED = {"LEDGER", "PUBLIC", "AUDIT"}


def preview(snapshot):
    require(snapshot.batch is None and not snapshot.completed and opaque(snapshot.lineage))
    identifiers = [s.ref for s in snapshot.subjects] + [i.ref for i in snapshot.items]
    require(len(identifiers) == len(set(identifiers)) and all(opaque(k) for k in identifiers))
    subjects = {s.ref: s for s in snapshot.subjects}
    problems, counts = set(), Counter()
    review, owned = set(), {}
    for x in snapshot.items:
        require(x.kind in KINDS | UNTOUCHED and type(x.version) is int and x.version >= 0)
        require(type(x.disputed) is bool and type(x.payload) is bool)
        require(x.owner is None or opaque(x.owner))
        require(x.roster_owner is None or opaque(x.roster_owner))
        if x.kind in UNTOUCHED:
            continue
        if (x.owner not in subjects or x.disputed or
                (x.roster_owner is not None and x.roster_owner != x.owner)):
            problems.add((x.ref, "BINDING_REVIEW"))
            review.update(k for k in (x.owner, x.roster_owner) if k in subjects)
        else:
            owned.setdefault(x.owner, []).append(x)
    cases = []
    for subject in sorted(snapshot.subjects, key=lambda x: x.ref):
        require(subject.status in {"ACTIVE", "INACTIVE", "PENDING", "WITHDRAWN"})
        require(type(subject.version) is int and subject.version >= 0)
        require(all(type(flag) is bool for flag in
                    (subject.prior_to_rollout, subject.protected, subject.payload, subject.active_rights)))
        if subject.status != "WITHDRAWN" or not subject.prior_to_rollout:
            continue
        children = owned.get(subject.ref, [])
        if (subject.ref in review or subject.protected or subject.active_rights or
                type(subject.confirmed_at) is not int or subject.confirmed_at <= 0):
            problems.add((subject.ref, "CASE_REVIEW"))
        elif not subject.payload:
            if any(i.payload for i in children):
                problems.add((subject.ref, "PARTIAL_STATE"))
        elif any(not i.payload for i in children) or sum(i.kind == "ROSTER" for i in children) > 1:
            problems.add((subject.ref, "PARTIAL_STATE"))
        else:
            cases.append((subject.ref, tuple(sorted(i.ref for i in children))))
            counts["SUBJECT"] += 1
            counts.update(i.kind for i in children)
    return Plan(snapshot, tuple(cases), tuple(sorted(problems)), tuple(sorted(counts.items())))


class Simulation:
    """Scope approval and execution approval are distinct and cover one exact reviewed plan."""
    def __init__(self):
        self._review, self._scope, self._execute = (token_bytes(32) for _ in range(3))

    def review(self, plan, acknowledged_exceptions):
        require(plan == preview(plan.original))
        require(tuple(acknowledged_exceptions) == plan.exceptions)
        return sign(self._review, "exceptions-excluded", plan.fingerprint)

    def scope(self, plan, reviewed):
        require(reviewed == self.review(plan, plan.exceptions))
        return sign(self._scope, "exact-scope", [plan.fingerprint, reviewed])

    def approval(self, plan, scope):
        require(scope == self.scope(plan, self.review(plan, plan.exceptions)))
        return sign(self._execute, "separate-run", [plan.fingerprint, scope])

    @staticmethod
    def _expected(plan, finished):
        if not finished:
            return plan.original
        subjects = {p for p, _ in plan.cases[:finished]}
        items = {k for _, ids in plan.cases[:finished] for k in ids}
        before = plan.original
        return replace(before,
                       subjects=tuple(replace(x, payload=False, version=x.version + 1) if x.ref in subjects else x
                                      for x in before.subjects),
                       items=tuple(replace(x, payload=False, version=x.version + 1) if x.ref in items else x
                                   for x in before.items),
                       batch=plan.fingerprint, completed=tuple(p for p, _ in plan.cases[:finished]))

    def step(self, snapshot, plan, scope, approval, *, fault=None):
        """One atomic synthetic subject. A mismatch raises Hold, returning no changed state."""
        require(fault in (None, "INTERRUPTED", "FEWER", "EXTRA"))
        require(approval == self.approval(plan, scope))
        done = len(snapshot.completed)
        require(done <= len(plan.cases) and snapshot == self._expected(plan, done))
        # Numeric booleans must not compare equal to versions or policy flags on resume.
        require(digest(asdict(snapshot)) == digest(asdict(self._expected(plan, done))))
        if done == len(plan.cases):
            return snapshot
        subject, expected_children = plan.cases[done]
        require(subject not in snapshot.completed)
        affected = [s for s in snapshot.subjects if s.ref == subject and s.status == "WITHDRAWN"
                    and s.payload and s.prior_to_rollout and not s.active_rights]
        children = [i for i in snapshot.items if i.owner == subject and i.kind in KINDS and i.payload]
        require(len(affected) == 1 and tuple(sorted(i.ref for i in children)) == expected_children)
        changed = tuple(replace(s, payload=False, version=s.version + 1) if s.ref == subject else s
                        for s in snapshot.subjects)
        if fault == "INTERRUPTED":
            raise Hold("work copy discarded")
        updates = [i.ref for i in children]
        count = len(updates) + {"FEWER": -1, "EXTRA": 1}.get(fault, 0)
        require(count == len(expected_children))
        items = tuple(replace(i, payload=False, version=i.version + 1) if i.ref in updates else i
                      for i in snapshot.items)
        result = replace(snapshot, subjects=changed, items=items, batch=plan.fingerprint,
                         completed=snapshot.completed + (subject,))
        require(result == self._expected(plan, done + 1))
        if done + 1 == len(plan.cases):
            actual = Counter({"SUBJECT": len(result.completed)})
            actual.update(b.kind for a, b in zip(plan.original.items, result.items) if a.payload and not b.payload)
            require(tuple(sorted(actual.items())) == plan.counts)
        return result
