"""Synthetic safety model only. No database driver, I/O, network, server or operational switch.

Times are integer UTC ticks. All subject/resource references in the journal are opaque
UUIDs scoped to the source lineage. Local sequence numbers are never replay keys.
"""
from copy import deepcopy
from dataclasses import asdict, dataclass, field, replace
from hashlib import sha256
import hmac
import json
from secrets import token_bytes
from uuid import UUID, uuid4


class Hold(Exception):
    """The working copy stays in quarantine. Nothing here authorizes a real release."""


def require(condition):
    if not condition:
        raise Hold("proof incomplete")


def reference():
    return str(uuid4())


def opaque(value):
    try:
        return isinstance(value, str) and len(value) == 36 and str(UUID(value)) == value and UUID(value).version == 4
    except ValueError:
        return False


def digest(data):
    return sha256(json.dumps(data, sort_keys=True, separators=(",", ":")).encode()).hexdigest()


def sign(key, purpose, data):
    # Ephemeral independent keys model authenticated channels, not operational key custody.
    return hmac.digest(key, (purpose + "/" + digest(data)).encode(), "sha256").hex()


@dataclass
class Account:
    local_id: int
    status: str = "ACTIVE"
    admin: bool = False
    raw: bool = True
    credential: bool = True
    inbox: bool = True


@dataclass
class Link:
    owner: str
    kind: str
    live: bool = True
    leader: bool = False


@dataclass
class Booking:
    owner: str
    start: int
    end: int
    debit: int
    personal: bool = True
    occupied: bool = True
    refunded: int = 0
    canceled: bool = False


@dataclass
class Image:
    lineage: str
    people: dict[str, Account]
    links: dict[str, Link]
    bookings: dict[str, Booking]
    sessions: int = 2
    csrf: int = 2
    dispatch: int = 3
    leases: int = 1
    sequence: int = 0
    boundary: str = "origin"
    applied: list[str] = field(default_factory=list)
    high_water: int = 0


# A different approved history source must supply lost business rows. Nothing can
# reconstruct a booking's times or a new account from a withdrawal journal alone.
@dataclass(frozen=True)
class Delta:
    resource: str
    owner: str
    number: int = 0
    start: int = 0
    end: int = 0


ACTIONS = {"WITHDRAW", "ERASE", "PAUSE", "ROLE_REMOVE", "ROLE_GRANT", "MEMBER_END",
           "LEADER_END", "PLANNED_ROLE_END", "INVITE_END", "DEVICE_END", "DEVICE_TRANSFER",
           "CREDENTIAL_END", "JOIN", "BOOK"}


@dataclass(frozen=True)
class Decision:
    case: str
    subject: str
    action: str
    effective: int

    def check(self):
        try:
            require(opaque(self.case) and opaque(self.subject) and self.action in ACTIONS)
            require(type(self.effective) is int and self.effective > 0)
        except (ValueError, TypeError) as exc:
            raise Hold("invalid decision") from exc


@dataclass(frozen=True)
class Record:
    number: int
    decision: Decision
    result: str
    previous: str
    mac: str = ""


@dataclass(frozen=True)
class Head:
    lineage: str
    number: int
    last: str
    business: str
    generation: int
    mac: str = ""


