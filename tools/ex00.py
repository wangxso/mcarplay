#!/usr/bin/env python3
"""Correlate reviewed EX-00 metadata locally. See docs/EX00.md for the evidence rules."""

from __future__ import annotations

import csv
import json
import re
import sys
from collections import Counter, defaultdict
from pathlib import Path

UNKNOWN = "UNKNOWN"
IDENTITY = {"run_id": r"run-[0-9]{4}", "attempt_id": r"try-[0-9]{3}", "peer_alias": r"peer-[0-9]{2}"}
SHA256 = r"[0-9a-f]{64}"
COLUMNS = [*IDENTITY, "apk_sha256", "source", "clock", "at_ms", "link", "event", "result"]
CLOCKS = {
    "hci": ("phone_utc",),
    "bt_diag": ("phone_utc",),
    "app": ("attempt_elapsed",),
    "receiver": ("receiver_mono", "receiver_utc"),
}
DOMAINS = {name for names in CLOCKS.values() for name in names}
QUERIES = ("TARGET", "SPP_IAP2", "BROWSE", "OTHER")
REPLIES = ("TARGET", "EMPTY", "OTHER", "ERROR")
EVENTS = {
    "hci": {
        "EIR_WRITE": ("OBSERVED",),
        "INQUIRY_SCAN": ("ENABLED",),
        "PHONE_DISCOVERED_PEER": ("OBSERVED",),
        "ACL_COMPLETE": ("LOCAL", "PEER", "INITIATOR_UNKNOWN", "FAILED"),
        "ACL_CLOSE": ("TIMEOUT", "LOCAL_HOST", "REMOTE_USER", UNKNOWN),
        "PEER_SDP_QUERY": QUERIES,
        "LOCAL_SDP_RESPONSE": REPLIES,
        "LOCAL_SDP_QUERY": QUERIES,
        "PEER_SDP_RESPONSE": REPLIES,
        "RFCOMM_PSM": ("LOCAL", "PEER"),
        "RFCOMM_OPEN": ("LOCAL", "PEER"),
        "RFCOMM_OPEN_DM": ("LOCAL_DM", "PEER_DM"),
        "RFCOMM_DATA": ("TX", "RX"),
        "RFCOMM_CLOSE": ("LOCAL_DISC", "PEER_DISC", "LOCAL_DM", "PEER_DM", UNKNOWN),
    },
    "bt_diag": {
        "SDP_REGISTER": ("OK", "FAILED"),
        "SDP_CACHE": ("PRESENT", "MISSING"),
        "SDP_QUERY": ("COMPLETE", "TIMEOUT", "NOT_STARTED", "ERROR", "CANCELLED"),
        "CONNECT_START": ("OBSERVED",),
        "CREATE_SOCKET": ("FAILED",),
        "CONNECT_END": ("OK", "FAILED", "READ_FAILED", "CANCELLED"),
        "ACCEPT": ("ACCEPTED_IAP2", "REJECTED_BUSY", "REJECTED_TARGET"),
        "CAPABILITY_ONLY": ("OBSERVED",),
    },
    "app": {
        "BLUETOOTH_STAGE": ("OBSERVED",),
        "BT_LINK": ("READY",),
        "IAP2_IDENTIFIED": ("OBSERVED",),
        "BT_LINK_CLOSED": ("FAILED",),
    },
    "receiver": {
        "PEER_DISCOVERED_PHONE": ("OBSERVED",),
        "ENTRY_VISIBLE": ("OBSERVED",),
        "ENTRY_NOT_VISIBLE": ("OBSERVED",),
        "ENTRY_TAP": ("OBSERVED",),
        "RECEIVER_RFCOMM": ("OPEN", "CLOSED", "FAILED"),
    },
}
FAILURES = {
    ("ACL_COMPLETE", "FAILED"), ("LOCAL_SDP_RESPONSE", "ERROR"), ("PEER_SDP_RESPONSE", "ERROR"),
    ("RFCOMM_OPEN_DM", "LOCAL_DM"), ("RFCOMM_OPEN_DM", "PEER_DM"),
    ("SDP_REGISTER", "FAILED"), ("SDP_QUERY", "ERROR"), ("SDP_QUERY", "NOT_STARTED"), ("SDP_QUERY", "TIMEOUT"),
    ("CREATE_SOCKET", "FAILED"), ("CONNECT_END", "FAILED"), ("CONNECT_END", "READ_FAILED"),
    ("ACCEPT", "REJECTED_BUSY"), ("BT_LINK_CLOSED", "FAILED"), ("RECEIVER_RFCOMM", "FAILED"),
}
SUCCESSES = {
    "PHONE_DISCOVERED_PEER", "PEER_DISCOVERED_PHONE", "ENTRY_VISIBLE", "ACL_COMPLETE",
    "RFCOMM_OPEN", "RFCOMM_DATA", "BT_LINK", "IAP2_IDENTIFIED",
}
SDP_REPLY = {"PEER_SDP_QUERY": "LOCAL_SDP_RESPONSE", "LOCAL_SDP_QUERY": "PEER_SDP_RESPONSE"}


