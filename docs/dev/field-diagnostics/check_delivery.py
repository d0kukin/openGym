"""Local experiment with one pinned, synthetic Lab export. No network access."""
import argparse
import gzip
import hashlib
import json
import sqlite3
import tempfile
from pathlib import Path
from zipfile import ZipFile


FIXTURE_SHA256 = "d6bc237b4768567c7cdfe552a5b2016918ff1f2fd1019ca47124b7b8e60bcbe3"
KEYS = ("seq", "timeMs", "kind", "generation", "status", "hex", "setRef", "side")
STREAM = "d2c35981-2aa5-40d4-a29e-7257b218a3f9"  # A constant for this fixture only.


def check(condition, message):
    if not condition:
        raise ValueError(message)


def encode(obj):
    return json.dumps(obj, sort_keys=True, separators=(",", ":")).encode()


def load_fixture(path):
    check(path.stat().st_size < 1024 * 1024, "Expected the Lab.2 test archive")
    check(hashlib.sha256(path.read_bytes()).hexdigest() == FIXTURE_SHA256, "Expected the Lab.2 test archive")
    with ZipFile(path) as archive:
        data = json.loads(archive.read("openGym-Lab-ble-tests/locked.json"))
    events = data["events"]
    check(all(e["seq"] == n for n, e in enumerate(events)), "Source sequence gap")
    check(events[-1]["kind"] == "stop" and data["summary"]["reason"] == "manual", "Missing fixture end")
    return [{k: e[k] for k in KEYS if k in e} for e in events]


def batches(events, seconds):
    result = {}
    slot = 0
    for event in events:
        # A notification can precede the subscription ACK. Never reorder the capture by time.
        slot = max(slot, int(event["timeMs"] // (seconds * 1000)))
        result.setdefault(slot, []).append(event)
    return result


def measure(events):
    for seconds in (1, 5, 15, 30, 60):
        chunks = batches(events, seconds)
        bodies = (encode({"schema": 1, "stream": STREAM, "events": batch}) for batch in chunks.values())
        size = sum(len(gzip.compress(body, compresslevel=6, mtime=0)) for body in bodies)
        print(f"{seconds:2}s: {len(chunks):4} batches, {size:6} gzip bytes")


def next_missing(db, stream):
    # O(n) reference check for a small example. A production receiver would persist the cursor.
    rows = db.execute("SELECT seq FROM event WHERE stream=? ORDER BY seq", (stream,))
    cursor = 0
    for (seq,) in rows:
        if seq != cursor:
            break
        cursor += 1
    return cursor


def receive(db, stream, batch):
    with db:
        closed = db.execute("SELECT 1 FROM final WHERE stream=?", (stream,)).fetchone()
        for event in batch:
            key = (stream, event["seq"])
            payload = encode(event)
            old = db.execute("SELECT payload FROM event WHERE stream=? AND seq=?", key).fetchone()
            if old:
                check(old[0] == payload, "Conflicting event")
            else:
                check(not closed, "Closed stream")
                db.execute("INSERT INTO event VALUES(?,?,?)", (*key, payload))
    return next_missing(db, stream)  # Return only after committing.


def finish(db, stream, count, reason):
    with db:
        received = db.execute("SELECT count(*) FROM event WHERE stream=?", (stream,)).fetchone()[0]
        check(next_missing(db, stream) == count == received, "Incomplete stream")
        old = db.execute("SELECT n, reason FROM final WHERE stream=?", (stream,)).fetchone()
        if old:
            check(old == (count, reason), "Conflicting closure")
        else:
            db.execute("INSERT INTO final VALUES(?,?,?)", (stream, count, reason))


def expect_error(message, fn, *args):
    try:
        fn(*args)
    except ValueError as error:
        check(str(error) == message, f"Unexpected error: {error}")
        return
    raise AssertionError(f"Expected rejection: {message}")


def exercise(events, path):
    db = sqlite3.connect(path)
    try:
        db.executescript("""
            CREATE TABLE event(stream TEXT, seq INTEGER, payload BLOB NOT NULL, PRIMARY KEY(stream,seq));
            CREATE TABLE final(stream TEXT PRIMARY KEY, n INTEGER NOT NULL, reason TEXT NOT NULL);
        """)
        deferred = []
        for slot, batch in batches(events, 15).items():
            if 20 <= slot < 60:  # Minutes 5 to 15 offline, then later batches arrive first.
                deferred.append(batch)
                continue
            cursor = receive(db, STREAM, batch)
            if deferred:
                check(cursor == deferred[0][0]["seq"], "Acknowledged across a gap")
        expect_error("Incomplete stream", finish, db, STREAM, len(events), "manual")
        for batch in reversed(deferred):
            cursor = receive(db, STREAM, batch)
            db.close()  # Lose the reply, reopen the file, resend the identical batch.
            db = sqlite3.connect(path)
            check(receive(db, STREAM, batch) == cursor, "Reply changed on retry")
        original = next(e for e in events if e["kind"] == "measurement")
        expect_error("Conflicting event", receive, db, STREAM, [dict(original, hex="0000")])
        finish(db, STREAM, len(events), "manual")
        finish(db, STREAM, len(events), "manual")
        check(receive(db, STREAM, [original]) == len(events), "Late replay changed closure")
        expect_error("Conflicting closure", finish, db, STREAM, len(events), "interrupted")
        expect_error("Closed stream", receive, db, STREAM, [dict(original, seq=len(events))])
        stored = db.execute("SELECT payload FROM event WHERE stream=? ORDER BY seq", (STREAM,))
        check([json.loads(row[0]) for row in stored] == events, "Replay mismatch")

        # Android can recover a committed prefix without a final stop event.
        prefix = events[:220]
        check(receive(db, "partial", prefix) == len(prefix), "Prefix was not saved")
        db.close()
        db = sqlite3.connect(path)
        finish(db, "partial", len(prefix), "interrupted")
        final = db.execute("SELECT n, reason FROM final WHERE stream='partial'").fetchone()
        check(final == (len(prefix), "interrupted"), "Lost interruption")
        print(f"OK: {len(events)} events, {sum(map(len, deferred))} delayed, {len(deferred)} lost replies")
    finally:
        db.close()


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("archive", type=Path)
    args = parser.parse_args()
    trace = load_fixture(args.archive)
    measure(trace)
    with tempfile.TemporaryDirectory() as scratch:
        exercise(trace, Path(scratch) / "receiver.db")
