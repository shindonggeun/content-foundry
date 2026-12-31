import json
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

from render_preview import check_probe, run_preview


def probe():
    return {
        "format": {"duration": "11.0"},
        "streams": [
            {"codec_type": "video", "width": 1080, "height": 1920, "codec_name": "h264",
             "pix_fmt": "yuv420p", "avg_frame_rate": "30/1", "nb_read_frames": "330", "duration": "11"},
            {"codec_type": "audio", "codec_name": "aac", "sample_rate": "48000", "channels": 2, "duration": "11.01"},
        ],
    }


class PreviewTests(unittest.TestCase):
    def test_probe(self):
        data = probe()
        data["streams"].reverse()
        check_probe(data, 11000)
        for stream, key, value in [
            (0, "width", 720), (0, "height", 1080), (0, "avg_frame_rate", "24/1"),
            (0, "nb_read_frames", "329"), (0, "duration", "nan"), (0, "codec_name", "vp9"),
            (1, "sample_rate", "44100"), (1, "duration", "5"), (1, "codec_name", "mp3"),
        ]:
            with self.subTest(key=key, value=value):
                data = probe()
                data["streams"][stream][key] = value
                with self.assertRaisesRegex(ValueError, key):
                    check_probe(data, 11000)

    def test_missing_or_extra_tracks(self):
        video, audio = probe()["streams"]
        for streams in [[video], [audio], [video, audio, audio]]:
            with self.assertRaises(ValueError):
                check_probe({**probe(), "streams": streams}, 11000)

    @patch("render_preview.shutil.which", return_value="/local/chromium")
    @patch("render_preview.execute")
    def test_rerun_preserves_evidence_and_failures(self, execute, _browser):
        raw = json.dumps(probe()).encode()
        invalid = json.dumps({**probe(), "format": {"duration": "12"}}).encode()
        silence = bytes(11 * 48000 * 2 * 2)
        execute.side_effect = [
            b"", raw, silence, b"", invalid, b"", raw, b"\x01" + silence[1:], RuntimeError("render failed"),
        ]
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            for code in [0, 1, 1, 1]:
                self.assertEqual(run_preview(root), code)
            reports = [json.loads(p.read_text()) for p in root.glob("*/report.json")]
            self.assertEqual(len(reports), 4)
            by_stage = {report["stage"]: report for report in reports}
            self.assertEqual(by_stage["complete"]["status"], "passed")
            self.assertIn("무음", by_stage["decode"]["error"])
            self.assertEqual(by_stage["render"]["error"], "render failed")
            failed = by_stage["ffprobe"]
            self.assertIn("duration", failed["error"])
            self.assertEqual(Path(failed["output"]).with_name("ffprobe.json").read_bytes(), invalid)

    @patch("render_preview.shutil.which", return_value="/local/chromium")
    @patch("render_preview.execute")
    def test_truncated_silence(self, execute, _browser):
        execute.side_effect = [b"", json.dumps(probe()).encode(), bytes(100)]
        with tempfile.TemporaryDirectory() as temp:
            self.assertEqual(run_preview(Path(temp)), 1)
            report = json.loads(next(Path(temp).glob("*/report.json")).read_text())
            self.assertIn("PCM 길이", report["error"])

    @patch("render_preview.shutil.which", return_value=None)
    @patch("render_preview.execute")
    def test_no_browser_no_download(self, execute, _browser):
        with tempfile.TemporaryDirectory() as temp:
            self.assertEqual(run_preview(Path(temp)), 1)
            execute.assert_not_called()
            report = json.loads(next(Path(temp).glob("*/report.json")).read_text())
            self.assertIn("Chromium", report["error"])
