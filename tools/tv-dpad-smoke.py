#!/usr/bin/env python3
"""TV remote smoke regression; no credentials, no install, no device discovery/connect."""
import argparse
import re
import subprocess
import sys
import time
import unittest
import xml.etree.ElementTree as ET

PACKAGE = "com.lshai.cloudscreen"
APP = PACKAGE + "/."
KEYS = {"UP": "KEYCODE_DPAD_UP", "DOWN": "KEYCODE_DPAD_DOWN",
        "LEFT": "KEYCODE_DPAD_LEFT", "RIGHT": "KEYCODE_DPAD_RIGHT"}
RESULT = re.compile(r"\d+\s*部\s*·\s*\d+\s*条结果")
EPISODES = re.compile(r"(?:选择集数|选集\s*·\s*共\s*\d+\s*集)")
HOME = re.compile(r"电视直播")


class SmokeError(RuntimeError):
    pass


def parse_dump(raw):
    start, end = raw.find("<hierarchy"), raw.rfind("</hierarchy>")
    if start < 0 or end < start:
        raise SmokeError("No UI hierarchy from device")
    try:
        return ET.fromstring(raw[start:end + len("</hierarchy>")])
    except ET.ParseError as exc:
        raise SmokeError("Unreadable UI hierarchy") from exc


def labels(node):
    return [n.get(key).strip() for n in node.iter("node")
            for key in ("text", "content-desc")
            if n.get("package") == PACKAGE and n.get(key, "").strip()]


def focus_labels(root):
    focused = [n for n in root.iter("node")
               if n.get("focused") == "true" and n.get("package") == PACKAGE]
    # GridView owns input focus; the selected child identifies the actual
    # episode / search card. Never accept an arbitrary title elsewhere in it.
    if len(focused) != 1:
        return []
    node = focused[0]
    selected = [n for n in node.iter("node") if n is not node
                and n.get("selected") == "true"]
    if len(selected) == 1:
        return labels(selected[0])
    if len(selected) > 1:
        return []
    if node.get("class") in ("android.widget.GridView", "android.widget.ListView",
                             "androidx.recyclerview.widget.RecyclerView"):
        return []
    return labels(node)


def has_title(items, title):
    return any(x == title for x in items)


def has_episode(items, number):
    exact = re.compile(rf"^第\s*{number}\s*集(?:\s*▶)?(?:\s*(?:·\s*)?(?:看过|已看|已看完|未看|看了一半|无记录|进度未知|观看过|未看完|继续看))?$")
    return any(exact.fullmatch(x) for x in items)


def has_marker(items, marker):
    return any(marker.search(x) for x in items)


def home_screen(root):
    items = labels(root)
    # The header may be off-screen after restoring a card on a later row.
    recycler = any(n.get("class") == "androidx.recyclerview.widget.RecyclerView"
                   for n in root.iter("node"))
    return (has_marker(items, HOME) or recycler) and not (
        has_marker(items, RESULT) or has_marker(items, EPISODES))

def path_arg(raw):
    keys = raw.upper().split(",") if raw else []
    keys = [key.strip() for key in keys]
    if len(keys) > 40 or any(k not in KEYS for k in keys):
        raise argparse.ArgumentTypeError("Path: at most 40 comma-separated UP/DOWN/LEFT/RIGHT keys")
    return keys


class Adb:
    def __init__(self, executable, serial, timeout):
        self.base = [executable, "-s", serial]
        self.timeout = timeout

    def run(self, *args):
        try:
            p = subprocess.run(self.base + list(args), stdin=subprocess.DEVNULL,
                               stdout=subprocess.PIPE, stderr=subprocess.PIPE,
                               encoding="utf-8", errors="replace", timeout=15)
        except (OSError, subprocess.TimeoutExpired) as exc:
            raise SmokeError("ADB unavailable or timed out") from exc
        if p.returncode:
            raise SmokeError("ADB command failed; confirm device authorization")
        return p.stdout

    def foreground(self):
        raw = self.run("shell", "dumpsys", "activity", "activities")
        # Only the top/resumed activity counts, not background stack entries.
        for line in raw.splitlines():
            if "topResumedActivity" in line or "mResumedActivity" in line:
                match = re.search(r"\b([\w.]+)/(?:\.)?([\w.$]+)", line)
                if match:
                    package, activity = match.groups()
                    return package, activity.split(".")[-1]
        raise SmokeError("Cannot ascertain resumed activity")

    def guard(self, activity):
        if self.foreground() != (PACKAGE, activity):
            raise SmokeError(f"Expected {activity} in foreground; refusing remote input")

    def key(self, key, activity):
        self.guard(activity)
        self.run("shell", "input", "keyevent", key)

    def dump(self):
        return parse_dump(self.run("exec-out", "uiautomator", "dump", "/dev/tty"))

    def wait(self, label, predicate, activity="MainActivity"):
        end = time.monotonic() + self.timeout
        while time.monotonic() < end:
            try:
                if self.foreground() == (PACKAGE, activity) and predicate(self.dump()):
                    print("PASS " + label, flush=True)
                    return
            except SmokeError:
                pass
            time.sleep(0.6)
        raise SmokeError("Timed out: " + label)

    def wait_activity(self, activity):
        end = time.monotonic() + self.timeout
        while time.monotonic() < end:
            if self.foreground() == (PACKAGE, activity):
                print("PASS foreground " + activity, flush=True)
                return
            time.sleep(0.4)
        raise SmokeError("Timed out entering " + activity)

    def move(self, path):
        for direction in path:
            self.key(KEYS[direction], "MainActivity")
            time.sleep(0.2)


