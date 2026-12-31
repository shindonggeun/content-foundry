from array import array
import json
import os
from pathlib import Path
import signal
import subprocess
import sys
import tempfile
import time
import unittest
from unittest.mock import patch

import production_flow
from production_flow import DRAFT, GROUPS, RATE, check_voices, keep_evidence, lag, run_flow, topics


class TopicTests(unittest.TestCase):
    def test_dead_letter_topics_double_the_retention(self):
        found = topics("# 설명\n\nworkflow.events.v1 100\nworkflow.notifications.v1 100\njob.render.v1 50\n")
        self.assertEqual(found, {
            "workflow.events.v1": 100, "workflow.events.v1.dlt": 200, "workflow.notifications.v1": 100,
            "job.render.v1": 50, "job.render.v1.dlt": 100,
        })


class LagTests(unittest.TestCase):
    HEADER = "GROUP TOPIC PARTITION CURRENT-OFFSET LOG-END-OFFSET LAG CONSUMER-ID HOST CLIENT-ID\n"

    def test_sums_every_group_and_counts_uncommitted_partitions(self):
        first, second, third = sorted(GROUPS)
        described = (f"\n{self.HEADER}{first} t 0 5 7 2 c /h i\n{first} t 1 - 3 - c /h i\n\n"
                     f"Consumer group '{second}' has no active members.\n\n{self.HEADER}{second} u 0 1 1 0 - - -\n"
                     f"{self.HEADER}{third} v 0 - 0 - c /h i\n")
        self.assertEqual(lag(described), 5)
        with self.assertRaisesRegex(ValueError, third):
            lag(described[:described.rindex(self.HEADER)])


class VoiceTests(unittest.TestCase):
    def pcm(self, *peaks):
        return b"".join(array("h", [peak]).tobytes() + bytes(2 * (scene["durationMs"] * RATE // 1000 - 1))
                        for peak, scene in zip(peaks, DRAFT["scenes"], strict=True))

    def test_every_scene_needs_a_voice(self):
        check_voices(self.pcm(-9000, 9000))
        for peaks, number in [((0, 9000), 1), ((9000, 20), 2)]:
            with self.subTest(number=number), self.assertRaisesRegex(ValueError, f"장면 {number}"):
                check_voices(self.pcm(*peaks))


class EvidenceTests(unittest.TestCase):
    def test_secrets_are_masked_and_one_unreadable_part_does_not_hide_the_rest(self):
        class Broken:
            postgres, broker, hidden = "db", "broker", ["s3cret", None]

            def rows(self, query):
                if "outbox" in query:
                    raise RuntimeError("s3cret 연결 실패")
                return [{"id": "1"}]

            def groups(self):
                raise RuntimeError("꺼짐")

        with tempfile.TemporaryDirectory() as temp:
            stack, output, report = Broken(), Path(temp, "out"), {}
            stack.work = Path(temp, "work")
            output.mkdir()
            stack.work.mkdir()
            stack.logs = [stack.work / "worker-3.log"]
            stack.logs[0].write_text("password=s3cret\n")
            keep_evidence(stack, output, report)
            texts = {path.name: path.read_text() for path in output.iterdir()}
        self.assertEqual(sorted(texts), report["evidence"])
        self.assertNotIn("s3cret", "".join(texts.values()))
        state = json.loads(texts["state.json"])
        self.assertEqual(state["jobs"], [{"id": "1"}])
        self.assertIn("읽지 못했습니다", state["outbox"])
        self.assertIn("password=[가림]", texts["worker-3.log"])


class InterruptTests(unittest.TestCase):
    SCRIPT = """
import signal, subprocess, sys, tempfile
from pathlib import Path
from unittest.mock import patch
import production

stubborn = [sys.executable, "-c", "import signal, time; signal.signal(signal.SIGTERM, signal.SIG_IGN); print('ready', flush=True); time.sleep(60)"]
popen = subprocess.Popen
signal.signal(signal.SIGTERM, production.interrupt)
with tempfile.TemporaryDirectory() as temp:
    log = Path(temp, "app.log")
    with patch("subprocess.Popen", lambda _, **options: popen(stubborn, **options)):
        try:
            with production.role(log, Path(temp), None) as process:
                print(process.pid, flush=True)
                while "ready" not in log.read_text():
                    pass
                print("ready", flush=True)
                signal.pause()
        except KeyboardInterrupt:
            print("stopped", process.poll(), flush=True)
"""

    def test_a_second_signal_does_not_leave_a_process_behind(self):
        """앞 신호로 정리하는 동안 다시 멈추라고 해도 말을 듣지 않는 프로세스까지 끝낸다."""
        with subprocess.Popen([sys.executable, "-B", "-c", self.SCRIPT], cwd=Path(__file__).parent, stdout=subprocess.PIPE, text=True) as runner:
            pid = int(runner.stdout.readline())
            self.assertEqual(runner.stdout.readline(), "ready\n")
            runner.send_signal(signal.SIGTERM)
            time.sleep(1)
            runner.send_signal(signal.SIGINT)
            self.assertEqual(runner.stdout.readline(), f"stopped {-signal.SIGKILL}\n")
        self.assertEqual(runner.returncode, 0)
        with self.assertRaises(ProcessLookupError):
            os.kill(pid, 0)


class PreparationTests(unittest.TestCase):
    @patch.object(production_flow, "missing", return_value=["docker pull x"])
    def test_missing_tools_stop_before_anything_starts(self, _missing):
        with tempfile.TemporaryDirectory() as temp:
            self.assertEqual(run_flow(Path(temp, "out"), 1), 1)
            self.assertEqual(list(Path(temp).iterdir()), [])


if __name__ == "__main__":
    unittest.main()