def require(condition):
    if not condition:
        raise ValueError("Invalid EX-00 metadata")


def fields(value, names):
    require(isinstance(value, dict) and set(value) == set(names))


def matches(pattern, value):
    return isinstance(value, str) and re.fullmatch(pattern, value) is not None


def number(value):
    return type(value) is int and 0 <= value < 10**14


def pair(value):
    require(isinstance(value, list) and len(value) == 2 and all(map(number, value)))
    return value


def clock_offset(clock):
    if clock is None:
        return None
    fields(clock, ("start", "end", "error_ms"))
    start, utc_start = pair(clock["start"])
    end, utc_end = pair(clock["end"])
    error = clock["error_ms"]
    if error is None:
        return None
    require(number(error))
    offset = utc_start - start
    if end <= start or utc_end <= utc_start or abs(utc_end - end - offset) > error:
        return None
    return start, end, offset, error


def validate(manifest):
    fields(manifest, [*IDENTITY, "reviewed", "level", "role", "reference", "candidate",
                      "window_utc_ms", "bt_diag_timing", "clocks", "capture", "incomplete_sources"])
    require(manifest["reviewed"] is True)
    require(manifest["level"] in ("SYNTHETIC_L1", "L2", "L3", "L4"))
    require(manifest["role"] in ("reference", "candidate"))
    for key, pattern in IDENTITY.items():
        require(matches(pattern, manifest[key]))
    for role in ("reference", "candidate"):
        build = manifest[role]
        fields(build, ("commit", "variant", "apk_sha256"))
        require(matches(r"[0-9a-f]{40}", build["commit"]) and matches(SHA256, build["apk_sha256"]))
        require(build["variant"] in ("standardRelease", "standardDebug"))
        if manifest["level"] != "SYNTHETIC_L1":
            require(len(set(build["commit"])) > 1 and len(set(build["apk_sha256"])) > 1)
    require(manifest["reference"]["variant"] == "standardRelease")
    require(manifest["reference"]["apk_sha256"] != manifest["candidate"]["apk_sha256"])
    start, end = pair(manifest["window_utc_ms"])
    require(start < end)
    require(isinstance(manifest["incomplete_sources"], list))
    require(all(source in CLOCKS for source in manifest["incomplete_sources"]))
    timing = manifest["bt_diag_timing"]
    fields(timing, ("date_anchored", "queue_error_ms"))
    require(timing["date_anchored"] is None or type(timing["date_anchored"]) is bool)
    require(timing["queue_error_ms"] is None or number(timing["queue_error_ms"]))
    clocks = manifest["clocks"]
    require(isinstance(clocks, dict) and clocks.keys() <= DOMAINS)
    return {name: clock_offset(clock) for name, clock in clocks.items()}


def capture_covers_window(capture, phone_clock, window):
    if capture is None:
        return False
    counts = ("records", "truncated", "sdp_truncated", "drops", "first_ms", "last_ms")
    fields(capture, (*counts, "complete", "filtered"))
    require(all(number(capture[key]) or capture[key] is None for key in counts))
    require(all(type(capture[key]) is bool or capture[key] is None for key in ("complete", "filtered")))
    if not phone_clock or any(capture[key] is None for key in counts):
        return False
    start, end, offset, error = phone_clock
    return (capture["complete"] is True and capture["filtered"] is False and capture["records"] > 0
            and capture["truncated"] == capture["sdp_truncated"] == capture["drops"] == 0
            and max(start, capture["first_ms"]) + offset + error <= window[0]
            and min(end, capture["last_ms"]) + offset - error >= window[1])


