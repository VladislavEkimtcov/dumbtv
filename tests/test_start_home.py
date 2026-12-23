"""Starting dumbtv home at the end of an install, on a TV that may be asleep.

`am start -W` waits until the activity draws, and a sleeping TV never draws it, so
launcher/install.sh hung for ever when the TV fell asleep during an install.

Run: python3 -m unittest discover -s tests -v
"""
import os
from pathlib import Path
import subprocess
import tempfile
import time
import unittest

ROOT = Path(__file__).resolve().parents[1]

# A TV whose `am start -W` blocks while it sleeps, as a real one does. Any key press is logged.
SLEEPY_ADB = r'''#!/usr/bin/env bash
case "$*" in
  *"get-state"*) echo device ;;
  *"dumpsys power"*) echo "$*" >> "$LOG"; [[ -f "$AWAKE" ]] && echo "  mWakefulness=Awake" || echo "  mWakefulness=Asleep"
     # a real one goes on for pages, more than a pipe holds
     for ((i = 0; i < 3000; i++)); do echo "  Wake Locks: size=0, and more of the same after it"; done ;;
  *"input keyevent"*) echo "$*" >> "$LOG" ;;
  *"am start -W -n tv.dumbtv.home/.Home"*) echo "$*" >> "$LOG"
     while [[ ! -f "$AWAKE" ]]; do sleep 0.2; done; echo "Status: ok" ;;
  *) exit 92 ;;
esac
'''


class StartHomeTest(unittest.TestCase):
    def start(self, awake=True, bound="20"):
        with tempfile.TemporaryDirectory() as tmp:
            tmp = Path(tmp)
            adb = tmp / "adb"
            adb.write_text(SLEEPY_ADB)
            adb.chmod(0o755)
            if awake:
                (tmp / "awake").touch()
            env = dict(os.environ, AWAKE=str(tmp / "awake"), LOG=str(tmp / "log"))
            script = ('sh_() { "$ADB" shell "$@" </dev/null; }; ADB=$1; source "$2"; '
                      'start_home tv.dumbtv.home/.Home "$3"; echo "exit $?"')
            began = time.monotonic()
            result = subprocess.run(["bash", "-c", script, "bash", str(adb),
                                     str(ROOT / "scripts" / "home.sh"), bound],
                                    env=env, capture_output=True, text=True, timeout=60)
            took = time.monotonic() - began
            log = (tmp / "log").read_text().splitlines() if (tmp / "log").exists() else []
            return result, took, log

    def test_a_tv_that_is_on(self):
        result, took, log = self.start()
        self.assertIn("exit 0", result.stdout, result.stderr)
        self.assertLess(took, 10)
        self.assertNotIn("did not draw", result.stdout)
        self.assertFalse(any("keyevent" in line for line in log), log)

    def test_a_tv_that_is_on_is_seen_as_on_under_pipefail(self):
        with tempfile.TemporaryDirectory() as tmp:
            tmp = Path(tmp)
            adb = tmp / "adb"
            adb.write_text(SLEEPY_ADB)
            adb.chmod(0o755)
            script = ('set -euo pipefail; sh_() { "$ADB" shell "$@" </dev/null; }; ADB=$1; source "$2"; '
                      'tv_awake && echo on || echo off')
            for word in ("off", "on"):
                env = dict(os.environ, AWAKE=str(tmp / "awake"), LOG=str(tmp / "log"))
                result = subprocess.run(["bash", "-c", script, "bash", str(adb), str(ROOT / "scripts" / "home.sh")],
                                        env=env, capture_output=True, text=True, timeout=60)
                self.assertEqual(word, result.stdout.strip(), result.stderr)
                (tmp / "awake").touch()

    def test_a_tv_that_falls_asleep_is_not_woken_and_cannot_hang_the_install(self):
        result, took, log = self.start(awake=False, bound="2")
        self.assertIn("exit 0", result.stdout, result.stderr)
        self.assertLess(took, 10)
        self.assertIn("did not draw", result.stdout)
        self.assertFalse(any("keyevent" in line for line in log), log)

    def test_install_and_undo_leave_a_tv_that_is_off_alone(self):
        for mode in ("--build", "--undo"):
            with tempfile.TemporaryDirectory() as tmp:
                tmp = Path(tmp)
                adb = tmp / "adb"
                adb.write_text(SLEEPY_ADB)
                adb.chmod(0o755)
                env = dict(os.environ, ADB=str(adb), AWAKE=str(tmp / "awake"), LOG=str(tmp / "log"))
                result = subprocess.run(["bash", str(ROOT / "launcher" / "install.sh"), mode],
                                        env=env, capture_output=True, text=True, timeout=60)
                self.assertEqual(1, result.returncode, result.stdout + result.stderr)
                self.assertIn("the TV is off", result.stderr)
                self.assertEqual(["shell dumpsys power"], (tmp / "log").read_text().splitlines())


if __name__ == "__main__":
    unittest.main()
