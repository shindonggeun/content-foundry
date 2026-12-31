#!/usr/bin/env python3
"""Content Foundry Antigravity Remote Agents supervisor sharing the Codex Cloud authority ledger."""

from __future__ import annotations

import argparse
import hashlib
import json
import os
import re
import shlex
import shutil
import sqlite3
import subprocess
import sys
import time
from datetime import datetime, timezone
from pathlib import Path

from antigravity_plugins import classify_plugins
from antigravity_routing import parse_agy_models_output, route_task
from antigravity_usage_policy import (
    AntigravityConcurrencyPolicy,
    apply_staleness,
    effective_concurrency_cap,
    evaluate_dispatch_guard,
    parse_usage_json,
)
from cloud_supervisor_state import (
    NO_CONSOLE_WINDOW,
    Store,
    SupervisorError,
    authorize,
    journal,
    outcome,
    owner,
    recover,
    rows,
    save,
    setting,
    uuid_text,
    workspace,
)
from codex_cloud_supervisor import OCCUPIED, SEOUL, SLOTS, overlap, require, safe_path, verify_branch
from supervisor_provider_contract import build_exchange_record, utc_now_iso


KEY_PROJECT = "agy:project"
KEY_SLOTS = "agy:slots"
KEY_JOBS = "agy:jobs"
KEY_USAGE = "agy:usage"
KEY_PLUGINS = "agy:plugins"
KEY_POLICY = "agy:policy"
KEY_REPORT_DIGEST = "agy:last_report_digest"


def validate_safe_identifier(value: str, *, field: str, allow_spaces: bool = False) -> str:
    cleaned = value.strip()
    pattern = r"[A-Za-z0-9][A-Za-z0-9 ._:/-]{0,127}" if allow_spaces else r"[A-Za-z0-9][A-Za-z0-9._:@/-]{0,127}"
    require(bool(re.fullmatch(pattern, cleaned)), "IDENTIFIER_INVALID",
            f"{field} 값에 허용되지 않는 문자가 포함되어 있습니다.")
    return cleaned

# Verified against official Antigravity docs (remote-agents.md, cli/reference.md, cli/commands/usage.md)
# and installed local `agy 1.6.7`.
CAPABILITY_MATRIX = {
    "cli_version": {
        "status": "SUPPORTED",
        "command": "agy --version",
        "notes": "로컬 CLI 설치 및 버전 조회 가능",
    },
    "models_list": {
        "status": "SUPPORTED",
        "command": "agy models",
        "notes": "계정에서 접근 가능한 실제 모델 ID 목록 조회 가능",
    },
    "usage_json": {
        "status": "SUPPORTED",
        "command": "agy usage --json",
        "notes": "모델 그룹별 5시간·주간 잔여 비율과 초기화 시각을 JSON으로 조회",
    },
    "local_plugins_list": {
        "status": "SUPPORTED",
        "command": "agy plugin list --json",
        "notes": "로컬 설치 플러그인만 표시하며 Remote Agents 상태를 대체하지 않음",
    },
    "local_mcp_list": {
        "status": "SUPPORTED",
        "command": "agy mcp list",
        "notes": "로컬 MCP 서버 목록만 표시하며 Remote Agents에 자동 이월되지 않음",
    },
    "remote_agent_interactive_launch": {
        "status": "PARTIALLY_SUPPORTED",
        "command": 'agy --remote-agent --project="<project>" [--conversation=<id>]',
        "notes": "대화형 TUI 실행만 지원. 프로젝트 미일치 시 기본 프로젝트로 전환되므로 사전 대조 필수",
    },
    "remote_agent_agentview": {
        "status": "PARTIALLY_SUPPORTED",
        "command": "agy agentview --remote-agent",
        "notes": "대화형 원격 대화 목록·대기 상태 관측(v1.6.0+)",
    },
    "remote_agent_headless_print": {
        "status": "UNSUPPORTED",
        "command": "agy --remote-agent --print",
        "notes": "공식 문서 명시 제한: --remote-agent 세션에서는 --print 비대화형 실행 불가",
    },
    "remote_project_discovery_headless": {
        "status": "MANUAL_REQUIRED",
        "command": "/projects (inside agy --remote-agent)",
        "notes": "원격 프로젝트 목록·생성·편집은 대화형 /projects 또는 App/Web UI 사용",
    },
    "remote_plugin_oauth_connect": {
        "status": "MANUAL_REQUIRED",
        "command": "/plugin / /plugin list (inside agy --remote-agent)",
        "notes": "GitHub 등 OAuth Marketplace 플러그인은 계정에서 직접 승인 필요",
    },
    "remote_session_rename": {
        "status": "MANUAL_REQUIRED",
        "command": "논리 이름 장부 관리(Content Foundry AGY S<n> - YYYYMMDD)",
        "notes": "비대화형 이름 변경 CLI 없음. 내부 슬롯 장부에서 논리 제목 관리",
    },
    "remote_turn_submit_headless": {
        "status": "MANUAL_REQUIRED",
        "command": 'agy --remote-agent --project="<project>" --conversation=<id>',
        "notes": "원격 턴 비대화형 제출 불가. 감독이 준비한 배정 프롬프트·명령으로 대화형 제출 후 확인 기록",
    },
}


def agy_session_title(slot: str, now: datetime | None = None) -> str:
    date = datetime.now(SEOUL) if now is None else now.astimezone(SEOUL)
    return f"Content Foundry AGY {slot} - {date:%Y%m%d}"


