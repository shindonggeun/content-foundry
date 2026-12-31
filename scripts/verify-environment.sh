#!/usr/bin/env bash
# Content Foundry 환경 검증 스크립트.
# 필수 런타임·선택 도구·스킬·에이전트·설정 해시를 검증하며, 환경 변수 실제 값과 비밀값을 절대 출력하지 않는다.
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "${SCRIPT_DIR}/.." && pwd)"
PROVIDER="common"
JSON_MODE="0"

while (( $# > 0 )); do
  case "$1" in
    --provider)
      if (( $# < 2 )); then
        printf '[verify-environment][ERROR] --provider 값이 필요합니다.\n' >&2
        exit 2
      fi
      case "$2" in
        common|antigravity|codex|claude) PROVIDER="$2" ;;
        *)
          printf '[verify-environment][ERROR] 지원하지 않는 provider: %s\n' "$2" >&2
          exit 2
          ;;
      esac
      shift 2
      ;;
    --json)
      JSON_MODE="1"
      shift
      ;;
    -h|--help)
      printf 'Usage: bash scripts/verify-environment.sh [--provider common|antigravity|codex|claude] [--json]\n'
      exit 0
      ;;
    *)
      printf '[verify-environment][ERROR] 알 수 없는 인자: %s\n' "$1" >&2
      exit 2
      ;;
  esac
done

PY_BIN=""
if command -v python3 >/dev/null 2>&1; then
  PY_BIN="python3"
elif command -v python >/dev/null 2>&1; then
  PY_BIN="python"
else
  printf '[verify-environment][ERROR] Python 3 실행 파일이 필요합니다.\n' >&2
  exit 10
fi

if command -v cygpath >/dev/null 2>&1; then
  PY_REPO_ROOT="$(cygpath -m "${REPO_ROOT}")"
else
  PY_REPO_ROOT="${REPO_ROOT}"
fi

PYTHONUTF8=1 PYTHONIOENCODING=utf-8 "${PY_BIN}" -X utf8 - "${PY_REPO_ROOT}" "${PROVIDER}" "${JSON_MODE}" <<'PY'
import hashlib
import json
import os
import re
import shutil
import subprocess
import sys
from datetime import datetime, timezone
from pathlib import Path

repo_root = Path(sys.argv[1]).resolve()
provider = sys.argv[2]
json_mode = sys.argv[3] == "1"


def find_tool(name):
    found = shutil.which(name)
    if found:
        return [found]
    # Support Git Bash / POSIX executable shims during Windows synthetic runs.
    bash = shutil.which("bash")
    for entry in os.environ.get("PATH", "").split(os.pathsep):
        if not entry:
            continue
        candidate = Path(entry) / name
        if candidate.is_file() and bash:
            return [bash, str(candidate)]
    return None


def run_cmd(args, timeout=15):
    resolved = find_tool(args[0])
    if not resolved:
        return 127, "", "FileNotFoundError"
    cmd = resolved + list(args[1:])
    try:
        proc = subprocess.run(
            cmd,
            cwd=str(repo_root),
            capture_output=True,
            text=True,
            encoding="utf-8",
            errors="replace",
            timeout=timeout,
            check=False,
        )
        return proc.returncode, (proc.stdout or "").strip(), (proc.stderr or "").strip()
    except (OSError, subprocess.SubprocessError) as exc:
        return 127, "", type(exc).__name__


def parse_origin_repo():
    code, out, _ = run_cmd(["git", "remote", "get-url", "origin"])
    if code != 0 or not out:
        return None
    # Remove any embedded userinfo without logging it
    cleaned = re.sub(r"^(https?://)[^/@]+@", r"\1", out)
    match = re.fullmatch(
        r"(?:https?://github\.com/|ssh://git@github\.com/|git@github\.com:)"
        r"([\w.-]+/[\w.-]+?)(?:\.git)?/?",
        cleaned,
        re.ASCII | re.IGNORECASE,
    )
    return match.group(1).lower() if match else None


