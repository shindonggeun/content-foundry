"""체크인된 대본의 오프라인 렌더와 재생 검사."""
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile

WORKER = Path(__file__).resolve().parents[2] / "workers/render"
DRAFT = Path(__file__).with_name("draft.json")
FPS = 30
TOLERANCE_MS = 50  # workers/render/src/render-checks.ts와 동일


def check_probe(probe, duration_ms):
    streams = probe["streams"]
    if sorted(s["codec_type"] for s in streams) != ["audio", "video"]:
        raise ValueError("비디오와 오디오가 각각 한 트랙이어야 합니다")
    tracks = {s["codec_type"]: s for s in streams}
    video, audio = tracks["video"], tracks["audio"]
    expected = {
        "width": 1080, "height": 1920, "codec_name": "h264", "pix_fmt": "yuv420p",
        "avg_frame_rate": f"{FPS}/1", "nb_read_frames": str((duration_ms * FPS + 999) // 1000),
    }
    for stream, fields in [(video, expected), (audio, {"codec_name": "aac", "sample_rate": "48000"})]:
        for key, value in fields.items():
            if stream.get(key) != value:
                raise ValueError(f"{key}: {stream.get(key)} (기대값 {value})")
    if audio["channels"] <= 0:
        raise ValueError("오디오 채널 수를 확인하세요")
    for name, data in [("format", probe["format"]), ("video", video), ("audio", audio)]:
        actual = float(data["duration"]) * 1000
        if not abs(actual - duration_ms) <= TOLERANCE_MS:
            raise ValueError(f"{name} duration: {actual}ms (기대값 {duration_ms}ms)")
    return audio["channels"]


def execute(command, env):
    result = subprocess.run(command, cwd=WORKER, env=env, capture_output=True, timeout=300)
    if result.returncode:
        message = (result.stderr or result.stdout).decode(errors="replace").strip()
        raise RuntimeError(f"{command[0]} 종료 코드 {result.returncode}: {message[-3000:]}")
    return result.stdout


def probe_movie(movie, env):
    """[check_probe] 가 읽는 ffprobe 의 결과."""
    return execute([
        "ffprobe", "-v", "error", "-count_frames", "-show_entries",
        "stream=codec_type,codec_name,width,height,pix_fmt,avg_frame_rate,nb_read_frames,"
        "sample_rate,channels,duration:format=duration", "-of", "json", str(movie),
    ], env)


def render(directory, report):
    duration = sum(scene["durationMs"] for scene in json.loads(DRAFT.read_text(encoding="utf-8"))["scenes"])
    report["expectedDurationMs"] = duration
    browser = shutil.which(os.environ.get("REMOTION_BROWSER_EXECUTABLE", "chromium"))
    if not browser:
        raise FileNotFoundError("로컬 Chromium 실행 파일을 확인하세요 (REMOTION_BROWSER_EXECUTABLE)")
    movie = directory / "preview.mp4"
    with tempfile.TemporaryDirectory() as home:
        env = {"PATH": os.environ["PATH"], "HOME": home, "TMPDIR": home,
               "REMOTION_BROWSER_EXECUTABLE": str(Path(browser).absolute())}
        report["stage"] = "render"
        execute(["node", "scripts/fixture-preview-smoke.mjs", str(directory)], env)
        report["stage"] = "ffprobe"
        data = probe_movie(movie, env)
        (directory / "ffprobe.json").write_bytes(data)
        channels = check_probe(json.loads(data), duration)
        report["stage"] = "decode"
        # 두 트랙 모두 끝까지 디코딩하고 무음은 PCM 표본으로 확인한다.
        pcm = execute([
            "ffmpeg", "-nostdin", "-v", "error", "-xerror", "-i", str(movie),
            "-map", "0:v:0", "-f", "null", "-", "-map", "0:a:0", "-f", "s16le", "pipe:1",
        ], env)
        # s16le 표본당 2바이트. 트랙 메타데이터와 별도로 실제 디코딩 길이를 확인한다.
        pcm_ms = len(pcm) * 1000 / (2 * channels * 48000)
        report["decodedAudioMs"] = pcm_ms
        if abs(pcm_ms - duration) > TOLERANCE_MS:
            raise ValueError(f"PCM 길이: {pcm_ms}ms (기대값 {duration}ms)")
        if any(pcm):
            raise ValueError("오디오가 무음이 아닙니다")


def run_preview(root):
    try:
        root.mkdir(parents=True, exist_ok=True)
        directory = Path(tempfile.mkdtemp(prefix="preview-", dir=root.resolve()))
        report = {"output": str(directory / "preview.mp4"), "stage": "prepare"}
        try:
            render(directory, report)
            report.update(status="passed", stage="complete")
        except (OSError, RuntimeError, ValueError, KeyError, TypeError, subprocess.TimeoutExpired) as exc:
            report.update(status="failed", error=str(exc))
        path = directory / "report.json"
        path.write_text(json.dumps(report, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    except OSError as exc:
        print(f"{root}: {exc}", file=sys.stderr)
        return 1
    print(path)
    if "error" in report:
        print(report["error"], file=sys.stderr)
        return 1
    return 0
