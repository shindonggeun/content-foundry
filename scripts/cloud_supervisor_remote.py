"""UTF-8 Codex Cloud and GitHub CLI operations. Called under the authority lock."""

import json
import os
import re
import shutil
import subprocess
import time
from pathlib import Path, PurePosixPath

from cloud_supervisor_state import NO_CONSOLE_WINDOW, SupervisorError, uuid_text


def command(args, cwd):
    return subprocess.run(args, cwd=cwd, encoding="utf-8", errors="strict", capture_output=True,
                          timeout=45, check=False, creationflags=NO_CONSOLE_WINDOW)


def codex_cli():
    executable = shutil.which("codex")
    if not executable:
        raise SupervisorError("CODEX_UNAVAILABLE", "Codex CLI 실행 경로를 확인할 수 없습니다.")
    # npm's Windows shim otherwise starts cmd and Node for each background call.
    shim = Path(executable)
    if os.name == "nt" and shim.suffix.lower() == ".cmd" and shim.is_absolute():
        packages = shim.parent / "node_modules" / "@openai" / "codex" / "node_modules" / "@openai"
        binaries = list(packages.glob("codex-win32-*/vendor/*-pc-windows-msvc/bin/codex.exe"))
        if len(binaries) == 1:
            return str(binaries[0])
    return executable