def history_screen(root):
    items = labels(root)
    grid = any(n.get("package") == PACKAGE and n.get("class") == "android.widget.GridView"
               and any(child is not n and child.get("package") == PACKAGE
                       for child in n.iter("node")) for n in root.iter("node"))
    title = any(re.fullmatch(r"(?:全部历史(?:\s*·\s*[1-9]\d*\s*部)?|观看历史\s*·\s*[1-9]\d*\s*/\s*[1-9]\d*\s*部)", item)
                for item in items)
    return title and grid and any("选中即从上次位置继续播放" in item or "按 OK 继续播放" in item for item in items)


def run_history(tv, args, first=True):
    if first:
        tv.move(args.home_path)
    tv.wait("all-history entry focused",
            lambda xml: home_screen(xml) and has_title(focus_labels(xml), "全部历史"))
    tv.key("KEYCODE_DPAD_CENTER", "MainActivity")
    tv.wait("populated history grid displayed without crash", history_screen)
    tv.key("KEYCODE_BACK", "MainActivity")
    tv.wait("returned to homepage from all history", home_screen)
    print("TV all-history route PASS.")

def run(args):
    tv = Adb(args.adb, args.serial, args.timeout)
    if tv.run("get-state").strip() != "device":
        raise SmokeError("Specified device not online and authorized")
    features = tv.run("shell", "pm", "list", "features")
    if "android.software.leanback" not in features and "android.hardware.type.television" not in features:
        raise SmokeError("Specified device is not an Android TV / Leanback emulator")
    tv.guard("MainActivity")
    tv.wait("homepage visible", lambda xml: home_screen(xml))
    cycles = getattr(args, "cycles", 1)
    for cycle in range(cycles):
        print(f"Cycle {cycle + 1}/{cycles}", flush=True)
        if args.history_only:
            run_history(tv, args, first=cycle == 0)
        else:
            run_playback_cycle(tv, args, first=cycle == 0)
    print(f"Completed {cycles} guarded navigation cycle(s).", flush=True)


def run_playback_cycle(tv, args, first=True):
    if first:
        tv.move(args.home_path)
    tv.wait("home target focused", lambda xml: has_title(focus_labels(xml), args.title))
    tv.key("KEYCODE_DPAD_CENTER", "MainActivity")
    tv.wait("search result page and fixture visible",
            lambda xml: has_marker(labels(xml), RESULT) and has_title(labels(xml), args.title))
    tv.move(args.result_path)
    tv.wait("search target selected", lambda xml: has_title(focus_labels(xml), args.title))
    tv.key("KEYCODE_DPAD_CENTER", "MainActivity")
    tv.wait("detail episode selector visible",
            lambda xml: has_marker(labels(xml), EPISODES) and has_title(labels(xml), args.title))
    tv.move(args.episode_path)
    tv.wait("requested episode selected", lambda xml: has_episode(focus_labels(xml), args.episode))
    tv.key("KEYCODE_DPAD_CENTER", "MainActivity")
    tv.wait_activity("PlayerActivity")
    # This proves activity transition, not decoded video, audio, or first frame.
    # Controlled playable fixture should be used; verify picture separately.
    tv.key("KEYCODE_BACK", "PlayerActivity")
    tv.wait("returned to detail with original episode focused",
            lambda xml: has_marker(labels(xml), EPISODES)
            and has_episode(focus_labels(xml), args.episode))
    tv.key("KEYCODE_BACK", "MainActivity")
    tv.wait("returned to same search result",
            lambda xml: has_marker(labels(xml), RESULT) and has_title(focus_labels(xml), args.title))
    tv.key("KEYCODE_BACK", "MainActivity")
    tv.wait("returned to same home card",
            lambda xml: home_screen(xml) and has_title(focus_labels(xml), args.title))
    print("TV D-pad route PASS (playback activity only; verify media output separately).")