def validate_row(row):
    require(None not in row and None not in row.values())
    for key, pattern in {**IDENTITY, "apk_sha256": SHA256}.items():
        require(row[key] == UNKNOWN or matches(pattern, row[key]))
    source, event = row["source"], row["event"]
    require(source in EVENTS and event in EVENTS[source] and row["result"] in EVENTS[source][event])
    require(row["clock"] == UNKNOWN or row["clock"] in DOMAINS)
    require(row["at_ms"] == UNKNOWN or matches(r"[0-9]{1,14}", row["at_ms"]))
    if event in SDP_REPLY or event in SDP_REPLY.values():
        require(matches(r"S[0-9]{2}", row["link"]))
    elif event in ("RFCOMM_OPEN", "RFCOMM_OPEN_DM", "RFCOMM_DATA", "RFCOMM_CLOSE"):
        require(matches(r"D[0-9]{2}", row["link"]))
    else:
        require(row["link"] == "-")


def before(left, right):
    return left["t_ms"] + left["error_ms"] < right["t_ms"] - right["error_ms"]


def acl_edge(event):
    return event["event"] == "ACL_CLOSE" or (event["event"] == "ACL_COMPLETE" and event["result"] != "FAILED")


def acl_lifetimes(timeline):
    """Require an unambiguous successful opening, with no intervening reconnect or uncertain prior close."""
    edges = sorted(filter(acl_edge, timeline), key=lambda event: (event["t_ms"], event["event"]))
    for index, opening in enumerate(edges):
        if opening["event"] != "ACL_COMPLETE":
            continue
        if index and (edges[index - 1]["event"] != "ACL_CLOSE" or not before(edges[index - 1], opening)):
            continue
        closing = edges[index + 1] if index + 1 < len(edges) else None
        if closing is None or closing["event"] == "ACL_CLOSE":
            yield opening, closing


def linked(events, lifetimes):
    """Check a single reviewed SDP transaction or target data DLC lifetime in HCI order."""
    first, *rest = sorted(events, key=lambda event: event["t_ms"])
    last = rest[-1] if rest else first
    if not any(before(opening, first) and (closing is None or before(last, closing)) for opening, closing in lifetimes):
        return False
    if first["event"] in SDP_REPLY:
        return not rest or (len(rest) == 1 and rest[0]["event"] == SDP_REPLY[first["event"]]
                            and before(first, rest[0]))
    if first["event"] == "RFCOMM_OPEN_DM":
        return not rest
    if first["event"] != "RFCOMM_OPEN":
        return False
    for index, event in enumerate(rest):
        if not before(first, event):
            return False
        if event["event"] == "RFCOMM_CLOSE":
            return index == len(rest) - 1 and (index == 0 or before(rest[index - 1], event))
        if event["event"] != "RFCOMM_DATA":
            return False
    return True


def boundaries(timeline):
    failures = [event for event in timeline if (event["event"], event["result"]) in FAILURES]
    first = failures[0] if failures else None
    if first and any(not before(first, other) for other in failures[1:]):
        return UNKNOWN, UNKNOWN
    successes = []
    for event in timeline:
        if (event["event"], event["result"]) in FAILURES:
            continue
        if event["event"] not in SUCCESSES and (event["event"], event["result"]) not in (
            ("LOCAL_SDP_RESPONSE", "TARGET"), ("PEER_SDP_RESPONSE", "TARGET"),
            ("CONNECT_END", "OK"), ("ACCEPT", "ACCEPTED_IAP2"), ("RECEIVER_RFCOMM", "OPEN"),
        ):
            continue
        if first and before(first, event):
            continue
        if first and not before(event, first):
            return UNKNOWN, first
        successes.append(event)
    if not successes or any(not before(other, successes[-1]) for other in successes[:-1]):
        return UNKNOWN, first or UNKNOWN
    return successes[-1], first or UNKNOWN