def detect_runtime_evidence():
    # Distinguish synthetic test runs, Remote Control/SSH, verified remote indicators, and local host.
    def truthy(key):
        return str(os.environ.get(key, "")).strip().lower() in ("1", "true", "yes")

    if truthy("CF_SYNTHETIC_ENV"):
        return "synthetic", "SYNTHETIC_TEST"
    if truthy("ANTIGRAVITY_REMOTE_CONTROL") or truthy("AGY_REMOTE_CONTROL"):
        return "remote_control", "ANTIGRAVITY_REMOTE_CONTROL"
    if truthy("ANTIGRAVITY_SSH_HOST") or (os.environ.get("SSH_CONNECTION") and provider == "antigravity"):
        return "ssh_host", "ANTIGRAVITY_SSH"
    if truthy("ANTIGRAVITY_REMOTE_AGENT") or truthy("AGY_REMOTE_AGENT"):
        return "remote_agents", "ANTIGRAVITY_REMOTE_AGENTS"
    if truthy("CODEX_CLOUD"):
        return "codex_cloud", "CODEX_CLOUD"
    if truthy("CLAUDE_CODE_REMOTE"):
        return "claude_web", "CLAUDE_WEB"
    if provider == "antigravity":
        return "local_or_unconfirmed", "ANTIGRAVITY_LOCAL_OR_UNCONFIRMED"
    return "local_host", f"{provider.upper()}_LOCAL"


def sha256_files(rel_paths):
    digest = hashlib.sha256()
    included = []
    for rel in rel_paths:
        path = repo_root / rel
        if path.is_file():
            digest.update(rel.encode("utf-8"))
            digest.update(b"\0")
            digest.update(path.read_bytes())
            digest.update(b"\0")
            included.append(rel)
    return digest.hexdigest()[:16], included


def check_java():
    if not find_tool("java"):
        return {"ok": False, "version": None, "detail": "java not found"}
    code, out, err = run_cmd(["java", "-version"])
    line = (err or out).splitlines()[0] if (err or out) else ""
    m = re.search(r'version "(\d+)', line) or re.search(r"openjdk (\d+)", line, re.IGNORECASE)
    major = int(m.group(1)) if m else None
    return {"ok": code == 0 and major == 21, "version": line or None, "major": major, "required_major": 21}


def check_node():
    if not find_tool("node"):
        return {"ok": False, "version": None, "detail": "node not found"}
    code, out, _ = run_cmd(["node", "-v"])
    m = re.fullmatch(r"v?(\d+)\.(\d+)\.(\d+)", out)
    if code != 0 or not m:
        return {"ok": False, "version": out or None, "detail": "unparseable version"}
    major, minor, patch = map(int, m.groups())
    ok = (
        major >= 26
        or (major == 24 and minor >= 15)
        or (major == 22 and (minor > 22 or (minor == 22 and patch >= 2)))
    )
    return {
        "ok": ok,
        "version": out,
        "required_engine": "^22.22.2 || ^24.15.0 || >=26.0.0",
    }


def check_gradle_wrapper():
    props = repo_root / "backend/gradle/wrapper/gradle-wrapper.properties"
    gradlew = repo_root / "backend/gradlew"
    if not props.is_file() or not gradlew.is_file():
        return {"ok": False, "detail": "wrapper missing"}
    text = props.read_text(encoding="utf-8", errors="replace")
    has_sha = bool(re.search(r"^distributionSha256Sum=[0-9a-f]{64}$", text, re.MULTILINE))
    has_validate = "validateDistributionUrl=true" in text
    ver_match = re.search(r"gradle-([0-9.]+)-bin\.zip", text)
    return {
        "ok": has_sha and has_validate,
        "version": ver_match.group(1) if ver_match else None,
        "sha256_pinned": has_sha,
        "url_validated": has_validate,
    }


def check_docker():
    if not find_tool("docker"):
        return {
            "available": False,
            "daemon_ready": False,
            "fallback_policy": "backend Testcontainers 건너뜀 -> PR backend-ci에서 PostgreSQL/Kafka/MinIO 검증",
        }
    code, _, _ = run_cmd(["docker", "info", "--format", "{{.ServerVersion}}"], timeout=10)
    return {
        "available": True,
        "daemon_ready": code == 0,
        "fallback_policy": "컨테이너 통합 테스트 가능" if code == 0 else "Docker 데몬 미실행 -> mock 테스트 + backend-ci 검증",
    }


def check_optional_tool(name, fallback):
    found = bool(find_tool(name))
    return {"available": found, "fallback_policy": "로컬 실행 가능" if found else fallback}