class Remote:
    def __init__(self, repo, cwd, artifacts):
        self.repo = repo
        self.cwd = cwd
        self.artifacts = artifacts
        self.children = []

    def github(self, *args):
        return command(["gh", *args, "--repo", self.repo], self.cwd)

    def github_json(self, *args):
        result = self.github(*args)
        if result.returncode:
            raise SupervisorError("GITHUB_UNVERIFIED", "GitHub 조회에 실패했습니다.")
        return json.loads(result.stdout)

    def validate_dispatch(self, job):
        issue = self.github_json("issue", "view", str(job["issue"]), "--json", "number,state")
        prs = self.github_json("pr", "list", "--state", "all", "--head", job["branch"], "--json", "number")
        if issue != {"number": job["issue"], "state": "OPEN"} or self.observe_branch(job) or prs:
            raise SupervisorError("DISPATCH_UNVERIFIED", "열린 이슈와 미사용 원격 브랜치를 확인해야 합니다.")

    def observe_branch(self, job):
        branch = command(["git", "ls-remote", "--heads", "origin", "refs/heads/" + job["branch"]], self.cwd)
        if branch.returncode:
            raise SupervisorError("GIT_UNVERIFIED", "원격 브랜치 조회에 실패했습니다.")
        return bool(branch.stdout.strip())

    def observe_pr(self, job):
        fields = ("number,state,baseRefName,headRefName,headRefOid,isCrossRepository,"
                  "isDraft,mergeStateStatus,reviewDecision,files,changedFiles")
        if job["pr"]:
            candidates = [self.github_json("pr", "view", str(job["pr"]), "--json", fields)]
        else:
            candidates = self.github_json("pr", "list", "--state", "all", "--head", job["branch"],
                                          "--json", fields)
        matches = [pr for pr in candidates if pr["baseRefName"] == "main"
                   and pr["headRefName"] == job["branch"] and not pr["isCrossRepository"]]
        if len(matches) != 1:
            return None
        pr = matches[0]
        owned = [PurePosixPath(path) for path in json.loads(job["paths"])]
        files = pr.pop("files")
        pr["inScope"] = bool(files) and pr["changedFiles"] == len(files) and all(
            any(PurePosixPath(file["path"].casefold()).is_relative_to(path) for path in owned) for file in files
        )
        pr["requiredCi"] = False
        if pr["state"] == "OPEN" and not pr["isDraft"]:
            checks = self.github("pr", "checks", str(pr["number"]), "--required", "--json", "bucket")
            buckets = json.loads(checks.stdout) if checks.returncode == 0 and checks.stdout.strip() else []
            if buckets and all(check["bucket"] == "pass" for check in buckets):
                latest = self.github_json("pr", "view", str(pr["number"]), "--json", "headRefOid,baseRefName")
                pr["requiredCi"] = latest == {key: pr[key] for key in ("headRefOid", "baseRefName")}
        return pr

    def merge(self, pr):
        result = self.github("pr", "merge", str(pr["number"]), "--rebase", "--match-head-commit", pr["headRefOid"])
        return result.returncode == 0

    def terminal_event(self, effect_id):
        log = self.artifacts / f"{effect_id}.jsonl"
        if not log.is_file():
            return None
        with log.open("rb") as stream:
            end = stream.seek(0, os.SEEK_END)
            stream.seek(max(0, end - 65_536))
            if end > 65_536:
                stream.readline()
            for line in stream:
                if line.endswith(b"\n"):
                    event = json.loads(line).get("type")
                    if event in ("turn.completed", "turn.failed"):
                        return event
        return None

    def worker_probe_report(self, effect_id, thread):
        log = self.artifacts / f"{effect_id}.jsonl"
        if not log.is_file():
            return None
        observed = None
        started = False
        message = ""
        with log.open("rb") as events:
            for line in events:
                if not line.endswith(b"\n"):
                    break
                event = json.loads(line)
                kind = event.get("type")
                if kind == "thread.started":
                    observed = uuid_text(event.get("thread_id"))
                    if observed != thread:
                        return {}
                elif kind == "turn.started":
                    started = observed == thread
                    message = ""
                elif kind == "item.completed" and started and event.get("item", {}).get("type") == "agent_message":
                    message = event["item"].get("text", "")
                elif kind == "turn.failed":
                    return {}
                elif kind == "turn.completed":
                    if not started or not isinstance(message, str) or len(message) > 4096:
                        return {}
                    message = message.strip()
                    fenced = re.fullmatch(r"```(?:json)?\s*\n(.*?)\n```", message, re.DOTALL)
                    try:
                        report = json.loads(fenced[1] if fenced else message)
                    except ValueError:
                        return {}
                    return report if isinstance(report, dict) else {}
        return None

    def cloud_turn(self, effect, prompt, *, thread=None, profile=None):
        args = [codex_cli(), "exec"]
        if thread:
            args += ["resume", "--cloud", "--json", thread, "-"]
        else:
            args += ["--cloud", "--env", profile["id"], "--model", profile["model"],
                     "--effort", profile["effort"], "--json", "-"]
        self.artifacts.mkdir(exist_ok=True, mode=0o700)
        log = self.artifacts / f"{effect}.jsonl"
        self.children = [child for child in self.children if child.poll() is None]
        with (self.artifacts / f"{effect}.txt").open("x+b") as message, log.open("xb") as stdout, (
            self.artifacts / f"{effect}.stderr"
        ).open("xb") as stderr:
            message.write(prompt.encode("utf-8"))
            message.seek(0)
            env = {key: value for key, value in os.environ.items()
                   if key not in {"CODEX_THREAD_ID", "CODEX_SESSION_ID", "CODEX_TOOL_CALL_ID"}}
            child = subprocess.Popen(args, cwd=self.cwd, env=env, stdin=message, stdout=stdout, stderr=stderr,
                                     creationflags=NO_CONSOLE_WINDOW, start_new_session=os.name != "nt")
            self.children.append(child)
        deadline = time.monotonic() + 45
        observed_thread = None
        with log.open("rb") as events:
            while time.monotonic() < deadline:
                position = events.tell()
                line = events.readline()
                if not line.endswith(b"\n"):
                    if child.poll() is not None:
                        break
                    events.seek(position)
                    time.sleep(0.1)
                    continue
                event = json.loads(line)
                if event.get("type") == "thread.started":
                    observed_thread = uuid_text(event.get("thread_id"))
                if event.get("type") == "turn.started" and observed_thread and thread in (None, observed_thread):
                    return observed_thread
        return None

    def open_for_rename(self, thread, title):
        print(f"Cloud {thread}: /rename {title}", flush=True)
        subprocess.run([codex_cli(), "resume", "--cloud", "--no-alt-screen", thread], cwd=self.cwd, check=True)