def current_supervisor_identity(env: dict[str, str] | None = None, explicit: str | None = None) -> tuple[str | None, str | None]:
    if explicit:
        parsed = uuid_text(explicit)
        if parsed:
            return parsed, "explicit"
        raise SupervisorError("IDENTITY_INVALID", "감독 세션 식별자는 UUID 형식이어야 합니다.")
    env = os.environ if env is None else env
    for key in ("AGY_SUPERVISOR_SESSION_ID", "ANTIGRAVITY_SESSION_ID", "CODEX_THREAD_ID"):
        parsed = uuid_text(env.get(key))
        if parsed:
            return parsed, key
    return None, None


class AgyCli:
    """Thin wrapper around official `agy` CLI read-only commands."""

    def __init__(self, cwd: Path, executable: str | None = None):
        self.cwd = cwd
        self.executable = executable or shutil.which("agy")

    def _run(self, *args: str, timeout: int = 30) -> tuple[int, str, str]:
        if not self.executable:
            return 127, "", "AGY_NOT_FOUND"
        try:
            proc = subprocess.run(
                [self.executable, *args],
                cwd=str(self.cwd),
                capture_output=True,
                text=True,
                encoding="utf-8",
                errors="replace",
                timeout=timeout,
                check=False,
                creationflags=NO_CONSOLE_WINDOW,
            )
            return proc.returncode, (proc.stdout or "").strip(), (proc.stderr or "").strip()
        except (OSError, subprocess.SubprocessError) as exc:
            return 127, "", type(exc).__name__

    def probe_capabilities(self) -> dict:
        if not self.executable:
            return {
                "installed": False,
                "executable": None,
                "version": None,
                "remote_agent_flag_supported": False,
                "headless_remote_print_supported": False,
                "models": {},
                "capabilities": CAPABILITY_MATRIX,
            }
        v_code, v_out, _ = self._run("--version", timeout=15)
        h_code, h_out, h_err = self._run("--help", timeout=15)
        help_text = h_out + "\n" + h_err
        m_code, m_out, _ = self._run("models", timeout=25)
        models = parse_agy_models_output(m_out) if m_code == 0 else {}
        return {
            "installed": v_code == 0,
            "executable": self.executable,
            "version": v_out if v_code == 0 else None,
            "remote_agent_flag_supported": "--remote-agent" in help_text,
            "headless_remote_print_supported": False,  # Official Remote Agents limitation
            "models_count": len(models),
            "models": models,
            "capabilities": CAPABILITY_MATRIX,
        }

    def fetch_usage_raw(self) -> str | None:
        code, out, _ = self._run("usage", "--json", timeout=25)
        return out if code == 0 and out else None

    def fetch_local_plugins_json(self) -> str | None:
        code, out, _ = self._run("plugin", "list", "--json", timeout=20)
        return out if code == 0 and out else None

    def fetch_local_mcp_text(self) -> str | None:
        code, out, _ = self._run("mcp", "list", timeout=20)
        return out if code == 0 and out else None