class ParserTests(unittest.TestCase):
    def node(self, content):
        return parse_dump("prefix<hierarchy>" + content + "</hierarchy>suffix")

    def test_focused_parent_not_whole_grid(self):
        x = self.node(f'<node package="{PACKAGE}" focused="true" class="android.widget.GridView">'
                      f'<node package="{PACKAGE}" selected="true" text="第 2 集 · 看过"/>'
                      f'<node package="{PACKAGE}" text="第 12 集"/></node>')
        self.assertTrue(has_episode(focus_labels(x), 2))
        self.assertFalse(has_episode(focus_labels(x), 12))

    def test_no_selected_item_refuses_grid(self):
        x = self.node(f'<node package="{PACKAGE}" focused="true" class="android.widget.GridView">'
                      f'<node package="{PACKAGE}" text="Fixture"/></node>')
        self.assertEqual(focus_labels(x), [])

    def test_focus_on_home_card_child_label(self):
        x = self.node(f'<node package="{PACKAGE}" focused="true" class="android.widget.LinearLayout">'
                      f'<node package="{PACKAGE}" text="Fixture"/></node>'
                      f'<node package="{PACKAGE}" text="Different fixture"/>')
        self.assertTrue(has_title(focus_labels(x), "Fixture"))
        self.assertFalse(has_title(focus_labels(x), "Different fixture"))

    def test_foreign_package_and_invalid_xml(self):
        x = self.node('<node package="other.app" focused="true" text="Fixture"/>')
        self.assertEqual(focus_labels(x), [])
        with self.assertRaises(SmokeError):
            parse_dump("permission denied")

    def test_only_directional_keys(self):
        self.assertEqual(path_arg("down,right"), ["DOWN", "RIGHT"])
        with self.assertRaises(argparse.ArgumentTypeError):
            path_arg("BACK")

    def test_exact_episode_number(self):
        self.assertTrue(has_episode(["第 12 集 ▶"], 12))
        self.assertTrue(has_episode(["第 12 集 · 已看完"], 12))
        self.assertTrue(has_episode(["第 12 集 ▶\n无记录"], 12))
        self.assertTrue(has_marker(["选集 · 共 12 集"], EPISODES))
        self.assertFalse(has_episode(["第 12 集 ▶"], 2))

    def test_cycles_stop_after_failure_and_never_repeat_initial_path(self):
        from types import SimpleNamespace
        from unittest.mock import Mock, patch
        import contextlib
        import io
        tv = Mock()
        tv.run.side_effect = ["device", "feature:android.software.leanback"]
        args = SimpleNamespace(adb="adb", serial="fixture", timeout=5, history_only=False, cycles=3)
        def fail_second(*args, **kwargs):
            if not kwargs["first"]:
                raise SmokeError("fixture route failed")
        with patch(__name__ + ".Adb", return_value=tv), patch(
            __name__ + ".run_playback_cycle", side_effect=fail_second) as route, contextlib.redirect_stdout(io.StringIO()):
            with self.assertRaises(SmokeError):
                run(args)
        self.assertEqual([call.kwargs["first"] for call in route.call_args_list], [True, False])

    def test_real_history_heading_with_count_and_child_required(self):
        history = self.node(f'<node package="{PACKAGE}" text="观看历史 · 2 / 2 部"/>'
                            f'<node package="{PACKAGE}" text="按 OK 继续播放 · 长按管理"/>'
                            f'<node package="{PACKAGE}" class="android.widget.GridView">'
                            f'<node package="{PACKAGE}" text="Fixture"/></node>')
        missing = self.node(f'<node package="{PACKAGE}" text="观看历史 · 2 / 2 部"/>'
                            f'<node package="{PACKAGE}" text="按 OK 继续播放 · 长按管理"/>'
                            f'<node package="{PACKAGE}" class="android.widget.GridView"/>')
        self.assertTrue(history_screen(history))
        self.assertFalse(history_screen(missing))


    def test_complete_route_and_exact_back_keys(self):
        import contextlib
        import io
        from types import SimpleNamespace
        from unittest.mock import patch

        def focused(text, extra=""):
            return self.node(f'<node package="{PACKAGE}" focused="true" text="{text}"/>'
                             f'<node package="{PACKAGE}" text="{extra}"/>')

        home = focused("Fixture", "电视直播")
        # Simulate a restored later row without the header in the hierarchy.
        home_scrolled = self.node(
            f'<node package="{PACKAGE}" class="androidx.recyclerview.widget.RecyclerView">'
            f'<node package="{PACKAGE}" focused="true" text="Fixture"/></node>')
        result = focused("Fixture", "1 部 · 1 条结果")
        detail = self.node(f'<node package="{PACKAGE}" text="Fixture"/>'
                           f'<node package="{PACKAGE}" text="选择集数（共 2 集）："/>'
                           f'<node package="{PACKAGE}" focused="true" text="第 2 集"/>')
        fixtures = iter([home, home, result, result, detail, detail, detail, result, home_scrolled])
        received = []

        class FakeAdb:
            def __init__(self, *args):
                pass

            def run(self, *args):
                if args == ("get-state",):
                    return "device"
                return "feature:android.software.leanback"

            def guard(self, activity):
                pass

            def wait(self, label, predicate, activity="MainActivity"):
                if not predicate(next(fixtures)):
                    raise SmokeError("mock assertion failed: " + label)

            def move(self, path):
                received.append(("move", path))

            def key(self, key, activity):
                received.append((key, activity))

            def wait_activity(self, activity):
                received.append(("entered", activity))

        args = SimpleNamespace(adb="adb", serial="fixture", timeout=5, title="Fixture",
                               episode=2, history_only=False, home_path=["DOWN"],
                               result_path=["RIGHT"], episode_path=["DOWN"])
        with patch(__name__ + ".Adb", FakeAdb), contextlib.redirect_stdout(io.StringIO()):
            run(args)
        self.assertEqual(
            [x for x in received if x[0].startswith("KEYCODE")],
            [("KEYCODE_DPAD_CENTER", "MainActivity")] * 3
            + [("KEYCODE_BACK", "PlayerActivity"), ("KEYCODE_BACK", "MainActivity"),
               ("KEYCODE_BACK", "MainActivity")])
        self.assertEqual([x for x in received if x[0] == "entered"],
                         [("entered", "PlayerActivity")])

    def test_history_entry_requires_real_populated_history_grid(self):
        home = self.node(f'<node package="{PACKAGE}" text="电视直播"/>'
                         f'<node package="{PACKAGE}" focused="true" text="全部历史"/>')
        empty = self.node(f'<node package="{PACKAGE}" text="全部历史"/>'
                          f'<node package="{PACKAGE}" text="还没有观看记录。"/>')
        history = self.node(f'<node package="{PACKAGE}" text="全部历史"/>'
                            f'<node package="{PACKAGE}" text="选中即从上次位置继续播放 · 长按"/>'
                            f'<node package="{PACKAGE}" class="android.widget.GridView">'
                            f'<node package="{PACKAGE}" text="Fixture"/></node>')
        self.assertFalse(history_screen(home))
        self.assertFalse(history_screen(empty))
        self.assertTrue(history_screen(history))
        from types import SimpleNamespace
        from unittest.mock import Mock
        frames = iter([home, history, home])
        tv = Mock()
        tv.wait.side_effect = lambda label, predicate: self.assertTrue(predicate(next(frames)))
        run_history(tv, SimpleNamespace(home_path=["DOWN"]))
        self.assertEqual([call.args for call in tv.key.call_args_list],
                         [("KEYCODE_DPAD_CENTER", "MainActivity"),
                          ("KEYCODE_BACK", "MainActivity")])

