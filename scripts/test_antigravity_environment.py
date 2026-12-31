import json
import os
import shutil
import stat
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path


ROOT = Path(__file__).resolve().parents[1]


def find_bash():
    candidates = [
        Path(r"C:\Program Files\Git\bin\bash.exe"),
        Path(r"C:\Program Files\Git\usr\bin\bash.exe"),
    ]
    for path in candidates:
        if path.is_file():
            return str(path)
    found = shutil.which("bash")
    return found


def make_fake_bin(directory, *, include_java=True, include_node=True, include_npm=True,
                  npm_fail=False, include_docker=False, include_ffmpeg=False, include_gh=False):
    directory.mkdir(parents=True, exist_ok=True)
    # Symlink or wrap git and python from host so scripts can inspect repo and run python
    git_bin = shutil.which("git")
    py_bin = sys.executable

    def write_tool(name, body):
        script = directory / name
        script.write_text("#!/usr/bin/env bash\n" + body + "\n", encoding="utf-8", newline="\n")
        script.chmod(script.stat().st_mode | stat.S_IXUSR | stat.S_IXGRP | stat.S_IXOTH)

    def to_posix(path_str):
        p = Path(path_str).resolve()
        if os.name == "nt":
            drive = p.drive.rstrip(":").lower()
            rest = p.as_posix().split(":", 1)[-1]
            return f"/{drive}{rest}"
        return p.as_posix()

    if git_bin:
        write_tool("git", f'exec "{to_posix(git_bin)}" "$@"')
    write_tool("python3", f'exec "{to_posix(py_bin)}" "$@"')
    write_tool("python", f'exec "{to_posix(py_bin)}" "$@"')

    if include_java:
        write_tool("java", 'echo \'openjdk version "21.0.5" 2026-10-15\' >&2; exit 0')
    if include_node:
        write_tool("node", 'echo "v26.13.0"; exit 0')
    if include_npm:
        if npm_fail:
            write_tool("npm", 'echo "ERR! network timeout" >&2; exit 1')
        else:
            write_tool(
                "npm",
                'if [[ "$1" == "-v" ]]; then echo "11.0.0"; exit 0; fi\n'
                'prefix=""\n'
                'while (( $# > 0 )); do\n'
                '  if [[ "$1" == "--prefix" ]]; then prefix="$2"; shift 2; continue; fi\n'
                '  shift\n'
                'done\n'
                'if [[ -n "$prefix" ]]; then mkdir -p "$prefix/node_modules"; fi\n'
                'echo "fake-npm-ci-called" >> "${CF_FAKE_NPM_LOG:-/dev/null}"\n'
                'exit 0',
            )
    if include_docker:
        write_tool("docker", 'echo "29.10.2"; exit 0')
    if include_ffmpeg:
        write_tool("ffmpeg", 'echo "ffmpeg version 7.1"; exit 0')
        write_tool("ffprobe", 'echo "ffprobe version 7.1"; exit 0')
    if include_gh:
        write_tool("gh", 'echo "gh version 2.65.0"; exit 0')


def make_synthetic_repo(base_dir):
    repo = base_dir / "repo"
    for rel in (
        ".agents/environment.json",
        "scripts/setup-common.sh",
        "scripts/setup-antigravity.sh",
        "scripts/verify-environment.sh",
        "backend/gradle/wrapper/gradle-wrapper.properties",
        "backend/gradlew",
        "frontend/package-lock.json",
        "workers/render/package-lock.json",
    ):
        src = ROOT / rel
        dst = repo / rel
        dst.parent.mkdir(parents=True, exist_ok=True)
        shutil.copy2(src, dst)
    for skill in ("orchestrator", "issue", "issue-start", "pr", "cloud-supervisor"):
        dst = repo / ".agents/skills" / skill / "SKILL.md"
        dst.parent.mkdir(parents=True, exist_ok=True)
        shutil.copy2(ROOT / ".agents/skills" / skill / "SKILL.md", dst)
    subprocess.run(["git", "init", "-q"], cwd=repo, check=True)
    subprocess.run(["git", "remote", "add", "origin", "https://github.com/shindonggeun/content-foundry.git"],
                   cwd=repo, check=True)
    return repo


class AntigravityEnvironmentTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.bash = find_bash()
        if not cls.bash:
            raise unittest.SkipTest("bash executable required for shell setup tests")

    def run_bash(self, repo, script_rel, fake_bin, extra_env=None):
        def to_posix(p):
            p = Path(p).resolve()
            if os.name == "nt":
                return f"/{p.drive.rstrip(':').lower()}{p.as_posix().split(':', 1)[-1]}"
            return p.as_posix()

        env = {
            "PATH": f"{to_posix(fake_bin)}:/usr/bin:/bin",
            "HOME": to_posix(repo.parent / "home"),
            "CF_SYNTHETIC_ENV": "1",
            "CF_SETUP_STATE_DIR": to_posix(repo.parent / "state"),
            "CF_VERIFY_OUTPUT": to_posix(repo.parent / "state/verify.json"),
            "SUPER_SECRET_TOKEN": "ghp_DO_NOT_LEAK_1234567890",
            "OPENAI_API_KEY": "sk-DO_NOT_LEAK_9999999",
            "SYSTEMROOT": os.environ.get("SYSTEMROOT", ""),
            "WINDIR": os.environ.get("WINDIR", ""),
            "TEMP": os.environ.get("TEMP", ""),
            "TMP": os.environ.get("TMP", ""),
        }
        if extra_env:
            env.update(extra_env)
        (repo.parent / "home").mkdir(exist_ok=True)
        return subprocess.run(
            [self.bash, script_rel],
            cwd=repo,
            env=env,
            capture_output=True,
            text=True,
            encoding="utf-8",
            errors="replace",
            timeout=45,
            check=False,
        )

    def test_environment_json_schema_and_no_auto_terminals(self):
        data = json.loads((ROOT / ".agents/environment.json").read_text(encoding="utf-8"))
        self.assertEqual(data, {"install": "bash scripts/setup-antigravity.sh"})
        self.assertNotIn("terminals", data)

    def test_idempotent_two_runs_and_secret_redaction(self):
        with tempfile.TemporaryDirectory(prefix="cf-agy-env-") as tmp:
            base = Path(tmp)
            repo = make_synthetic_repo(base)
            fake_bin = base / "bin"
            npm_log = base / "npm.log"
            make_fake_bin(fake_bin, include_docker=False, include_ffmpeg=False, include_gh=False)

            first = self.run_bash(repo, "scripts/setup-antigravity.sh", fake_bin,
                                  {"CF_FAKE_NPM_LOG": npm_log.as_posix()})
            self.assertEqual(first.returncode, 0, first.stdout + first.stderr)
            self.assertEqual(len(npm_log.read_text(encoding="utf-8").splitlines()), 2)

            second = self.run_bash(repo, "scripts/setup-antigravity.sh", fake_bin,
                                   {"CF_FAKE_NPM_LOG": npm_log.as_posix()})
            self.assertEqual(second.returncode, 0, second.stdout + second.stderr)
            # Second run must skip npm ci because lockfile hash matches
            self.assertEqual(len(npm_log.read_text(encoding="utf-8").splitlines()), 2)

            verify_json = (base / "state/verify.json").read_text(encoding="utf-8")
            combined = first.stdout + first.stderr + second.stdout + second.stderr + verify_json
            self.assertNotIn("ghp_DO_NOT_LEAK_1234567890", combined)
            self.assertNotIn("sk-DO_NOT_LEAK_9999999", combined)

            report = json.loads(verify_json)
            self.assertEqual(report["provider"], "antigravity")
            self.assertEqual(report["status"], "DEGRADED_OPTIONAL")
            self.assertEqual(report["evidence_source"], "synthetic")
            self.assertEqual(report["repository"], "shindonggeun/content-foundry")
            self.assertEqual(report["missing_required"], [])
            self.assertIn("docker", report["missing_optional"])
            self.assertIn("ffmpeg", report["missing_optional"])
            self.assertFalse(report["secrets_logged"])

    def test_missing_required_runtime_fails_cleanly(self):
        with tempfile.TemporaryDirectory(prefix="cf-agy-env-") as tmp:
            base = Path(tmp)
            repo = make_synthetic_repo(base)
            fake_bin = base / "bin"
            make_fake_bin(fake_bin, include_java=False)

            res = self.run_bash(repo, "scripts/setup-antigravity.sh", fake_bin)
            self.assertEqual(res.returncode, 10)
            self.assertIn("java-21", res.stderr)

    def test_network_or_npm_install_failure_stops_safely(self):
        with tempfile.TemporaryDirectory(prefix="cf-agy-env-") as tmp:
            base = Path(tmp)
            repo = make_synthetic_repo(base)
            fake_bin = base / "bin"
            make_fake_bin(fake_bin, npm_fail=True)

            res = self.run_bash(repo, "scripts/setup-antigravity.sh", fake_bin)
            self.assertEqual(res.returncode, 21)
            self.assertIn("npm ci 실패", res.stderr)

    def test_codex_and_claude_do_not_auto_run_antigravity_environment_json(self):
        agents_md = (ROOT / "AGENTS.md").read_text(encoding="utf-8")
        claude_md = (ROOT / "CLAUDE.md").read_text(encoding="utf-8")
        self.assertNotIn("environment.json", agents_md)
        self.assertNotIn("environment.json", claude_md)
        sync = subprocess.run(
            [sys.executable, "-B", "-X", "utf8", str(ROOT / "scripts/sync_codex_skills.py"), "--check"],
            cwd=ROOT,
            capture_output=True,
            text=True,
            encoding="utf-8",
            check=False,
        )
        self.assertEqual(sync.returncode, 0, sync.stdout + sync.stderr)
        self.assertTrue((ROOT / ".agents/environment.json").is_file())


if __name__ == "__main__":
    unittest.main()
