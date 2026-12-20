"""Compare a Lab export's selected HRV window with Systole 0.3.1. No artefact correction."""
import json
import math
import sys
from itertools import pairwise

from systole.hrv import time_domain


def selected_ticks(export):
    summary = export["summary"]
    hrv = summary["hrv"]
    if summary["schema"] != 1 or hrv["window"] != "longest_continuous":
        raise ValueError("Unsupported HRV window")
    if hrv["reason"] is not None:
        raise ValueError("No HRV estimate for this recording")

    first = (hrv["firstSeq"], hrv["firstIndex"])
    last = (hrv["lastSeq"], hrv["lastIndex"])
    rows = export["intervals"]
    keys = [(row["seq"], row["index"]) for row in rows]
    if any(a >= b for a, b in pairwise(keys)):
        raise ValueError("RR order mismatch")
    try:
        window = rows[keys.index(first):keys.index(last) + 1]
    except ValueError:
        raise ValueError("Missing HRV window boundary") from None
    if len(window) < 3 or len(window) != hrv["intervals"] or len(window) - 1 != hrv["pairs"]:
        raise ValueError("HRV window size mismatch")
    segment = window[0]["segment"]
    if not segment or any(row["segment"] != segment or row["boundary"] is not None for row in window[1:]):
        raise ValueError("HRV window spans a break")
    ticks = [row["ticks"] for row in window]
    if any(row["excluded"] is not None for row in window):
        raise ValueError("Excluded RR in HRV window")
    if any(type(value) is not int or not 0 < value <= 65535 for value in ticks):
        raise ValueError("Invalid RR in HRV window")
    return ticks


def compare(ticks, expected):
    rr = [value * 1000 / 1024 for value in ticks]
    result = time_domain(rr, input_type="rr_ms").set_index("Metric")["Values"]
    for metric, field in (("RMSSD", "rmssdMs"), ("SDNN", "sdnnMs"), ("pnn50", "pnn50Percent")):
        # time_domain rounds to six decimal places.
        if not math.isclose(result[metric], expected[field], abs_tol=5.1e-7, rel_tol=0):
            raise ValueError(f"Mismatch in {field}")


if __name__ == "__main__":
    try:
        limit = 16 * 1024 * 1024
        data = sys.stdin.buffer.read(limit + 1)
        if len(data) > limit:
            raise ValueError("Export exceeds 16 MiB")
        recording = json.loads(data)
        window = selected_ticks(recording)
        compare(window, recording["summary"]["hrv"])
    except (json.JSONDecodeError, UnicodeError, TypeError, KeyError, OverflowError, RecursionError):
        sys.exit("Invalid Lab JSON or incomplete HRV window")
    except ValueError as error:
        sys.exit(str(error))
    print(f"Matched RMSSD, SDNN and pNN50 on {len(window)} RR ({len(window) - 1} pairs)")
