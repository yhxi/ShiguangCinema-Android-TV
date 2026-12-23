#!/usr/bin/env python3
"""Measure TV performance on an explicitly authorized TV. No device or app changes."""
import argparse
import json
import math
import re
import statistics
import subprocess
import sys
import time
import unittest
from pathlib import Path

PACKAGE = "com.lshai.cloudscreen"
TAG = "ShiguangTvPerf"
METRICS = (
    "HOME_READY", "SEARCH_FIRST_RESULTS", "PLAY_FIRST_FRAME",
    "EPISODE_FIRST_FRAME", "NETWORK_RECOVERY",
    "LIVE_FIRST_FRAME", "LIVE_NETWORK_RECOVERY",
)
# A strict allowlist: never retain unrelated logs, arbitrary text, or full output.
LOG = re.compile(r"^\s*(\d{9,}(?:\.\d+)?)\s+(\d+)\s+(\d+)\s+I\s+"
                 + TAG + r"\s*:\s+metric=([A-Z_]+) elapsedMs=(\d+)\s*$")
MAX_ELAPSED_MS = 86_400_000
MEMINFO = re.compile(r"^\s*\*\* MEMINFO in pid \d+ \["
                     + re.escape(PACKAGE) + r"\] \*\*\s*$", re.M)
OTHER_PROCESS = re.compile(r"^\s*\*\* MEMINFO in pid ", re.M)


class PerfError(RuntimeError):
    pass


def parse_metrics(raw, since):
    """Return internal dedup keys with safe metric names, numeric values only."""
    result = {}
    for line in raw.splitlines():
        match = LOG.fullmatch(line)
        if match is None:
            continue
        timestamp, pid, tid, metric, elapsed = match.groups()
        value = int(elapsed)
        if float(timestamp) >= since and metric in METRICS and value <= MAX_ELAPSED_MS:
            result[(timestamp, pid, tid, metric, value)] = (metric, value)
    return result


def pss_kb(raw):
    """Only PSS totals of the exact app process; never dump text to output."""
    totals = []
    for match in MEMINFO.finditer(raw):
        start = match.end()
        next_process = OTHER_PROCESS.search(raw, start)
        section = raw[start:next_process.start()] if next_process else raw[start:]
        modern = re.search(r"^\s*TOTAL PSS:\s*([\d,]+)", section, re.M)
        legacy = re.search(r"^\s*TOTAL\s+([\d,]+)\s+", section, re.M)
        value = modern or legacy
        if value:
            totals.append(int(value.group(1).replace(",", "")))
    return sum(totals) if totals else None


def distribution(values):
    if not values:
        return {"count": 0}
    ordered = sorted(values)
    return {
        "count": len(ordered), "min": ordered[0],
        "median": round(statistics.median(ordered), 1),
        "p95": ordered[math.ceil(0.95 * len(ordered)) - 1], "max": ordered[-1],
    }


def make_report(events, memory, elapsed_seconds, sample_errors=0):
    values = {metric: [] for metric in METRICS}
    for metric, elapsed in events.values():
        values[metric].append(elapsed)
    measured = [v["pssKb"] for v in memory if v["pssKb"] is not None]
    return {
        "durationSeconds": round(elapsed_seconds, 1),
        "metricsMs": {metric: distribution(values[metric]) for metric in METRICS},
        "missingMetrics": [metric for metric in METRICS if not values[metric]],
        "memoryPssKb": distribution(measured),
        "memorySamples": memory,
        "missingMemorySamples": len(memory) - len(measured),
        "collectionErrors": sample_errors,
    }


class Adb:
    def __init__(self, executable, serial):
        self.base = [executable, "-s", serial]

    def run(self, *args):
        try:
            p = subprocess.run(self.base + list(args), stdin=subprocess.DEVNULL,
                               stdout=subprocess.PIPE, stderr=subprocess.PIPE,
                               encoding="utf-8", errors="replace", timeout=20)
        except (OSError, subprocess.TimeoutExpired) as exc:
            raise PerfError("ADB unavailable or timed out") from exc
        if p.returncode:
            raise PerfError("ADB query failed; check authorized connection")
        return p.stdout

    def check(self):
        if self.run("get-state").strip() != "device":
            raise PerfError("Specified device not online and authorized")
        features = self.run("shell", "pm", "list", "features")
        if "android.software.leanback" not in features and "android.hardware.type.television" not in features:
            raise PerfError("Specified device is not a TV / Leanback emulator")

    def now(self):
        value = self.run("shell", "date", "+%s").strip()
        if not value.isdigit() or len(value) < 9:
            raise PerfError("Cannot determine device clock")
        return int(value)

    def metrics(self):
        return self.run("logcat", "-d", "-v", "epoch", "-s", TAG + ":I", "*:S")

    def memory(self):
        return self.run("shell", "dumpsys", "meminfo", PACKAGE)


