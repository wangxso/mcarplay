import copy
import csv
import io
import json
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

import ex00


EXAMPLES = Path(__file__).resolve().parents[1] / "docs" / "ex00"


class Ex00Test(unittest.TestCase):
    def setUp(self):
        self.manifest = json.loads((EXAMPLES / "synthetic.json").read_text(encoding="utf-8"))
        with (EXAMPLES / "synthetic.csv").open(encoding="utf-8", newline="") as stream:
            self.rows = list(csv.DictReader(stream))

    def summarize(self, rows=None, manifest=None):
        stream = io.StringIO()
        writer = csv.DictWriter(stream, ex00.COLUMNS)
        writer.writeheader()
        writer.writerows(self.rows if rows is None else rows)
        stream.seek(0)
        return ex00.correlate(self.manifest if manifest is None else manifest, stream)

    def row(self, event):
        return next(row for row in self.rows if row["event"] == event)

    def phone_event(self, event, relative_ms, **changes):
        stamp = self.manifest["window_utc_ms"][0] + relative_ms
        return {**self.row(event), "at_ms": str(stamp), **changes}

    def reconnect(self, close_ms, open_ms):
        self.row("ACL_CLOSE").update(self.phone_event("ACL_CLOSE", close_ms))
        self.rows.append(self.phone_event("ACL_COMPLETE", open_ms))

    def test_synthetic_replay_correlates_three_clocks_and_keeps_recovery(self):
        result = self.summarize()
        self.assertEqual("SYNTHETIC_L1", result["level"])
        self.assertEqual({}, result["excluded"])
        self.assertEqual([], result["incomplete_sources"])
        self.assertEqual("LOCAL_SDP_RESPONSE", result["last_success"]["event"])
        self.assertEqual("hci", result["last_success"]["source"])
        self.assertEqual(("bt_diag", "CONNECT_END", "READ_FAILED", 2300), tuple(
            result["first_failure"][key] for key in ("source", "event", "result", "t_ms")))
        events = {item["event"]: item for item in result["timeline"]}
        self.assertEqual((1100, 12), (events["ENTRY_TAP"]["t_ms"], events["ENTRY_TAP"]["error_ms"]))
        self.assertEqual(3500, events["BT_LINK"]["t_ms"])
        self.assertEqual("EMPTY", events["PEER_SDP_RESPONSE"]["result"])
        self.assertEqual("PEER", events["RFCOMM_OPEN"]["result"])
        self.assertEqual("LOCAL_DISC", events["RFCOMM_CLOSE"]["result"])
        self.assertEqual("ACCEPTED_IAP2", events["ACCEPT"]["result"])
        self.assertEqual(["RX", "TX"], [item["result"] for item in result["timeline"] if item["event"] == "RFCOMM_DATA"])
        self.assertEqual([20], result["facts"]["BT_LINK"])

    def test_success_and_normal_close_are_not_failure(self):
        self.row("CONNECT_END")["result"] = "OK"
        self.row("RFCOMM_OPEN")["result"] = "LOCAL"
        result = self.summarize(list(reversed(self.rows)))
        self.assertEqual("UNKNOWN", result["first_failure"])
        self.assertEqual("IAP2_IDENTIFIED", result["last_success"]["event"])
        self.assertEqual("LOCAL", next(item["result"] for item in result["timeline"] if item["event"] == "RFCOMM_OPEN"))

    def test_other_run_attempt_peer_and_apk_cannot_supply_a_missing_milestone(self):
        original = self.row("BT_LINK")
        self.rows.remove(original)
        for key, value in (("run_id", "run-0002"), ("attempt_id", "try-002"), ("peer_alias", "peer-02"),
                           ("apk_sha256", self.manifest["reference"]["apk_sha256"])):
            self.rows.append({**original, key: value})
        result = self.summarize()
        self.assertEqual({"other_scope": 4}, result["excluded"])
        self.assertEqual("UNKNOWN", result["facts"]["BT_LINK"])
        self.assertNotIn("peer-02", json.dumps(result))

    def test_missing_attribution_is_not_a_wildcard(self):
        for key in ("run_id", "attempt_id", "peer_alias", "apk_sha256"):
            with self.subTest(key=key):
                rows = [{**row, key: "UNKNOWN"} if row["event"] == "BT_LINK" else row for row in self.rows]
                result = self.summarize(rows)
                self.assertEqual("UNKNOWN", result["facts"]["BT_LINK"])
                self.assertEqual(1, result["excluded"]["unattributed"])
                self.assertEqual("UNKNOWN", result["first_failure"])

    def test_non_target_rejection_conflicts_only_with_the_target_alias(self):
        rejection = self.phone_event("ACCEPT", 1400, result="REJECTED_TARGET")
        result = self.summarize(self.rows + [rejection])
        self.assertEqual({"peer_conflict": 1}, result["excluded"])
        self.assertEqual([19], result["facts"]["ACCEPT"])
        self.assertEqual("UNKNOWN", result["first_failure"])
        self.assertEqual("UNKNOWN", result["last_success"])
        other = self.summarize(self.rows + [{**rejection, "peer_alias": "peer-02"}])
        self.assertEqual({"other_scope": 1}, other["excluded"])
        self.assertEqual(18, other["first_failure"]["row"])
        self.assertEqual(6, other["last_success"]["row"])
        busy = self.summarize(self.rows + [{**rejection, "result": "REJECTED_BUSY"}])
        self.assertEqual(("ACCEPT", "REJECTED_BUSY"), tuple(busy["first_failure"][key] for key in ("event", "result")))
        self.assertEqual("ACL_COMPLETE", busy["last_success"]["event"])

    def test_app_sdp_probe_outcome_is_independent_of_cache_packets_and_later_dialing(self):
        for outcome in ("ERROR", "NOT_STARTED", "TIMEOUT", "COMPLETE", "CANCELLED"):
            with self.subTest(outcome=outcome):
                rows = [{**row, "event": "SDP_QUERY", "result": outcome} if row["event"] == "SDP_CACHE" else row
                        for row in self.rows]
                result = self.summarize(rows)
                self.assertEqual([16], result["facts"]["SDP_QUERY"])
                self.assertEqual("UNKNOWN", result["facts"]["SDP_CACHE"])
                self.assertEqual([17], result["facts"]["CONNECT_START"])
                self.assertEqual([18], result["facts"]["CONNECT_END"])
                self.assertEqual("EMPTY", next(item["result"] for item in result["timeline"]
                                               if item["event"] == "PEER_SDP_RESPONSE"))
                first = result["first_failure"]
                self.assertEqual("bt_diag", first["source"])
                if outcome in ("ERROR", "NOT_STARTED", "TIMEOUT"):
                    self.assertEqual((16, "SDP_QUERY", outcome), (first["row"], first["event"], first["result"]))
                else:
                    self.assertEqual(18, first["row"])
                self.assertEqual(6, result["last_success"]["row"])
        self.row("CONNECT_END")["result"] = "OK"
        self.row("ACL_CLOSE")["result"] = "TIMEOUT"
        result = self.summarize()
        self.assertEqual("UNKNOWN", result["first_failure"])
        self.assertEqual([16], result["facts"]["SDP_CACHE"])
        self.assertEqual("UNKNOWN", result["facts"]["SDP_QUERY"])

    def test_registration_acl_psm_cache_and_sockets_do_not_prove_peer_behavior_or_ready(self):
        rows = [self.row(event) for event in ("EIR_WRITE", "INQUIRY_SCAN", "SDP_REGISTER", "ACL_COMPLETE", "SDP_CACHE",
                                              "RFCOMM_PSM", "CONNECT_END", "ACCEPT")]
        rows.append({**self.row("ACCEPT"), "event": "CAPABILITY_ONLY", "result": "OBSERVED"})
        for outcome in ("OK", "READ_FAILED"):
            self.row("CONNECT_END")["result"] = outcome
            result = self.summarize(rows)
            for event in ("PEER_DISCOVERED_PHONE", "PEER_SDP_QUERY", "LOCAL_SDP_RESPONSE", "PEER_SDP_RESPONSE",
                          "RFCOMM_OPEN", "RFCOMM_DATA", "RFCOMM_CLOSE", "BT_LINK"):
                self.assertEqual("UNKNOWN", result["facts"][event])
            self.assertEqual("UNKNOWN", result["first_failure"])

    def test_outbound_failure_can_precede_any_milestone(self):
        rows = [self.row(event) for event in ("ACL_COMPLETE", "SDP_CACHE", "CONNECT_START", "CONNECT_END", "ENTRY_TAP")]
        rows.append({**self.row("BT_LINK"), "event": "BLUETOOTH_STAGE", "result": "OBSERVED", "at_ms": "50"})
        result = self.summarize(rows)
        self.assertEqual("ACL_COMPLETE", result["last_success"]["event"])
        self.assertEqual("READ_FAILED", result["first_failure"]["result"])
        self.assertEqual("UNKNOWN", result["facts"]["BT_LINK"])
        self.assertEqual("UNKNOWN", result["facts"]["RFCOMM_CLOSE"])

    def test_unusable_capture_keeps_only_alternative_sources(self):
        bad_captures = [None]
        for key, value in (("records", 0), ("complete", False), ("filtered", True), ("filtered", None),
                           ("truncated", 1), ("sdp_truncated", 1), ("drops", 2), ("drops", None),
                           ("first_ms", 1793600000000), ("last_ms", 1793600010000)):
            bad_captures.append({**self.manifest["capture"], key: value})
        for capture in bad_captures:
            with self.subTest(capture=capture):
                result = self.summarize(manifest={**self.manifest, "capture": capture})
                self.assertEqual(["hci"], result["incomplete_sources"])
                for name in ex00.EVENTS["hci"]:
                    self.assertEqual("UNKNOWN", result["facts"][name])
                self.assertNotEqual("UNKNOWN", result["facts"]["BT_LINK"])
                self.assertEqual("UNKNOWN", result["first_failure"])
                self.assertEqual("UNKNOWN", result["last_success"])

    def test_empty_and_known_incomplete_sources_stay_unknown(self):
        empty = self.summarize([])
        self.assertEqual(set(ex00.CLOCKS), set(empty["incomplete_sources"]))
        self.assertEqual({"UNKNOWN"}, set(empty["facts"].values()))
        self.manifest["incomplete_sources"] = ["app", "receiver"]
        result = self.summarize()
        self.assertEqual("UNKNOWN", result["facts"]["BT_LINK"])
        self.assertEqual("UNKNOWN", result["facts"]["ENTRY_VISIBLE"])
        self.assertEqual("UNKNOWN", result["first_failure"])

    def test_unbounded_clock_drift_and_reset_exclude_only_affected_source(self):
        for changes in ({"error_ms": None}, {"end": [9800, 1793600010000]}, {"end": [0, 1793600009900]}, None):
            manifest = copy.deepcopy(self.manifest)
            clock = manifest["clocks"]["attempt_elapsed"]
            manifest["clocks"]["attempt_elapsed"] = None if changes is None else {**clock, **changes}
            result = self.summarize(manifest=manifest)
            self.assertEqual("UNKNOWN", result["facts"]["BT_LINK"])
            self.assertEqual(2, result["excluded"]["clock"])
            self.assertEqual("UNKNOWN", result["last_success"])
            self.assertNotEqual("UNKNOWN", result["facts"]["ACL_COMPLETE"])

    def test_source_domain_anchor_and_window_are_checked_including_error(self):
        for key, value in (("clock", "phone_utc"), ("clock", "UNKNOWN"), ("at_ms", "UNKNOWN"),
                           ("at_ms", "52005"), ("at_ms", "61990"), ("at_ms", "63000")):
            rows = [{**row, key: value} if row["event"] == "ENTRY_TAP" else row for row in self.rows]
            result = self.summarize(rows)
            self.assertEqual("UNKNOWN", result["facts"]["ENTRY_TAP"])
            self.assertEqual("UNKNOWN", result["first_failure"])
        self.manifest["clocks"]["receiver_utc"] = self.manifest["clocks"]["phone_utc"]
        self.row("ENTRY_TAP").update(clock="receiver_utc", at_ms="1793600002000")
        result = self.summarize()
        self.assertEqual(2000, next(item["t_ms"] for item in result["timeline"] if item["event"] == "ENTRY_TAP"))

    def test_uncertainty_intervals_do_not_break_ties_by_file_order(self):
        self.row("RECEIVER_RFCOMM").update(result="FAILED", at_ms="54310")
        result = self.summarize()
        self.assertEqual("UNKNOWN", result["first_failure"])
        self.assertEqual("UNKNOWN", result["last_success"])
        for stamp in ("54295", "53560"):
            self.row("RECEIVER_RFCOMM").update(result="OPEN", at_ms=stamp)
            self.assertEqual("UNKNOWN", self.summarize()["last_success"])

    def test_async_bt_diag_write_cannot_reverse_an_earlier_failure(self):
        self.row("RECEIVER_RFCOMM").update(result="FAILED", at_ms="54320")
        self.assertEqual(18, self.summarize()["first_failure"]["row"])
        self.row("CONNECT_END")["at_ms"] = "UNKNOWN"
        unknown = self.summarize()
        self.assertEqual({"clock": 1}, unknown["excluded"])
        self.assertEqual("UNKNOWN", unknown["first_failure"])
        self.assertEqual("UNKNOWN", unknown["last_success"])
        self.assertEqual([6], unknown["facts"]["LOCAL_SDP_RESPONSE"])
        write_ms = 2300 + 40
        self.row("CONNECT_END").update(self.phone_event("CONNECT_END", write_ms - 20))
        self.manifest["bt_diag_timing"]["queue_error_ms"] = 20
        bounded = self.summarize()
        events = {item["event"]: item for item in bounded["timeline"]}
        self.assertEqual((2320, 22), (events["CONNECT_END"]["t_ms"], events["CONNECT_END"]["error_ms"]))
        self.assertEqual((2320, 12), (events["RECEIVER_RFCOMM"]["t_ms"], events["RECEIVER_RFCOMM"]["error_ms"]))
        self.assertEqual(2, events["LOCAL_SDP_RESPONSE"]["error_ms"])
        self.assertEqual("UNKNOWN", bounded["first_failure"])
        self.assertEqual("UNKNOWN", bounded["last_success"])

    def test_missing_bt_diag_date_or_queue_bound_does_not_invalidate_hci(self):
        self.row("RECEIVER_RFCOMM").update(result="FAILED", at_ms="54320")
        self.row("CONNECT_END").update(self.phone_event("CONNECT_END", 2340))
        for field, value in (("date_anchored", None), ("date_anchored", False), ("queue_error_ms", None)):
            timing = {**self.manifest["bt_diag_timing"], field: value}
            result = self.summarize(manifest={**self.manifest, "bt_diag_timing": timing})
            self.assertEqual(["bt_diag"], result["incomplete_sources"])
            self.assertEqual("UNKNOWN", result["facts"]["CONNECT_END"])
            self.assertEqual([6], result["facts"]["LOCAL_SDP_RESPONSE"])
            self.assertEqual("UNKNOWN", result["first_failure"])
            self.assertEqual("UNKNOWN", result["last_success"])
        self.manifest["bt_diag_timing"]["queue_error_ms"] = 149
        result = self.summarize()
        self.assertEqual({"window": 1}, result["excluded"])
        self.assertEqual("UNKNOWN", result["facts"]["SDP_REGISTER"])

    def test_unanswered_or_misattributed_sdp_is_not_a_completed_exchange(self):
        reply = self.row("LOCAL_SDP_RESPONSE")
        self.rows.remove(reply)
        self.assertNotEqual("UNKNOWN", self.summarize()["facts"]["PEER_SDP_QUERY"])
        for changes in ({"peer_alias": "peer-02"}, {"link": "S03"}, {"event": "PEER_SDP_RESPONSE"},
                        {"at_ms": "1793600001400"}):
            result = self.summarize(self.rows + [{**reply, **changes}])
            self.assertEqual("UNKNOWN", result["facts"]["LOCAL_SDP_RESPONSE"])
        self.assertEqual("UNKNOWN", self.summarize(self.rows + [reply, reply])["facts"]["LOCAL_SDP_RESPONSE"])
        result = self.summarize(self.rows + [{**reply, "result": "ERROR"}])
        self.assertEqual("LOCAL_SDP_RESPONSE", result["first_failure"]["event"])

    def test_unrelated_or_closed_data_channel_cannot_supply_data(self):
        for changes in ({"link": "D02"}, {"peer_alias": "peer-02"}, {"at_ms": "1793600008400"}):
            rows = [{**row, **changes} if row["event"] == "RFCOMM_OPEN" else row for row in self.rows]
            self.assertEqual("UNKNOWN", self.summarize(rows)["facts"]["RFCOMM_DATA"])
        self.row("RFCOMM_CLOSE")["at_ms"] = "1793600003250"
        result = self.summarize()
        self.assertEqual("UNKNOWN", result["facts"]["RFCOMM_DATA"])
        self.assertEqual("UNKNOWN", result["first_failure"])

    def test_sdp_transaction_cannot_span_same_peer_acl_reconnect(self):
        self.reconnect(1520, 1540)
        result = self.summarize()
        self.assertEqual({"link": 2}, result["excluded"])
        self.assertEqual("UNKNOWN", result["facts"]["LOCAL_SDP_RESPONSE"])
        self.assertEqual("UNKNOWN", result["last_success"])
        self.assertEqual("UNKNOWN", result["first_failure"])
        self.assertEqual([8], result["facts"]["PEER_SDP_RESPONSE"])
        self.assertEqual([11, 12], result["facts"]["RFCOMM_DATA"])
        self.assertEqual([4, 26], result["facts"]["ACL_COMPLETE"])

    def test_dlc_cannot_authorize_data_or_close_after_same_peer_acl_reconnect(self):
        self.reconnect(3200, 3210)
        result = self.summarize()
        self.assertEqual({"link": 4}, result["excluded"])
        for name in ("RFCOMM_OPEN", "RFCOMM_DATA", "RFCOMM_CLOSE"):
            self.assertEqual("UNKNOWN", result["facts"][name])
        self.assertEqual([6], result["facts"]["LOCAL_SDP_RESPONSE"])
        self.assertEqual([20], result["facts"]["BT_LINK"])
        self.assertEqual("UNKNOWN", result["last_success"])
        self.assertEqual("UNKNOWN", result["first_failure"])

    def test_new_groups_after_reconnect_are_independent_of_file_order(self):
        self.reconnect(1600, 1640)
        self.rows.extend([self.phone_event("ACL_CLOSE", 3200), self.phone_event("ACL_COMPLETE", 3210),
                          self.phone_event("RFCOMM_OPEN", 3220, link="D02")])
        for row in self.rows:
            if row["event"] in ("RFCOMM_DATA", "RFCOMM_CLOSE"):
                row["link"] = "D02"
        result = self.summarize(reversed(self.rows))
        self.assertEqual({}, result["excluded"])
        self.assertEqual(("ACL_COMPLETE", 1640), (result["last_success"]["event"], result["last_success"]["t_ms"]))
        self.assertEqual(1, len(result["facts"]["LOCAL_SDP_RESPONSE"]))
        self.assertEqual(1, len(result["facts"]["PEER_SDP_RESPONSE"]))
        self.assertEqual("READ_FAILED", result["first_failure"]["result"])
        self.assertEqual(["D01", "D02"], [item["link"] for item in result["timeline"] if item["event"] == "RFCOMM_OPEN"])
        self.assertEqual(2, len(result["facts"]["RFCOMM_DATA"]))
        self.assertEqual(1, len(result["facts"]["RFCOMM_CLOSE"]))

    def test_links_require_a_known_live_and_unambiguous_acl(self):
        opening = self.row("ACL_COMPLETE")
        no_open = [row for row in self.rows if row != opening]
        for rows in (no_open, no_open + [{**opening, "result": "FAILED"}],
                     self.rows + [self.phone_event("ACL_CLOSE", 1450)],
                     self.rows + [self.phone_event("ACL_COMPLETE", 1450)],
                     self.rows + [{**self.row("ACL_CLOSE"), "at_ms": "UNKNOWN"}],
                     self.rows + [self.phone_event("ACL_CLOSE", 1552)]):
            result = self.summarize(rows)
            self.assertEqual("UNKNOWN", result["facts"]["LOCAL_SDP_RESPONSE"])
            self.assertEqual("UNKNOWN", result["first_failure"])
            self.assertEqual([rows.index(self.row("BT_LINK")) + 2], result["facts"]["BT_LINK"])
        failed = self.summarize(self.rows + [self.phone_event("ACL_COMPLETE", 1520, result="FAILED")])
        self.assertEqual([6], failed["facts"]["LOCAL_SDP_RESPONSE"])
        self.assertEqual("ACL_COMPLETE", failed["first_failure"]["event"])

    def test_dm_reply_to_open_cannot_be_reused_as_data_or_close(self):
        dm = {**self.row("RFCOMM_OPEN"), "event": "RFCOMM_OPEN_DM", "result": "PEER_DM", "at_ms": "1793600002150"}
        rows = [row for row in self.rows if row["link"] != dm["link"]]
        result = self.summarize(rows + [dm])
        self.assertEqual("RFCOMM_OPEN_DM", result["first_failure"]["event"])
        for name in ("RFCOMM_OPEN", "RFCOMM_DATA", "RFCOMM_CLOSE"):
            self.assertEqual("UNKNOWN", result["facts"][name])
        self.assertEqual("UNKNOWN", self.summarize(self.rows + [dm])["facts"]["RFCOMM_DATA"])

    def test_invalid_metadata_and_synthetic_promotion_fail_closed(self):
        for changes in ({"level": "L3"}, {"reviewed": False}, {"reviewed": 1}, {"role": "dev"},
                        {"notes": "private"}, {"peer_alias": "device-name"}, {"run_id": "run-0001\n"},
                        {"capture": {**self.manifest["capture"], "drops": False}},
                        {"bt_diag_timing": {"date_anchored": 1, "queue_error_ms": 0}},
                        {"bt_diag_timing": {"date_anchored": True, "queue_error_ms": False}},
                        {"bt_diag_timing": {"date_anchored": True, "queue_error_ms": -1}},
                        {"reference": self.manifest["candidate"]},
                        {"candidate": {**self.manifest["candidate"], "variant": "remoteDebug"}}):
            with self.assertRaises(ValueError):
                self.summarize(manifest={**self.manifest, **changes})
        for changes in ({"source": "receiver"}, {"result": "READY"}, {"link": "raw-channel"},
                        {"clock": "private"}, {"at_ms": "-1"}, {"peer_alias": "peer-０１"}):
            with self.assertRaises(ValueError):
                self.summarize([{**self.row("CONNECT_END"), **changes}])

    def test_cli_rejects_private_input_without_echoing_paths_or_partial_results(self):
        def run(manifest, events):
            return subprocess.run([sys.executable, ex00.__file__, manifest, events], text=True, capture_output=True)

        manifest = EXAMPLES / "synthetic.json"
        events = EXAMPLES / "synthetic.csv"
        good = run(manifest, events)
        self.assertEqual(0, good.returncode)
        self.assertEqual(self.summarize(), json.loads(good.stdout))
        for private in ("1793600", "52000", self.manifest["candidate"]["apk_sha256"], str(EXAMPLES)):
            self.assertNotIn(private, good.stdout)
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "PRIVATE-filename"
            raw = events.read_text(encoding="utf-8")
            for content in (raw + "PRIVATE-payload\n", raw.replace("peer-01", ":".join(["ab"] * 6)),
                            raw.replace("result", "result,PRIVATE-key"), raw.replace("READ_FAILED", "PRIVATE-auth")):
                path.write_text(content, encoding="utf-8")
                self.assert_rejected(run(manifest, path))
            path.write_text('{"reviewed":false,' + manifest.read_text(encoding="utf-8")[1:], encoding="utf-8")
            self.assert_rejected(run(path, events))
            self.assert_rejected(run(path.with_name("PRIVATE-missing"), events))

    def assert_rejected(self, result):
        self.assertEqual(2, result.returncode)
        self.assertEqual("", result.stdout)
        self.assertEqual("Rejected EX-00 input. Check reviewed metadata against docs/EX00.md locally.\n", result.stderr)