def main():
    if sys.argv[1:] == ["--self-test"]:
        suite = unittest.defaultTestLoader.loadTestsFromTestCase(ParserTests)
        return 0 if unittest.TextTestRunner(verbosity=2).run(suite).wasSuccessful() else 1
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial", required=True, help="Existing authorized device serial; never auto-select")
    parser.add_argument("--history-only", action="store_true", help="Verify populated All History opens and returns")
    parser.add_argument("--title", help="Unique, approved, locally controlled fixture visible on home")
    parser.add_argument("--episode", type=int)
    parser.add_argument("--home-path", type=path_arg, default=[])
    parser.add_argument("--result-path", type=path_arg, default=[])
    parser.add_argument("--episode-path", type=path_arg, default=[])
    parser.add_argument("--cycles", type=int, default=1, help="Repeat from restored focus, 1–20 cycles; stop on first failed assertion.")
    parser.add_argument("--timeout", type=int, default=60)
    parser.add_argument("--adb", default="adb")
    args = parser.parse_args()
    if not 1 <= args.cycles <= 20:
        parser.error("Cycles: 1–20")
    if not 5 <= args.timeout <= 180 or (not args.history_only and
            (args.episode is None or args.episode < 1 or not args.title or not args.title.strip())):
        parser.error("Positive episode, nonempty title, timeout 5–180 seconds required")
    try:
        run(args)
    except SmokeError as exc:
        print("FAIL " + str(exc), file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