class AntigravitySupervisor:
    """Antigravity Remote Agents supervisor sharing the Codex Cloud SQLite ledger and OS authority lock."""

    def __init__(self, store: Store, repo: str, cwd: Path, thread: str | None, cli: AgyCli | None = None):
        self.store = store
        self.repo = repo.lower()
        self.cwd = cwd
        self.thread = thread
        self.cli = cli or AgyCli(cwd)

    def _load_policy(self, db) -> AntigravityConcurrencyPolicy:
        raw = setting(db, KEY_POLICY) or {}
        valid = {k: v for k, v in raw.items() if k in AntigravityConcurrencyPolicy.__dataclass_fields__}
        return AntigravityConcurrencyPolicy(**valid)

    def _load_slots(self, db) -> dict[str, dict]:
        return dict(setting(db, KEY_SLOTS) or {})

    def _save_slots(self, db, slots: dict[str, dict]):
        save(db, KEY_SLOTS, slots)

    def _load_agy_jobs(self, db) -> dict[str, dict]:
        return dict(setting(db, KEY_JOBS) or {})

    def _save_agy_jobs(self, db, jobs: dict[str, dict]):
        save(db, KEY_JOBS, jobs)

    def _assert_not_concurrent_codex_scheduler(self, db, *, scheduled: bool):
        if not scheduled:
            return
        runner = setting(db, "runner")
        if runner and time.time() - runner.get("heartbeat", 0) < 35:
            raise SupervisorError(
                "CONCURRENT_PROVIDER_SCHEDULE_BLOCKED",
                "Codex 예약 스케줄러가 실행 중입니다. 공급자 간 동시 자동 예약 실행은 중지 후 전환하세요.",
            )

    def register_project(
        self,
        *,
        project_id: str,
        project_name: str,
        repository: str,
        is_default_fallback: bool = False,
        evidence: str,
    ) -> dict:
        require(not is_default_fallback and not project_name.strip().lower().startswith("cli project ("),
                "DEFAULT_PROJECT_FALLBACK",
                "기본 원격 프로젝트(CLI Project)로 전환된 상태에서는 작업을 배정할 수 없습니다.")
        clean_id = validate_safe_identifier(project_id, field="project_id", allow_spaces=False)
        clean_name = validate_safe_identifier(project_name, field="project_name", allow_spaces=True)
        norm_repo = repository.strip().lower()
        require(norm_repo == self.repo, "PROJECT_MISMATCH",
                f"원격 프로젝트 저장소({norm_repo})가 대상 저장소({self.repo})와 일치하지 않습니다.")
        with self.store.writer(wait=5), self.store.connect() as db:
            registered = authorize(db, self.thread)
            recover(db)
            record = {
                "project_id": clean_id,
                "project_name": clean_name,
                "repository": norm_repo,
                "is_default_fallback": False,
                "verified": True,
                "evidence": evidence,
                "observed_at": utc_now_iso(),
                "supervisor_generation": registered["generation"],
            }
            save(db, KEY_PROJECT, record)
            return record

    def refresh_usage(self, raw_json: str | dict | None = None, *, now: float | None = None) -> dict:
        raw = self.cli.fetch_usage_raw() if raw_json is None else raw_json
        with self.store.writer(wait=5), self.store.connect() as db:
            authorize(db, self.thread)
            policy = self._load_policy(db)
            prev = setting(db, KEY_USAGE)
            parsed = parse_usage_json(raw, now=now, policy=policy, previous_observation=prev)
            save(db, KEY_USAGE, parsed)
            return parsed

    def refresh_plugins(
        self,
        *,
        local_plugins_json: str | list | None = None,
        local_mcp_text: str | None = None,
        remote_evidence: dict[str, dict] | None = None,
    ) -> dict:
        lp = self.cli.fetch_local_plugins_json() if local_plugins_json is None else local_plugins_json
        lm = self.cli.fetch_local_mcp_text() if local_mcp_text is None else local_mcp_text
        classified = classify_plugins(
            local_plugins_json=lp,
            local_mcp_text=lm,
            remote_evidence=remote_evidence,
        )
        with self.store.writer(wait=5), self.store.connect() as db:
            authorize(db, self.thread)
            save(db, KEY_PLUGINS, classified)
            return classified

    def register_slot(
        self,
        slot: str,
        *,
        session_id: str,
        runtime_type: str,
        project_id: str,
        requested_model: str = "gemini-helium-medium",
        requested_effort: str = "medium",
        evidence: str,
        now: datetime | None = None,
    ) -> dict:
        require(slot in SLOTS, "SLOT_INVALID", "S1~S10 슬롯을 지정하세요.")
        session_id = validate_safe_identifier(session_id, field="session_id", allow_spaces=False)
        project_id = validate_safe_identifier(project_id, field="project_id", allow_spaces=False)
        require(runtime_type == "ANTIGRAVITY_REMOTE_AGENTS", "RUNTIME_NOT_REMOTE_AGENTS",
                f"Antigravity Remote Agents가 아닌 런타임({runtime_type})은 원격 작업 슬롯으로 등록할 수 없습니다.")
        with self.store.writer(wait=5), self.store.connect() as db:
            registered = authorize(db, self.thread)
            recover(db)
            project = setting(db, KEY_PROJECT)
            require(project and project.get("verified") and project.get("project_id") == project_id,
                    "PROJECT_MISMATCH", "등록·검증된 Content Foundry 원격 프로젝트 ID와 일치해야 합니다.")
            slots = self._load_slots(db)
            existing = slots.get(slot)
            require(not existing or existing.get("status") not in ("WORKING", "PROVISIONING", "INITIALIZING"),
                    "SLOT_OCCUPIED", f"{slot} 슬롯이 작업 중이거나 초기화 중입니다.")
            require(not any(other_slot != slot and item.get("session_id") == session_id
                            for other_slot, item in slots.items()),
                    "SESSION_DUPLICATE", "동일 원격 대화 ID가 이미 다른 슬롯에 등록되어 있습니다.")
            policy = self._load_policy(db)
            require(slot in slots or len(slots) < policy.registered_slots_max,
                    "SLOTS_FULL", f"최대 등록 슬롯({policy.registered_slots_max}개)을 초과했습니다.")

            title = existing["session_title"] if existing and existing.get("session_id") == session_id else agy_session_title(slot, now=now)
            record = {
                "provider": "antigravity",
                "slot_id": slot,
                "session_id": session_id,
                "session_title": title,
                "project_id": project["project_id"],
                "project_name": project["project_name"],
                "repository": project["repository"],
                "runtime_type": runtime_type,
                "requested_model": requested_model,
                "requested_effort": requested_effort,
                "effective_model": None,
                "effective_effort": None,
                "status": "VERIFY_REQUIRED",
                "environment_status": "VERIFY_REQUIRED",
                "environment_version": None,
                "issue_number": None,
                "branch": None,
                "owned_paths": [],
                "evidence": evidence,
                "last_observed_at": utc_now_iso(),
                "supervisor_generation": registered["generation"],
            }
            slots[slot] = record
            self._save_slots(db, slots)
            return record

    def verify_slot(
        self,
        slot: str,
        *,
        repository: str,
        branch: str,
        checkout_clean: bool,
        required_runtimes_ok: bool,
        core_skills_ready: bool,
        environment_version: str,
        effective_model: str | None = None,
        effective_effort: str | None = None,
        evidence: str,
    ) -> dict:
        with self.store.writer(wait=5), self.store.connect() as db:
            registered = authorize(db, self.thread)
            recover(db)
            slots = self._load_slots(db)
            record = slots.get(slot)
            require(record, "SLOT_UNREGISTERED", f"등록되지 않은 슬롯입니다: {slot}")
            require(record.get("status") != "WORKING", "SLOT_OCCUPIED", "작업 중인 슬롯은 완료 후 재검증하세요.")
            require(record.get("runtime_type") == "ANTIGRAVITY_REMOTE_AGENTS", "RUNTIME_NOT_REMOTE_AGENTS",
                    "Remote Agents 런타임만 작업 배정 대상으로 검증할 수 있습니다.")
            require(repository.strip().lower() == self.repo, "REPOSITORY_UNVERIFIED",
                    f"원격 체크아웃 저장소({repository})가 {self.repo}와 다릅니다.")
            require(checkout_clean, "CHECKOUT_DIRTY", "깨끗한 작업 트리에서만 배정할 수 있습니다.")
            require(required_runtimes_ok, "ENVIRONMENT_UNVERIFIED", "필수 개발 런타임 검증을 통과해야 합니다.")
            require(core_skills_ready, "CORE_SKILLS_UNVERIFIED", "필수 프로젝트 스킬 로드를 확인해야 합니다.")

            record.update({
                "status": "READY",
                "environment_status": "VERIFIED",
                "environment_version": environment_version,
                "branch": branch,
                "effective_model": effective_model,
                "effective_effort": effective_effort,
                "verification_evidence": evidence,
                "last_observed_at": utc_now_iso(),
                "supervisor_generation": registered["generation"],
            })
            record.pop("pending_reverify_version", None)
            slots[slot] = record
            self._save_slots(db, slots)
            return record

    def invalidate_environment(self, new_environment_version: str) -> dict:
        """Mark outdated READY slots VERIFY_REQUIRED without forcibly interrupting WORKING slots."""
        with self.store.writer(wait=5), self.store.connect() as db:
            authorize(db, self.thread)
            slots = self._load_slots(db)
            invalidated = []
            preserved_working = []
            for slot_id, rec in slots.items():
                if rec.get("environment_version") == new_environment_version:
                    continue
                if rec.get("status") == "WORKING":
                    rec["pending_reverify_version"] = new_environment_version
                    preserved_working.append(slot_id)
                elif rec.get("status") == "READY":
                    rec["status"] = "VERIFY_REQUIRED"
                    rec["environment_status"] = "VERIFY_REQUIRED"
                    invalidated.append(slot_id)
            self._save_slots(db, slots)
            return {
                "new_environment_version": new_environment_version,
                "invalidated_slots": invalidated,
                "preserved_working_slots": preserved_working,
            }

    def prepare_dispatch(
        self,
        *,
        issue: int,
        branch: str,
        paths: list[str],
        complexity: str = "T1",
        phase: str = "general_impl",
        risk_signals: int = 0,
        slot: str | None = None,
        expected_env_version: str | None = None,
        available_models: dict[str, str] | set[str] | None = None,
        allow_burst: bool = False,
        xhigh_approved: bool = False,
        paid_credits_required: bool = False,
        paid_credits_approved: bool = False,
        attempt_headless: bool = False,
        scheduled: bool = False,
    ) -> dict:
        """Validate all gates, reserve shared ledger ownership, and prepare an interactive Remote Agent dispatch.

        Never executes unsupported `agy --remote-agent --print` and never falls back to a local dev worker.
        """
        if attempt_headless:
            raise SupervisorError(
                "HEADLESS_REMOTE_UNSUPPORTED",
                "Antigravity CLI는 --remote-agent에서 --print 비대화형 실행을 지원하지 않습니다. "
                "로컬 워커로 우회하지 않고 대화형 원격 제출 절차를 사용하세요.",
            )

        verify_branch(issue, branch)
        clean_paths = [safe_path(p) for p in paths]
        require(bool(clean_paths), "PATHS_REQUIRED", "소유 경로를 하나 이상 지정하세요.")

        with self.store.writer(wait=5), self.store.connect() as db:
            registered = authorize(db, self.thread)
            recover(db)
            self._assert_not_concurrent_codex_scheduler(db, scheduled=scheduled)

            project = setting(db, KEY_PROJECT)
            require(project and project.get("verified") and not project.get("is_default_fallback")
                    and project.get("repository") == self.repo,
                    "PROJECT_MISMATCH", "검증된 Content Foundry 원격 프로젝트가 설정되어 있지 않습니다.")

            # Cross-provider conflict check: inspect BOTH Codex `job` table AND AGY `agy:jobs` under authority.lock.
            # Keeping AGY lifecycle rows in `agy:jobs` prevents untouched codex_cloud_supervisor.py watch_prs/retry
            # from desyncing AGY slots or regressing states.
            codex_jobs = rows(db, "SELECT * FROM job")
            agy_jobs = self._load_agy_jobs(db)
            all_jobs = list(codex_jobs) + list(agy_jobs.values())
            active_jobs = [j for j in all_jobs if j["state"] in OCCUPIED]
            for j in all_jobs:
                if j["issue"] == issue and j["state"] != "DONE":
                    raise SupervisorError("ISSUE_ALREADY_ASSIGNED",
                                          f"이슈 #{issue}은 이미 장부에 등록·진행 중입니다(상태={j['state']}).")
                if j["branch"] == branch and j["state"] != "DONE":
                    raise SupervisorError("BRANCH_ALREADY_ASSIGNED",
                                          f"브랜치 {branch}가 이미 장부에 등록되어 있습니다.")
            for j in active_jobs:
                other_paths = json.loads(j["paths"]) if isinstance(j["paths"], str) else list(j["paths"])
                if overlap(clean_paths, other_paths):
                    raise SupervisorError("PATH_CONFLICT",
                                          f"이슈 #{j['issue']}의 소유 경로와 겹칩니다.")

            # Reuse-first verified slot selection
            slots = self._load_slots(db)
            if slot is not None:
                target = slots.get(slot)
                require(target, "SLOT_UNREGISTERED", f"등록되지 않은 슬롯입니다: {slot}")
                require(target.get("status") != "WORKING", "SLOT_OCCUPIED", f"{slot} 슬롯이 이미 작업 중입니다.")
                require(target.get("status") == "READY" and target.get("environment_status") == "VERIFIED",
                        "ENVIRONMENT_UNVERIFIED", f"{slot} 슬롯의 원격 환경 검증이 완료되지 않았습니다.")
                if expected_env_version and target.get("environment_version") != expected_env_version:
                    raise SupervisorError("ENVIRONMENT_OUTDATED", f"{slot} 슬롯의 환경 버전이 최신이 아닙니다.")
                selected = target
            else:
                ready_slots = [
                    slots[s] for s in SLOTS
                    if s in slots
                    and slots[s].get("status") == "READY"
                    and slots[s].get("environment_status") == "VERIFIED"
                    and (not expected_env_version or slots[s].get("environment_version") == expected_env_version)
                ]
                require(bool(ready_slots), "ENVIRONMENT_UNVERIFIED",
                        "검증이 완료된 유휴 Antigravity Remote Agent 슬롯이 없습니다.")
                selected = ready_slots[0]

            # Route model & enforce usage / concurrency policy (re-check staleness at dispatch time!)
            policy = self._load_policy(db)
            usage_state = apply_staleness(setting(db, KEY_USAGE), policy=policy)
            route = route_task(
                complexity,
                phase=phase,
                risk_signals=risk_signals,
                xhigh_approved=xhigh_approved,
                usage_mode=usage_state.get("mode", "UNKNOWN"),
                available_models=available_models,
            )
            require(route.get("allowed"), route.get("reason", "MODEL_UNSUPPORTED"),
                    f"모델 라우팅 불가: {route.get('reason')}")
            requested_model = route["effective_model"] or route["requested_model"]
            requested_effort = route["effective_effort"] or route["requested_effort"]

            guard = evaluate_dispatch_guard(
                usage_state,
                list(slots.values()),
                requested_model=requested_model,
                policy=policy,
                allow_burst=allow_burst,
                xhigh_approved=xhigh_approved,
                paid_credits_required=paid_credits_required,
                paid_credits_approved=paid_credits_approved,
            )
            if not guard["allowed"]:
                raise SupervisorError(guard["code"], guard["message"])

            # Commit IN_FLIGHT effect and SUBMITTING AGY job BEFORE any external dispatch action
            effect_id = journal(db, "agy_dispatch", issue, registered["generation"])
            prior_agy = agy_jobs.get(str(issue))
            if prior_agy and prior_agy.get("state") == "DONE":
                hist = journal(db, "agy_previous_job", issue, registered["generation"])
                outcome(db, hist, "CONFIRMED", json.dumps(prior_agy, ensure_ascii=False))
            agy_jobs[str(issue)] = {
                "provider": "antigravity",
                "issue": issue,
                "branch": branch,
                "paths": clean_paths,
                "state": "SUBMITTING",
                "slot": selected["slot_id"],
                "effect_id": effect_id,
                "evidence": f"AGY {selected['slot_id']} effect {effect_id}",
                "added": time.time(),
            }
            self._save_agy_jobs(db, agy_jobs)

            selected.update({
                "status": "WORKING",
                "issue_number": issue,
                "branch": branch,
                "owned_paths": clean_paths,
                "requested_model": requested_model,
                "requested_effort": requested_effort,
                "last_observed_at": utc_now_iso(),
                "supervisor_generation": registered["generation"],
            })
            slots[selected["slot_id"]] = selected
            self._save_slots(db, slots)

            scope_text = ", ".join(clean_paths)
            prompt = (
                f"배정 키 CF-AGY-{effect_id}. {self.repo} 이슈 #{issue}, 브랜치 {branch}, "
                f"소유 경로 {scope_text}, 기준 main. 동일 키 작업이 이미 진행 중이면 현황만 보고하세요. "
                "키를 확인한 뒤 /issue-start → /orchestrator → 검증 → /pr로 진행하세요. "
                f"권장 모델/추론: {requested_model} ({requested_effort}). "
                "소유 경로 밖 수정 금지, 재귀 Remote Agent 생성 금지, 머지·배포·유료 호출·계정 연결은 별도 승인 대상입니다."
            )
            launch_cmd = (
                f"agy --remote-agent --project={shlex.quote(project['project_name'])} "
                f"--conversation={shlex.quote(selected['session_id'])}"
            )
            outcome(db, effect_id, "IN_FLIGHT", json.dumps({
                "slot": selected["slot_id"],
                "session_id": selected["session_id"],
                "branch": branch,
                "requested_model": requested_model,
                "requested_effort": requested_effort,
            }, ensure_ascii=False))

            return {
                "effect_id": effect_id,
                "slot_id": selected["slot_id"],
                "session_id": selected["session_id"],
                "session_title": selected["session_title"],
                "project_name": project["project_name"],
                "issue": issue,
                "branch": branch,
                "owned_paths": clean_paths,
                "routing": route,
                "usage_guard": guard,
                "delivery_mode": "MANUAL_REQUIRED",
                "interactive_command": launch_cmd,
                "prompt": prompt,
                "next_step": (
                    f"대화형 원격 세션에서 프롬프트 전달 후 "
                    f"`confirm-dispatch {effect_id} --result submitted|uncertain|not-applied --evidence <근거>`로 확정하세요."
                ),
            }

    def confirm_dispatch(self, effect_id: int, *, result: str, evidence: str) -> str:
        """Record observed remote submission outcome; lost/uncertain responses become UNKNOWN (never auto-retried)."""
        require(result in ("submitted", "uncertain", "not-applied"), "RESULT_INVALID",
                "submitted, uncertain, not-applied 중 하나를 지정하세요.")
        with self.store.writer(wait=5), self.store.connect() as db:
            authorize(db, self.thread)
            effect = db.execute("SELECT * FROM effect WHERE id=? AND kind='agy_dispatch'", (effect_id,)).fetchone()
            require(effect and effect["state"] in ("IN_FLIGHT", "UNKNOWN"),
                    "EFFECT_UNVERIFIED", "대기 중이거나 UNKNOWN 상태인 Antigravity 배정 요청만 확정할 수 있습니다.")
            issue = int(effect["target"])
            detail = json.loads(effect["detail"]) if effect["detail"] else {}
            slot_id = detail.get("slot")
            slots = self._load_slots(db)
            agy_jobs = self._load_agy_jobs(db)
            job = agy_jobs.get(str(issue))
            require(job and job.get("state") in ("SUBMITTING", "UNKNOWN") and job.get("effect_id") == effect_id,
                    "EFFECT_UNVERIFIED", "현재 제출 대기 또는 UNKNOWN 상태인 Antigravity 작업만 확정할 수 있습니다.")

            if result == "submitted":
                outcome(db, effect_id, "CONFIRMED", json.dumps({**detail, "evidence": evidence}, ensure_ascii=False))
                job["state"] = "SUBMITTED"
                job["evidence"] = evidence
                agy_jobs[str(issue)] = job
                if slot_id in slots and slots[slot_id].get("issue_number") == issue:
                    slots[slot_id]["status"] = "WORKING"
                    slots[slot_id]["last_observed_at"] = utc_now_iso()
            elif result == "uncertain":
                outcome(db, effect_id, "UNKNOWN", json.dumps({**detail, "evidence": evidence}, ensure_ascii=False))
                job["state"] = "UNKNOWN"
                job["evidence"] = evidence
                agy_jobs[str(issue)] = job
                if slot_id in slots and slots[slot_id].get("issue_number") == issue:
                    slots[slot_id]["status"] = "UNKNOWN"
                    slots[slot_id]["last_observed_at"] = utc_now_iso()
            else:
                outcome(db, effect_id, "NOT_APPLIED", json.dumps({**detail, "evidence": evidence}, ensure_ascii=False))
                agy_jobs.pop(str(issue), None)
                if slot_id in slots and slots[slot_id].get("issue_number") == issue:
                    slots[slot_id]["status"] = "VERIFY_REQUIRED"
                    slots[slot_id]["issue_number"] = None
                    slots[slot_id]["branch"] = None
                    slots[slot_id]["owned_paths"] = []
                    slots[slot_id]["last_observed_at"] = utc_now_iso()
            self._save_agy_jobs(db, agy_jobs)
            self._save_slots(db, slots)
            return result

    def complete_slot(self, slot: str, *, issue: int, result: str, evidence: str) -> dict:
        require(result in ("done", "blocked"), "RESULT_INVALID", "done 또는 blocked를 지정하세요.")
        with self.store.writer(wait=5), self.store.connect() as db:
            authorize(db, self.thread)
            recover(db)
            slots = self._load_slots(db)
            agy_jobs = self._load_agy_jobs(db)
            rec = slots.get(slot)
            require(rec, "SLOT_UNREGISTERED", f"등록되지 않은 슬롯입니다: {slot}")
            require(rec.get("issue_number") == issue, "ISSUE_SLOT_MISMATCH",
                    f"{slot} 슬롯에 배정된 이슈({rec.get('issue_number')})와 지정 이슈(#{issue})가 다릅니다.")
            pending = db.execute(
                "SELECT 1 FROM effect WHERE kind='agy_dispatch' AND target=? AND state IN ('IN_FLIGHT','UNKNOWN')",
                (str(issue),),
            ).fetchone()
            require(not pending, "RECONCILE_REQUIRED", "미확정 배정 요청(IN_FLIGHT/UNKNOWN)을 먼저 확정하세요.")
            job = agy_jobs.get(str(issue))
            require(job and job.get("slot") == slot, "ISSUE_UNTRACKED",
                    f"Antigravity 작업 장부에 {slot}/#{issue} 기록이 없습니다.")
            job["state"] = "DONE" if result == "done" else "BLOCKED"
            job["evidence"] = evidence
            agy_jobs[str(issue)] = job
            rec["status"] = "VERIFY_REQUIRED" if rec.get("pending_reverify_version") or result == "done" else "BLOCKED"
            rec["issue_number"] = None if result == "done" else issue
            rec["branch"] = None if result == "done" else rec.get("branch")
            rec["owned_paths"] = [] if result == "done" else rec.get("owned_paths", [])
            rec["last_observed_at"] = utc_now_iso()
            slots[slot] = rec
            self._save_agy_jobs(db, agy_jobs)
            self._save_slots(db, slots)
            return rec

    def snapshot(self) -> dict:
        with self.store.connect(read_only=True) as db:
            registered = owner(db)
            project = setting(db, KEY_PROJECT)
            slots = setting(db, KEY_SLOTS) or {}
            policy = self._load_policy(db)
            usage = apply_staleness(setting(db, KEY_USAGE), policy=policy)
            plugins = setting(db, KEY_PLUGINS) or {}
            codex_jobs = rows(db, "SELECT * FROM job ORDER BY added")
            agy_jobs = list((setting(db, KEY_JOBS) or {}).values())
            codex_workers = rows(db, "SELECT * FROM worker ORDER BY length(slot),slot")
            effects = rows(db, "SELECT * FROM effect ORDER BY id DESC LIMIT 30")

        exchange = [
            build_exchange_record(
                provider="antigravity",
                project_id=rec.get("project_id"),
                project_name=rec.get("project_name"),
                repository=rec.get("repository", self.repo),
                session_id=rec.get("session_id"),
                slot_id=f"AGY {slot_id}",
                session_title=rec.get("session_title"),
                runtime_type=rec.get("runtime_type", "ANTIGRAVITY_REMOTE_AGENTS"),
                requested_model=rec.get("requested_model"),
                requested_effort=rec.get("requested_effort"),
                effective_model=rec.get("effective_model"),
                effective_effort=rec.get("effective_effort"),
                issue_number=rec.get("issue_number"),
                branch=rec.get("branch"),
                owned_paths=rec.get("owned_paths"),
                status=rec.get("status", "UNKNOWN"),
                environment_status=rec.get("environment_status", "VERIFY_REQUIRED"),
                environment_version=rec.get("environment_version"),
                plugin_status=plugins.get("plugins") or {},
                quota_status={"mode": usage.get("mode"), "min_remaining": usage.get("min_remaining")},
                last_observed_at=rec.get("last_observed_at"),
                supervisor_generation=registered["generation"] if registered else None,
            )
            for slot_id, rec in sorted(slots.items(), key=lambda kv: (len(kv[0]), kv[0]))
        ]
        return {
            "provider": "antigravity",
            "repository": self.repo,
            "owner": registered,
            "project": project,
            "policy": policy.to_dict(),
            "usage": usage,
            "plugins": plugins,
            "slots": slots,
            "codex_workers_count": len(codex_workers),
            "codex_jobs": codex_jobs,
            "jobs": agy_jobs,
            "effects": effects,
            "exchange_records": exchange,
        }

    def format_report(self, *, only_if_changed: bool = False) -> dict:
        def build(snap: dict) -> tuple[str, dict, str]:
            lines = [
                "| 슬롯 | 공급자 | 모델 | 추론 | 환경 | 담당 이슈 | 상태 |",
                "|---|---|---|---|---|---|---|",
            ]
            for slot_id in SLOTS:
                rec = snap["slots"].get(slot_id)
                if not rec:
                    continue
                model = rec.get("effective_model") or rec.get("requested_model") or "-"
                effort = rec.get("effective_effort") or rec.get("requested_effort") or "UNCONFIRMED"
                env_st = rec.get("environment_status", "VERIFY_REQUIRED")
                issue = f"#{rec['issue_number']}" if rec.get("issue_number") else "-"
                status = rec.get("status", "UNKNOWN")
                lines.append(f"| AGY {slot_id} | Antigravity | {model} | {effort} | {env_st} | {issue} | {status} |")

            usage = snap["usage"]
            policy = AntigravityConcurrencyPolicy(
                **{k: v for k, v in (snap.get("policy") or {}).items()
                   if k in AntigravityConcurrencyPolicy.__dataclass_fields__}
            )
            active = sum(1 for r in snap["slots"].values() if r.get("status") in ("WORKING", "UNKNOWN"))
            ready = sum(
                1 for r in snap["slots"].values()
                if r.get("status") == "READY" and r.get("environment_status") == "VERIFIED"
            )
            cap = effective_concurrency_cap(usage, policy)
            project_ok = bool((snap.get("project") or {}).get("verified"))
            summary = {
                "registered_slots": len(snap["slots"]),
                "active_sessions": active,
                "ready_verified_slots": ready,
                "usage_mode": usage.get("mode", "UNKNOWN"),
                "remaining_5h": usage.get("remaining_5h"),
                "remaining_weekly": usage.get("remaining_weekly"),
                "reset_5h": usage.get("reset_5h"),
                "reset_weekly": usage.get("reset_weekly"),
                "previous_observation": usage.get("previous_observation"),
                "can_dispatch_new": project_ok and ready > 0 and active < cap,
                "manual_required": [
                    name for name, item in CAPABILITY_MATRIX.items() if item["status"] == "MANUAL_REQUIRED"
                ],
            }
            markdown = "\n".join(lines)
            digest = hashlib.sha256(
                json.dumps({"markdown": markdown, "summary": summary}, sort_keys=True, ensure_ascii=False).encode("utf-8")
            ).hexdigest()[:16]
            return markdown, summary, digest

        if only_if_changed:
            with self.store.writer(wait=5):
                with self.store.connect() as db:
                    authorize(db, self.thread)
                snap = self.snapshot()
                markdown, summary, digest = build(snap)
                with self.store.connect() as db:
                    prev_digest = setting(db, KEY_REPORT_DIGEST)
                    if prev_digest == digest:
                        return {"changed": False, "digest": digest, "message": "변화 없음"}
                    save(db, KEY_REPORT_DIGEST, digest)
                return {"changed": True, "digest": digest, "markdown": markdown, "summary": summary}

        markdown, summary, digest = build(self.snapshot())
        return {"changed": True, "digest": digest, "markdown": markdown, "summary": summary}


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(description="Content Foundry Antigravity Remote Agents 감독")
    parser.add_argument("--session-id", default=None, help="명시적 감독 세션 UUID")
    sub = parser.add_subparsers(dest="action")
    for name in ("capabilities", "status", "enter", "usage-refresh", "plugins-refresh", "report"):
        p = sub.add_parser(name)
        if name == "report":
            p.add_argument("--only-if-changed", action="store_true")
    proj = sub.add_parser("project")
    proj.add_argument("--id", required=True)
    proj.add_argument("--name", required=True)
    proj.add_argument("--repo", required=True)
    proj.add_argument("--default-fallback", action="store_true")
    proj.add_argument("--evidence", required=True)

    reg = sub.add_parser("register-slot")
    reg.add_argument("slot", choices=SLOTS)
    reg.add_argument("--session-id", dest="remote_session_id", required=True)
    reg.add_argument("--runtime-type", default="ANTIGRAVITY_REMOTE_AGENTS")
    reg.add_argument("--project-id", required=True)
    reg.add_argument("--model", default="gemini-helium-medium")
    reg.add_argument("--effort", default="medium")
    reg.add_argument("--evidence", required=True)

    ver = sub.add_parser("verify-slot")
    ver.add_argument("slot", choices=SLOTS)
    ver.add_argument("--repo", required=True)
    ver.add_argument("--branch", default="main")
    ver.add_argument("--checkout-clean", action="store_true")
    ver.add_argument("--runtimes-ok", action="store_true")
    ver.add_argument("--skills-ok", action="store_true")
    ver.add_argument("--env-version", required=True)
    ver.add_argument("--effective-model", default=None)
    ver.add_argument("--effective-effort", default=None)
    ver.add_argument("--evidence", required=True)

    disp = sub.add_parser("dispatch-prepare")
    disp.add_argument("issue", type=int)
    disp.add_argument("branch")
    disp.add_argument("paths", nargs="+")
    disp.add_argument("--complexity", default="T1")
    disp.add_argument("--phase", default="general_impl")
    disp.add_argument("--risk-signals", type=int, default=0)
    disp.add_argument("--slot", choices=SLOTS, default=None)
    disp.add_argument("--env-version", default=None)
    disp.add_argument("--xhigh-approved", action="store_true")
    disp.add_argument("--paid-credits-required", action="store_true")
    disp.add_argument("--paid-credits-approved", action="store_true")
    disp.add_argument("--allow-burst", action="store_true")
    disp.add_argument("--attempt-headless", action="store_true")
    disp.add_argument("--scheduled", action="store_true")

    conf = sub.add_parser("confirm-dispatch")
    conf.add_argument("effect_id", type=int)
    conf.add_argument("--result", choices=("submitted", "uncertain", "not-applied"), required=True)
    conf.add_argument("--evidence", required=True)

    inv = sub.add_parser("invalidate-env")
    inv.add_argument("--env-version", required=True)

    comp = sub.add_parser("complete-slot")
    comp.add_argument("slot", choices=SLOTS)
    comp.add_argument("--issue", type=int, required=True)
    comp.add_argument("--result", choices=("done", "blocked"), required=True)
    comp.add_argument("--evidence", required=True)
    return parser