def check_skills():
    core = ["orchestrator", "issue", "issue-start", "pr", "cloud-supervisor"]
    if provider == "claude":
        base = repo_root / ".claude/skills"
    else:
        base = repo_root / ".agents/skills"
    present = [s for s in core if (base / s / "SKILL.md").is_file()]
    missing = [s for s in core if s not in present]
    return {"base": str(base.relative_to(repo_root)).replace("\\", "/"), "ok": not missing, "present": present, "missing": missing}


def check_agents():
    if provider == "codex":
        base = repo_root / ".codex/agents"
        files = sorted(p.stem for p in base.glob("*.toml")) if base.is_dir() else []
    elif provider == "claude":
        base = repo_root / ".claude/agents"
        files = sorted(p.stem for p in base.glob("*.md")) if base.is_dir() else []
    else:
        base = repo_root / ".agents/agents"
        files = sorted(p.stem for p in base.glob("*.md")) if base.is_dir() else []
    return {"base": str(base.relative_to(repo_root)).replace("\\", "/"), "count": len(files), "roles": files}


git_ok = bool(find_tool("git"))
_, head_sha, _ = run_cmd(["git", "rev-parse", "--short", "HEAD"]) if git_ok else (1, "", "")
_, porcelain, _ = run_cmd(["git", "status", "--porcelain"]) if git_ok else (1, "", "")
_, branch, _ = run_cmd(["git", "rev-parse", "--abbrev-ref", "HEAD"]) if git_ok else (1, "", "")

required = {
    "git": {"ok": git_ok},
    "python": {"ok": True, "version": sys.version.split()[0]},
    "java": check_java(),
    "node": check_node(),
    "npm": {"ok": bool(find_tool("npm"))},
    "gradle_wrapper": check_gradle_wrapper(),
    "core_skills": check_skills(),
}

if provider == "antigravity":
    env_file = repo_root / ".agents/environment.json"
    env_ok = False
    if env_file.is_file():
        try:
            parsed = json.loads(env_file.read_text(encoding="utf-8"))
            env_ok = isinstance(parsed, dict) and isinstance(parsed.get("install"), str) and bool(parsed["install"].strip())
        except ValueError:
            env_ok = False
    required["antigravity_environment_json"] = {"ok": env_ok}

optional = {
    "gh": check_optional_tool("gh", "GitHub CLI 미설치 -> 원격 PR/이슈 작업은 GitHub 플러그인 또는 수동 처리"),
    "curl": check_optional_tool("curl", "curl 미설치 -> HTTP smoke 검사 생략"),
    "docker": check_docker(),
    "ffmpeg": check_optional_tool("ffmpeg", "FFmpeg 미설치 -> 오프라인 영상 인코딩/검사는 render-ci에서 확인"),
    "ffprobe": check_optional_tool("ffprobe", "ffprobe 미설치 -> 미디어 메타데이터 검사는 render-ci에서 확인"),
}

missing_required = [name for name, item in required.items() if not item.get("ok")]
missing_optional = [
    name
    for name, item in optional.items()
    if not item.get("available", False) or (name == "docker" and not item.get("daemon_ready", False))
]

env_hash, hashed_files = sha256_files([
    ".agents/environment.json",
    "scripts/setup-common.sh",
    "scripts/setup-antigravity.sh",
    "scripts/verify-environment.sh",
])
evidence_source, runtime_type = detect_runtime_evidence()

if missing_required:
    overall = "FAILED_REQUIRED"
elif missing_optional:
    overall = "DEGRADED_OPTIONAL"
else:
    overall = "READY"

report = {
    "schema_version": 1,
    "provider": provider,
    "status": overall,
    "observed_at": datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ"),
    "evidence_source": evidence_source,
    "runtime_type": runtime_type,
    "repository": parse_origin_repo(),
    "branch": branch or None,
    "head": head_sha or None,
    "checkout_clean": porcelain == "" if git_ok else None,
    "environment_version": env_hash,
    "hashed_files": hashed_files,
    "required": required,
    "optional": optional,
    "agents": check_agents(),
    "missing_required": missing_required,
    "missing_optional": missing_optional,
    "secrets_logged": False,
}

if json_mode:
    print(json.dumps(report, ensure_ascii=False, indent=2))
else:
    print(f"provider={provider} status={overall} runtime={runtime_type} evidence={evidence_source}")
    print(f"repo={report['repository']} branch={report['branch']} head={report['head']} clean={report['checkout_clean']} env_ver={env_hash}")
    print(f"missing_required={missing_required or 'none'} missing_optional={missing_optional or 'none'}")

sys.exit(1 if missing_required else 0)
PY