def collect(args):
    adb = Adb(args.adb, args.serial)
    adb.check()
    # Device clock, not host time. Wait beyond the whole-second boundary
    # before announcing readiness; never clear the system's log buffer.
    since = adb.now() + 1
    time.sleep(1.1)
    start = time.monotonic()
    end = start + args.seconds
    events, memory, errors = {}, [], 0
    print("READY: operate the TV now; no raw log, title or URL will be saved.", file=sys.stderr)
    try:
        while True:
            try:
                events.update(parse_metrics(adb.metrics(), since))
            except PerfError:
                errors += 1
            try:
                pss = pss_kb(adb.memory())
            except PerfError:
                pss = None
                errors += 1
            memory.append({"elapsedSeconds": round(time.monotonic() - start, 1), "pssKb": pss})
            print(f"Collected {len(events)} timing samples; memory samples: {len(memory)}", file=sys.stderr)
            left = end - time.monotonic()
            if left <= 0:
                break
            time.sleep(min(args.sample_every, left))
    except KeyboardInterrupt:
        print("Stopped by operator; retaining collected safe samples.", file=sys.stderr)
    return make_report(events, memory, time.monotonic() - start, errors)


class PerfTests(unittest.TestCase):
    def test_strict_filter_and_stale_samples(self):
        raw = "\n".join([
            "1760000000.001 12 34 I ShiguangTvPerf: metric=HOME_READY elapsedMs=100",
            "1760000001.001 12 34 I ShiguangTvPerf: metric=HOME_READY elapsedMs=101",
            "1760000001.002 12 34 I ShiguangTvPerf: metric=HOME_READY elapsedMs=102 secret=https://x",
            "1760000001.003 12 34 I OtherTag: metric=HOME_READY elapsedMs=7",
            "1760000001.004 12 34 I ShiguangTvPerf: metric=UNKNOWN elapsedMs=8",
            "1760000001.005 12 34 I ShiguangTvPerf: metric=LIVE_FIRST_FRAME elapsedMs=90000000",
        ])
        self.assertEqual(list(parse_metrics(raw, 1760000001).values()), [("HOME_READY", 101)])

    def test_repeated_polls_deduplicate(self):
        raw = "1760000001.001 12 34 I ShiguangTvPerf: metric=PLAY_FIRST_FRAME elapsedMs=300"
        collection = parse_metrics(raw, 1760000001)
        collection.update(parse_metrics(raw, 1760000001))
        self.assertEqual(len(collection), 1)

    def test_memory_only_exact_app(self):
        raw = ("** MEMINFO in pid 123 [com.lshai.cloudscreen] **\n"
               " TOTAL PSS: 12,345 TOTAL RSS: 14,000\n"
               "** MEMINFO in pid 999 [other.package] **\n TOTAL PSS: 99,999\n")
        self.assertEqual(pss_kb(raw), 12345)
        legacy = "** MEMINFO in pid 123 [com.lshai.cloudscreen] **\n TOTAL  4321   55\n"
        self.assertEqual(pss_kb(legacy), 4321)
        self.assertIsNone(pss_kb("TOTAL PSS: 100"))

    def test_missing_metrics_not_false_pass(self):
        report = make_report({}, [{"elapsedSeconds": 0, "pssKb": None}], 1)
        self.assertEqual(report["missingMetrics"], list(METRICS))
        self.assertEqual(report["missingMemorySamples"], 1)
        self.assertEqual(report["metricsMs"]["PLAY_FIRST_FRAME"]["count"], 0)

    def test_distribution_and_sanitized_report(self):
        events = {("1760000001.001", "123", "456", "HOME_READY", 100): ("HOME_READY", 100)}
        report = make_report(events, [{"elapsedSeconds": 0, "pssKb": 9000}], 1.34)
        self.assertEqual(report["metricsMs"]["HOME_READY"]["median"], 100)
        self.assertEqual(report["durationSeconds"], 1.3)
        self.assertNotIn("1760000001", json.dumps(report))
        self.assertEqual(distribution(range(1, 101))["p95"], 95)


def main():
    if sys.argv[1:] == ["--self-test"]:
        suite = unittest.defaultTestLoader.loadTestsFromTestCase(PerfTests)
        return 0 if unittest.TextTestRunner(verbosity=2).run(suite).wasSuccessful() else 1
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial", required=True, help="Existing authorized TV only")
    parser.add_argument("--seconds", type=int, default=300, help="Collection duration 30–86400 seconds")
    parser.add_argument("--sample-every", type=int, default=30, help="ADB sample interval 30–600 seconds")
    parser.add_argument("--expect", action="append", choices=METRICS, default=[],
                        help="Expected metric; repeat for multiple scenarios")
    parser.add_argument("--output", type=Path, help="Optional sanitized JSON file (must not already exist)")
    parser.add_argument("--adb", default="adb")
    args = parser.parse_args()
    if not 30 <= args.seconds <= 86400 or not 30 <= args.sample_every <= 600:
        parser.error("Duration 30–86400; sample interval 30–600 seconds")
    if args.output and args.output.exists():
        parser.error("Output already exists; choose a new report file")
    try:
        report = collect(args)
        encoded = json.dumps(report, indent=2, ensure_ascii=True) + "\n"
        if args.output:
            with args.output.open("x", encoding="utf-8") as stream:
                stream.write(encoded)
        print(encoded, end="")
        if len(report["missingMetrics"]) == len(METRICS) or any(
                m in report["missingMetrics"] for m in args.expect):
            print("INCOMPLETE: missing requested timing samples; not a passed performance test", file=sys.stderr)
            return 2
        return 0
    except (PerfError, OSError) as exc:
        # Never emit device output; a destination failure can be reported generically.
        print("FAIL " + (str(exc) if isinstance(exc, PerfError) else "Cannot write output file"), file=sys.stderr)
        return 1


if __name__ == "__main__":
    sys.exit(main())