def apply(image, event, delta=None):
    """Purely synthetic result projection. Caller has already verified the transaction."""
    event.check()
    key, action, at = event.subject, event.action, event.effective
    require(event.case not in image.applied)
    if action in {"JOIN", "BOOK", "DEVICE_TRANSFER"}:
        require(isinstance(delta, Delta) and delta.resource == key)
    else:
        require(delta is None)
    if action == "JOIN":
        require(key not in image.people and delta.owner == key and delta.number > image.high_water)
        image.people[key] = Account(delta.number)
        image.high_water = delta.number
    elif action == "BOOK":
        require(key not in image.bookings and delta.owner in image.people and delta.start < delta.end)
        require(image.people[delta.owner].status == "ACTIVE")
        image.bookings[key] = Booking(delta.owner, delta.start, delta.end, 60)
    elif action in {"LEADER_END", "MEMBER_END", "PLANNED_ROLE_END", "INVITE_END", "DEVICE_END", "DEVICE_TRANSFER"}:
        link = image.links.get(key)
        kind = {"LEADER_END": "TEAM", "MEMBER_END": "TEAM", "PLANNED_ROLE_END": "PLANNED",
                "INVITE_END": "INVITE", "DEVICE_END": "DEVICE", "DEVICE_TRANSFER": "DEVICE"}[action]
        require(link is not None and link.kind == kind)
        if action == "DEVICE_TRANSFER":
            require(link.live and delta.owner in image.people and image.people[delta.owner].status == "ACTIVE")
            link.owner = delta.owner
        elif action == "LEADER_END":
            link.leader = False
        else:
            link.leader = link.live = False
    else:
        person = image.people.get(key)
        require(person is not None)
        if action == "WITHDRAW":
            require(person.status in {"ACTIVE", "INACTIVE"})
            person.status = "WITHDRAWN"
            person.admin = person.raw = person.credential = person.inbox = False
            for link in image.links.values():
                if link.owner == key:
                    link.leader = link.live = False
            for booking in image.bookings.values():
                if (booking.owner == key and booking.personal and not booking.canceled
                        and booking.occupied and at < booking.end):
                    booking.canceled, booking.occupied = True, False
                    booking.refunded = booking.debit if at < booking.start else 0
        elif action == "ERASE":
            require(person.status == "WITHDRAWN")
            person.raw = person.inbox = person.credential = False
        elif action == "PAUSE":
            require(person.status == "ACTIVE")
            person.status = "INACTIVE"
        elif action == "CREDENTIAL_END":
            person.credential = False
        elif action in {"ROLE_GRANT", "ROLE_REMOVE"}:
            require(person.status == "ACTIVE")
            person.admin = action == "ROLE_GRANT"
        else:
            raise Hold("unknown effect")
    image.applied.append(event.case)


def validate(image):
    keys = list(image.people) + list(image.links) + list(image.bookings)
    require(len(keys) == len(set(keys)) and all(opaque(k) for k in keys))
    ids = [p.local_id for p in image.people.values()]
    require(ids and len(ids) == len(set(ids)) and min(ids) > 0 and image.high_water >= max(ids))
    require(any(p.status == "ACTIVE" and p.admin for p in image.people.values()))
    for k, p in image.people.items():
        require(p.status in {"ACTIVE", "INACTIVE", "WITHDRAWN"})
        if p.status == "WITHDRAWN":
            require(not (p.raw or p.admin or p.credential or p.inbox))
            require(not any(link.live and link.owner == k for link in image.links.values()))
    for link in image.links.values():
        require(link.owner in image.people and link.kind in {"TEAM", "DEVICE", "INVITE", "PLANNED"})
        require(not link.leader or link.live and link.kind == "TEAM")
    for booking in image.bookings.values():
        require(booking.owner in image.people and booking.start < booking.end)
        require(booking.debit in (0, 60) and booking.refunded in (0, booking.debit))
        require(not booking.canceled or not booking.occupied)
        require(not booking.refunded or booking.canceled)


def isolate(image):
    image.sessions = image.csrf = image.leases = image.dispatch = 0
    for p in image.people.values():
        p.credential = False
    for link in image.links.values():
        if link.kind in {"DEVICE", "INVITE"}:
            link.live = False


@dataclass(frozen=True)
class Receipt:
    mac: str
    # Only an event's still-relevant personal booking references and actual refund results.
    refunds: tuple[tuple[str, int], ...] = ()


def refunds_at_closure(image, event):
    if event.action != "WITHDRAW":
        return ()
    p = image.people.get(event.subject)
    require(p is not None and p.status == "WITHDRAWN" and not (p.admin or p.raw or p.credential or p.inbox))
    require(not any(link.live for link in image.links.values() if link.owner == event.subject))
    results = []
    for key, b in image.bookings.items():
        if b.owner == event.subject and b.personal and b.end > event.effective:
            require(b.canceled and not b.occupied and b.refunded in (0, b.debit))
            results.append((key, b.refunded))
    return tuple(sorted(results))


