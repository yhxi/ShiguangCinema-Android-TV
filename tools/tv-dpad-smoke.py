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
EPISODES = re.compile(r"选择集数")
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
    exact = re.compile(rf"^第\s*{number}\s*集(?:\s*(?:▶|·\s*看过))?$")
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


def run(args):
    tv = Adb(args.adb, args.serial, args.timeout)
    if tv.run("get-state").strip() != "device":
        raise SmokeError("Specified device not online and authorized")
    features = tv.run("shell", "pm", "list", "features")
    if "android.software.leanback" not in features and "android.hardware.type.television" not in features:
        raise SmokeError("Specified device is not an Android TV / Leanback emulator")
    tv.guard("MainActivity")
    tv.wait("homepage visible", lambda xml: home_screen(xml))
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
        self.assertFalse(has_episode(["第 12 集 ▶"], 2))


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
                               episode=2, home_path=["DOWN"],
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

def main():
    if sys.argv[1:] == ["--self-test"]:
        suite = unittest.defaultTestLoader.loadTestsFromTestCase(ParserTests)
        return 0 if unittest.TextTestRunner(verbosity=2).run(suite).wasSuccessful() else 1
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial", required=True, help="Existing authorized device serial; never auto-select")
    parser.add_argument("--title", required=True, help="Unique, approved, locally controlled fixture visible on home")
    parser.add_argument("--episode", required=True, type=int)
    parser.add_argument("--home-path", type=path_arg, default=[])
    parser.add_argument("--result-path", type=path_arg, default=[])
    parser.add_argument("--episode-path", type=path_arg, default=[])
    parser.add_argument("--timeout", type=int, default=60)
    parser.add_argument("--adb", default="adb")
    args = parser.parse_args()
    if args.episode < 1 or not args.title.strip() or not 5 <= args.timeout <= 180:
        parser.error("Positive episode, nonempty title, timeout 5–180 seconds required")
    try:
        run(args)
    except SmokeError as exc:
        print("FAIL " + str(exc), file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