def observation(row, line_num, manifest, clocks, gaps):
    source, clock = row["source"], row["clock"]
    if any(row[key] == UNKNOWN for key in (*IDENTITY, "apk_sha256")):
        return None, "unattributed"
    if row["event"] == "ACCEPT" and row["result"] == "REJECTED_TARGET":
        return None, "peer_conflict"
    if source in gaps:
        return None, "incomplete"
    if clock not in CLOCKS[source] or not clocks.get(clock) or row["at_ms"] == UNKNOWN:
        return None, "clock"
    start, end, offset, error = clocks[clock]
    queue_error = manifest["bt_diag_timing"]["queue_error_ms"] if source == "bt_diag" else 0
    error += queue_error
    stamp = int(row["at_ms"])
    utc = stamp + offset
    window = manifest["window_utc_ms"]
    if not (start <= stamp - queue_error and stamp + queue_error <= end
            and window[0] <= utc - error and utc + error <= window[1]):
        return None, "window"
    return {"row": line_num, "source": source, "t_ms": utc - window[0], "error_ms": error,
            "link": row["link"], "event": row["event"], "result": row["result"]}, None


def correlate(manifest, stream):
    clocks = validate(manifest)
    window = manifest["window_utc_ms"]
    build = manifest[manifest["role"]]
    identity = {key: manifest[key] for key in IDENTITY}
    target = {**identity, "apk_sha256": build["apk_sha256"]}
    gaps = set(manifest["incomplete_sources"])
    if not capture_covers_window(manifest["capture"], clocks.get("phone_utc"), window):
        gaps.add("hci")
    timing = manifest["bt_diag_timing"]
    if not timing["date_anchored"] or timing["queue_error_ms"] is None:
        gaps.add("bt_diag")
    reader = csv.DictReader(stream, strict=True)
    require(reader.fieldnames == COLUMNS)
    timeline, groups, excluded = [], defaultdict(list), Counter()
    unplaced_acl_edge = False
    for row in reader:
        validate_row(row)
        if any(row[key] not in (value, UNKNOWN) for key, value in target.items()):
            excluded["other_scope"] += 1
            continue
        event, reason = observation(row, reader.line_num, manifest, clocks, gaps)
        if reason:
            excluded[reason] += 1
            if acl_edge(row):
                unplaced_acl_edge = True
        elif row["link"] == "-":
            timeline.append(event)
        else:
            groups[row["link"]].append(event)
    lifetimes = [] if unplaced_acl_edge else list(acl_lifetimes(timeline))
    for group in groups.values():
        if linked(group, lifetimes):
            timeline.extend(group)
        else:
            excluded["link"] += len(group)
    timeline.sort(key=lambda event: event["t_ms"])
    gaps.update(CLOCKS.keys() - {event["source"] for event in timeline})
    facts = {name: UNKNOWN for source in EVENTS.values() for name in source}
    for event in timeline:
        name = event["event"]
        if facts[name] == UNKNOWN:
            facts[name] = []
        facts[name].append(event["row"])
    last, first = UNKNOWN, UNKNOWN
    if not gaps and not (excluded.keys() - {"other_scope"}):
        last, first = boundaries(timeline)
    return {**identity, "level": manifest["level"], "role": manifest["role"], "variant": build["variant"],
            "incomplete_sources": sorted(gaps), "excluded": dict(excluded), "facts": facts,
            "last_success": last, "first_failure": first, "timeline": timeline}


def unique_object(items):
    result = dict(items)
    require(len(items) == len(result))
    return result


def main(args):
    if len(args) != 2:
        print("Usage: python3 tools/ex00.py manifest.json events.csv", file=sys.stderr)
        return 2
    try:
        manifest = json.loads(Path(args[0]).read_text(encoding="utf-8"), object_pairs_hook=unique_object)
        with Path(args[1]).open(encoding="utf-8", newline="") as stream:
            summary = correlate(manifest, stream)
    except (ValueError, TypeError, OSError, RecursionError, csv.Error):
        print("Rejected EX-00 input. Check reviewed metadata against docs/EX00.md locally.", file=sys.stderr)
        return 2
    print(json.dumps(summary, indent=2))
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