class IndependentProof:
    """Three simulated trust domains. Never reconstruct the live witness from the restore."""
    def __init__(self, lineage):
        require(opaque(lineage))
        self.lineage = lineage
        self._archive, self._journal, self._witness = (token_bytes(32) for _ in range(3))
        self.records = []
        self.latest = None
        self.open_cases = {}
        self.ended = {}
        self.denied = set()
        self.gap = False
        self.witness_available = True
        self.generation = 0
        self._tail = (0, "origin")  # monotonic witness, independent of the retrieved records
        self._reviewer, self._owner = token_bytes(32), token_bytes(32)
        self._outcome = token_bytes(32)
        self._business_receipts = {}
        self._withdrawals = {}  # a distinct outcome channel, never inferred from the restored DB

    def attest_original(self, image):
        require(image.lineage == self.lineage)
        return sign(self._archive, "snapshot-v1", asdict(image))

    def commit_receipt(self, decision, committed, delta=None):
        """Simulate a trusted commit observer, separate from a recovery client's assertions."""
        require(self.open_cases.get(decision.case) == decision)
        require(committed.lineage == self.lineage and committed.applied[-1:] == [decision.case])
        return self._receipt(decision, delta, refunds_at_closure(committed, decision))

    def _receipt(self, event, delta, refunds=()):
        business = event.action in {"JOIN", "BOOK", "DEVICE_TRANSFER"}
        require((business and isinstance(delta, Delta)) or (not business and delta is None))
        return Receipt(sign(self._outcome, "commit",
                            [self.lineage, asdict(event), asdict(delta) if delta else None, refunds]), refunds)

    def entry(self, decision, result, *, receipt=None, delta=None):
        decision.check()
        require(result in {"PREPARED", "CONFIRMED", "CANCELED"})
        case = decision.case
        old = next((r for r in self.records if r.decision.case == case and r.result == result), None)
        if old:
            require(old.decision == decision)
            return old
        require(case not in self.ended)
        if result == "PREPARED":
            require(case not in self.open_cases)
            self.open_cases[case] = decision
        else:
            require(self.open_cases.get(case) == decision)
            if result == "CONFIRMED":
                require(isinstance(receipt, Receipt) and receipt == self._receipt(decision, delta, receipt.refunds))
                if decision.action == "WITHDRAW":
                    self._withdrawals[case] = receipt
                if delta is not None:
                    self._business_receipts[case] = receipt
            del self.open_cases[case]
            self.ended[case] = result
        self.latest = None
        number, previous = self._tail
        require(number == len(self.records))
        draft = Record(len(self.records) + 1, decision, result, previous)
        entry = replace(draft, mac=sign(self._journal, self.lineage, asdict(draft)))
        self.records.append(entry)
        self._tail = (entry.number, entry.mac)
        return entry

    def decide(self, image, event, fail_at=None, delta=None):
        """Simulate a trusted local decision and independently acknowledged publication."""
        require(fail_at in (None, "BEFORE_PREPARE", "DB_ABORT", "AFTER_COMMIT"))
        event.check()
        if event.action in {"WITHDRAW", "PAUSE", "CREDENTIAL_END"}:
            self.denied.add(event.subject)  # immediate containment independent of publication
        if fail_at == "BEFORE_PREPARE":
            self.gap = True
            self.latest = None
            return image
        self.entry(event, "PREPARED")
        if event.case in self.ended:
            require((self.ended[event.case] == "CONFIRMED") == (event.case in image.applied))
            return image
        if fail_at == "DB_ABORT":
            self.entry(event, "CANCELED")
            return image
        work = deepcopy(image)
        apply(work, event, delta)
        if fail_at != "AFTER_COMMIT":
            receipt = self.commit_receipt(event, work, delta)
            self.entry(event, "CONFIRMED", receipt=receipt, delta=delta)
        return work

    def witness(self, approved_business_history):
        require(self.witness_available and not self.gap and not self.open_cases)
        self.generation += 1
        business = digest({k: asdict(v) for k, v in approved_business_history.items()})
        count, current = self._tail
        require(len(self.records) == count and (not count or self.records[-1].mac == current))
        head = Head(self.lineage, count, current, business, self.generation)
        self.latest = replace(head, mac=sign(self._witness, "live-head", asdict(head)))
        return self.latest

    def authorize(self, head, reviewed, purpose):
        self.require_current(head)
        require(purpose in {"reconciled", "approved"})
        key = self._reviewer if purpose == "reconciled" else self._owner
        return sign(key, purpose, [head.mac, asdict(reviewed)])

    def require_current(self, head):
        require(self.witness_available and not self.gap and self.latest is not None and head == self.latest)
        require(head.lineage == self.lineage and not self.open_cases and (head.number, head.last) == self._tail)
        require(head.generation == self.generation and len(self.records) == head.number)
        previous = "origin"
        for n, row in enumerate(self.records, 1):
            require(row.number == n and row.previous == previous)
            require(hmac.compare_digest(row.mac, sign(self._journal, self.lineage, asdict(replace(row, mac="")))))
            previous = row.mac
        require(previous == head.last)
        require(hmac.compare_digest(head.mac, sign(self._witness, "live-head", asdict(replace(head, mac="")))))

    def check_closures(self, work, records):
        for row in records:
            e = row.decision
            if row.result == "CONFIRMED" and e.action == "WITHDRAW":
                refunds = refunds_at_closure(work, e)
                require(self._withdrawals.get(e.case) == self._receipt(e, None, refunds))

    def verify(self, image, original, records, head, business):
        # Authenticate the untouched source before taking any recovery action.
        require(hmac.compare_digest(self.attest_original(image), original))
        self.require_current(head)
        require(head.business == digest({k: asdict(v) for k, v in business.items()}))
        require(head.number == len(records) and type(image.sequence) is int and 0 <= image.sequence <= len(records))
        prior, pending, resolved, effects = "origin", {}, set(), []
        require(image.sequence > 0 or image.boundary == prior and not image.applied)
        for number, row in enumerate(records, 1):
            require(row.number == number and row.previous == prior)
            require(hmac.compare_digest(row.mac, sign(self._journal, self.lineage, asdict(replace(row, mac="")))))
            e = row.decision
            e.check()
            require(e.case not in resolved)
            if row.result == "PREPARED":
                require(e.case not in pending)
                pending[e.case] = e
            else:
                require(row.result in {"CONFIRMED", "CANCELED"} and pending.pop(e.case, None) == e)
                resolved.add(e.case)
                if row.result == "CONFIRMED":
                    effects.append(e)
            prior = row.mac
            if number == image.sequence:
                require(not pending and prior == image.boundary and [e.case for e in effects] == image.applied)
        require(not pending and prior == head.last)
        todo = effects[len(image.applied):]
        require({e.case for e in todo if e.action in {"BOOK", "JOIN", "DEVICE_TRANSFER"}} == set(business))
        for event in todo:
            if event.case in business:
                require(self._business_receipts.get(event.case) == self._receipt(event, business[event.case]))
        return todo


