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