def main(argv: list[str] | None = None) -> int:
    parser = build_parser()
    args = parser.parse_args(argv)
    action = args.action or "status"
    try:
        repo, _, root, cwd = workspace()
        store = Store(root)
        identity, identity_source = current_supervisor_identity(explicit=args.session_id)
        sup = AntigravitySupervisor(store, repo, cwd, identity)
        if action == "capabilities":
            out = sup.cli.probe_capabilities()
        elif action == "enter":
            out = {"result": store.enter(identity), "identity_source": identity_source}
        elif action == "status":
            out = sup.snapshot()
        elif action == "usage-refresh":
            out = sup.refresh_usage()
        elif action == "plugins-refresh":
            out = sup.refresh_plugins()
        elif action == "project":
            out = sup.register_project(
                project_id=args.id,
                project_name=args.name,
                repository=args.repo,
                is_default_fallback=args.default_fallback,
                evidence=args.evidence,
            )
        elif action == "register-slot":
            out = sup.register_slot(
                args.slot,
                session_id=args.remote_session_id,
                runtime_type=args.runtime_type,
                project_id=args.project_id,
                requested_model=args.model,
                requested_effort=args.effort,
                evidence=args.evidence,
            )
        elif action == "verify-slot":
            out = sup.verify_slot(
                args.slot,
                repository=args.repo,
                branch=args.branch,
                checkout_clean=args.checkout_clean,
                required_runtimes_ok=args.runtimes_ok,
                core_skills_ready=args.skills_ok,
                environment_version=args.env_version,
                effective_model=args.effective_model,
                effective_effort=args.effective_effort,
                evidence=args.evidence,
            )
        elif action == "dispatch-prepare":
            out = sup.prepare_dispatch(
                issue=args.issue,
                branch=args.branch,
                paths=args.paths,
                complexity=args.complexity,
                phase=args.phase,
                risk_signals=args.risk_signals,
                slot=args.slot,
                expected_env_version=args.env_version,
                xhigh_approved=args.xhigh_approved,
                paid_credits_required=args.paid_credits_required,
                paid_credits_approved=args.paid_credits_approved,
                allow_burst=args.allow_burst,
                attempt_headless=args.attempt_headless,
                scheduled=args.scheduled,
            )
        elif action == "confirm-dispatch":
            out = {"result": sup.confirm_dispatch(args.effect_id, result=args.result, evidence=args.evidence)}
        elif action == "invalidate-env":
            out = sup.invalidate_environment(args.env_version)
        elif action == "complete-slot":
            out = sup.complete_slot(args.slot, issue=args.issue, result=args.result, evidence=args.evidence)
        elif action == "report":
            out = sup.format_report(only_if_changed=args.only_if_changed)
        else:
            parser.print_help()
            return 0
        print(json.dumps(out, ensure_ascii=False, indent=2))
        return 0
    except (SupervisorError, sqlite3.IntegrityError, ValueError) as exc:
        code = getattr(exc, "code", type(exc).__name__)
        print(json.dumps({"error": code, "message": str(exc)}, ensure_ascii=False))
        return 1


if __name__ == "__main__":
    raise SystemExit(main())