class Quarantine:
    """Permit a reviewed copy only while the live witness and both sign-offs still match."""
    workers = False
    sending = False

    def __init__(self):
        self._permit = None

    @property
    def public(self):
        if not self._permit:
            return False
        proof, head, work, review, owner = self._permit
        try:
            require(review == proof.authorize(head, work, "reconciled"))
            require(owner == proof.authorize(head, work, "approved"))
        except (Hold, TypeError, ValueError, AttributeError):
            self._permit = None
            return False
        return True

    @property
    def login(self):
        return self.public

    def recover(self, proof, image, original, records, head, business, *, reconciled=False, approved=False):
        self._permit = None
        todo = proof.verify(image, original, records, head, business)
        work = deepcopy(image)
        for event in todo:
            apply(work, event, business.get(event.case))
        work.sequence, work.boundary = head.number, head.last
        # Also validate signed snapshots already beyond a withdrawal. Never re-run their closure.
        proof.check_closures(work, records)
        isolate(work)
        validate(work)
        require(not (work.sessions or work.csrf or work.leases or work.dispatch))
        require(not any(p.credential for p in work.people.values()))
        require(not any(x.live for x in work.links.values() if x.kind in {"INVITE", "DEVICE"}))
        proof.require_current(head)
        if reconciled or approved:
            require(reconciled == proof.authorize(head, work, "reconciled"))
            require(approved == proof.authorize(head, work, "approved"))
            self._permit = (proof, head, work, reconciled, approved)  # only separately verified NEW credentials
            # Enabling fresh jobs or external sending is a different approval, outside this model.
        return work
