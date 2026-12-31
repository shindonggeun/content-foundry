#!/usr/bin/env python3
"""Content Foundry's explicit Codex Cloud supervisor entrypoint."""

import argparse
import json
import os
import re
import sqlite3
import subprocess
import sys
import time
from datetime import datetime, timedelta, timezone
from pathlib import Path, PurePosixPath

from cloud_supervisor_remote import Remote
from cloud_supervisor_reporting import REPORT_SETTING, report_after_assignment
from cloud_supervisor_state import (Store, SupervisorError, authorize, current_thread, journal, lock,
                                    outcome, owner, recover, rows, save, setting, uuid_text, workspace)


CADENCE = {"pr": 300, "assign": 600}
OCCUPIED = ("SUBMITTING", "SUBMITTED", "RUNNING", "PR_OPEN", "UNKNOWN", "BLOCKED")
WORKER_MODELS = {"gpt-6.3-astra", "gpt-6.2-sol", "gpt-6.1-terra"}
SLOTS = tuple(f"S{number}" for number in range(1, 11))
SEOUL = timezone(timedelta(hours=9), "KST")


def worker_title(slot, now=None):
    date = datetime.now(SEOUL) if now is None else now.astimezone(SEOUL)
    return f"Content Foundry {slot} - {date:%Y%m%d}"


def pending_worker_probe(db, slot, thread=None):
    return db.execute(
        "SELECT 1 FROM effect WHERE kind='worker_probe' AND state IN ('IN_FLIGHT','UNKNOWN','CONFIRMED') "
        "AND json_extract(detail,'$.result') IS NULL AND (target=? OR json_extract(detail,'$.thread')=?)",
        (slot, thread),
    ).fetchone()


def worker_matches_profile(db, worker, profile):
    probe = setting(db, f"worker-probed:{worker['thread']}")
    if probe:
        return probe["profile"] == profile.get("id")
    return (profile.get("plugins") or {}).get("result") == "passed" and (
        worker["environment"], worker["revision"]
    ) == (profile.get("id"), profile.get("revision"))


def store_title(db, thread, title):
    if title:
        save(db, f"title:{thread}", {"expected": title, "verified": False})


def require(condition, code, message):
    if not condition:
        raise SupervisorError(code, message)


def safe_path(value):
    path = PurePosixPath(value)
    if not re.fullmatch(r"[A-Za-z0-9_./-]+", value) or path.is_absolute() or ".." in path.parts:
        raise argparse.ArgumentTypeError("저장소 내부의 상대 경로를 지정하세요.")
    return path.as_posix().casefold()


def overlap(first, second):
    return any(PurePosixPath(a).is_relative_to(b) or PurePosixPath(b).is_relative_to(a)
               for a in first for b in second)


def verify_branch(issue, branch):
    require(issue > 0 and re.fullmatch(r"(?:feat|fix|docs|test|refactor|chore)/(?:be|fe|media|infra|docs)/"
                                      + str(issue) + r"-[a-z0-9]+(?:-[a-z0-9]+)*", branch),
            "BRANCH_INVALID", "이슈 번호와 기여 가이드에 맞는 브랜치를 지정하세요.")


def legacy_snapshot(common, repo):
    path = common.parent.parent / f"{repo.split('/')[-1]}-wt" / ".tmp" / "cloud-supervisor" / "ledger.json"
    if not path.is_file():
        return None
    try:
        data = json.loads(path.read_text(encoding="utf-8-sig"))
        require(isinstance(data, dict) and data.get("repo", "").lower() == repo,
                "LEGACY_UNVERIFIED", "기존 Claude 장부의 저장소가 확인되지 않았습니다.")
        slots = data.get("slots", {})
        return {"slots": len(slots), "recorded_crons": sorted(data.get("crons", {})), "runtime": "UNVERIFIED"}
    except (OSError, ValueError, TypeError, AttributeError, SupervisorError):
        return {"runtime": "UNVERIFIED", "ledger": "UNREADABLE"}


class Supervisor:
    def __init__(self, store, remote, thread):
        self.store = store
        self.remote = remote
        self.thread = thread
        self.ready_slots = None

    def snapshot(self):
        with self.store.connect(read_only=True) as db:
            registered = owner(db)
            workers = rows(db, "SELECT * FROM worker ORDER BY length(slot),slot")
            for worker in workers:
                title = setting(db, f"title:{worker['thread']}")
                if title:
                    worker["title"] = title
            jobs = rows(db, "SELECT * FROM job ORDER BY added")
            enabled = setting(db, "enabled", False)
            reporting = setting(db, REPORT_SETTING) or {}
            runner = setting(db, "runner")
            recent = bool(runner and time.time() - runner["heartbeat"] < 35)
            return {
                "owner": registered, "active_here": bool(registered and self.thread == registered["thread"]
                                                         and registered["phase"] == "active"),
                "environment": setting(db, "environment"), "workers": workers, "jobs": jobs,
                "counts": {"workers": len(workers), "last_observed_idle": sum(w["status"] == "IDLE" for w in workers),
                           "active_jobs": sum(j["state"] in ("SUBMITTED", "RUNNING", "PR_OPEN") for j in jobs),
                           "unknown_jobs": sum(j["state"] in ("SUBMITTING", "UNKNOWN") for j in jobs)},
                "scheduler": {"enabled": enabled, "runner": runner,
                              "observed": ("RECENT_HEARTBEAT" if recent else "UNVERIFIED") if enabled else "DISABLED",
                "cadence_seconds": CADENCE, "pause": setting(db, "pause", []),
                "cloud_observation": setting(db, "cloud_observation"),
                              "last_ticks": setting(db, "ticks", {}),
                              "assignment_reports": bool(registered and reporting.get("thread") == registered["thread"]
                                                         and reporting.get("generation") == registered["generation"]),
                              "last_assignment_report": setting(db, "last_assignment_report"),
                              "last_observation_error": setting(db, "last_observation_error")},
                "policy": {"continuous_delivery": setting(db, "continuous_delivery"),
                           "merge_exclusions": setting(db, "merge_exclusions", []),
                           "merge_approvals": setting(db, "merge_approvals", {}),
                           "operation_approval": setting(db, "operation_approval")},
                "last_handoff": next(iter(rows(db, "SELECT * FROM history WHERE action='takeover' ORDER BY id DESC LIMIT 1")), None),
                "effects": rows(db, "SELECT * FROM effect ORDER BY id DESC LIMIT 50"),
                "base": "main",
            }

    def update(self, args):
        with self.store.writer(), self.store.connect() as db:
            registered = authorize(db, self.thread, prepared=args.action in ("handoff", "resume", "stop"))
            recover(db)
            action = args.action
            if action == "handoff":
                if registered["phase"] == "prepared":
                    return "unchanged"
                db.execute("UPDATE ownership SET phase='prepared' WHERE id=1")
                db.execute("INSERT INTO history(previous,current,generation,action,at) VALUES (?,?,?,?,?)",
                           (self.thread, self.thread, registered["generation"], "prepared", time.time()))
                save(db, "enabled", False)
            elif action == "resume":
                if args.continuous is not None:
                    policy = setting(db, "continuous_delivery")
                    require(bool(policy) == args.continuous or not setting(db, "runner"),
                            "BUSY", "예약 모드를 바꾸려면 stop 후 기존 실행 종료를 확인하세요.")
                    if args.continuous and not policy:
                        since = datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")
                        save(db, "cleanup_start", time.time())
                        save(db, "continuous_delivery", {"since": since, "repository": self.remote.repo,
                                                         "merge": "rebase", "all_checks": True,
                                                         "issue_cleanup": True, "refill": True})
                    elif not args.continuous:
                        save(db, "continuous_delivery", None)
                db.execute("UPDATE ownership SET phase='active' WHERE id=1")
                save(db, "operation_approval", {"evidence": args.evidence, "at": time.time()})
                save(db, "enabled", True)
                save(db, "pause", [])
            elif action == "stop":
                save(db, "enabled", False)
            elif action == "pause":
                save(db, "pause", sorted(set(setting(db, "pause", [])) | set(args.roles)))
            elif action == "assignment-report":
                configured = setting(db, REPORT_SETTING) or {}
                if args.mode == "off":
                    save(db, REPORT_SETTING, None)
                elif (configured.get("thread"), configured.get("generation")) != (self.thread, registered["generation"]):
                    latest = db.execute("SELECT COALESCE(MAX(id), 0) FROM effect WHERE kind='dispatch'").fetchone()[0]
                    save(db, REPORT_SETTING, {"thread": self.thread, "generation": registered["generation"],
                                              "after": latest})
            elif action == "assignment-summary":
                job = db.execute("SELECT branch FROM job WHERE issue=?", (args.issue,)).fetchone()
                require(job, "ISSUE_UNTRACKED", "배정 장부에 등록된 이슈를 지정하세요.")
                try:
                    summary = args.file.read_text(encoding="utf-8-sig").strip()
                except UnicodeDecodeError as error:
                    raise SupervisorError("ASSIGNMENT_SUMMARY_ENCODING", "작업명 파일을 UTF-8로 저장하세요.") from error
                save(db, "summary:" + job["branch"], summary)
            elif action == "environment":
                before = setting(db, "environment", {})
                revision = args.revision if args.revision is not None or before.get("id") != args.id else before["revision"]
                change = {"id": args.id, "name": args.name, "revision": revision,
                          "model": args.model, "effort": args.effort, "evidence": args.evidence}
                if all(before.get(key) == change[key] for key in ("id", "revision", "model", "effort")):
                    change["plugins"] = before.get("plugins")
                save(db, "environment", change)
            elif action == "plugins-verify":
                profile = self.environment(db)
                profile["plugins"] = {"result": args.result, "evidence": args.evidence, "at": time.time()}
                save(db, "environment", profile)
            elif action == "verify-title":
                registered_worker, title = self.pending_title(db, args.slot)
                require(args.thread == registered_worker and args.title == title["expected"],
                        "TITLE_MISMATCH", "장부의 Cloud UUID와 지정된 작업자 제목을 대조하세요.")
                save(db, f"title:{registered_worker}", {**title, "verified": True, "evidence": args.evidence})
            elif action in ("attach", "replace-idle"):
                require(not pending_worker_probe(db, args.slot, args.thread), "WORKER_PROBE_PENDING",
                        "작업자의 환경 확인을 먼저 수집하세요.")
                profile = self.environment(db)
                require(args.id == profile["id"] and args.revision == profile["revision"],
                        "ENVIRONMENT_MISMATCH", "슬롯의 확인된 환경과 승인 환경이 다릅니다.")
                title = setting(db, f"title:{args.thread}")
                require(not title or title["verified"], "TITLE_UNVERIFIED", "신규 작업자의 Cloud 제목을 확인하세요.")
                existing = db.execute("SELECT * FROM worker WHERE slot=?", (args.slot,)).fetchone()
                if action == "replace-idle":
                    require(existing and existing["status"] == "IDLE" and existing["thread"] != args.thread,
                            "SLOT_OCCUPIED", "유휴 상태가 확인된 기존 작업자만 교체할 수 있습니다.")
                    db.execute("INSERT INTO effect(kind,target,generation,state,detail,at) VALUES (?,?,?,?,?,?)",
                               (action, args.slot, registered["generation"], "CONFIRMED",
                                json.dumps(dict(existing), ensure_ascii=False), time.time()))
                else:
                    require(not existing or (existing["thread"] == args.thread and existing["status"] == "VERIFY_REQUIRED"),
                            "SLOT_OCCUPIED", "기존 슬롯은 유지됩니다. 유휴 교체에는 replace-idle을 사용하세요.")
                require(not db.execute("SELECT 1 FROM effect WHERE kind='provision' AND target=? AND state='UNKNOWN'",
                                       (args.slot,)).fetchone(), "RECONCILE_REQUIRED", "신규 세션 요청을 먼저 대조하세요.")
                db.execute("INSERT INTO worker VALUES (?,?,?,?,?,'IDLE',?) ON CONFLICT(slot) DO UPDATE "
                           "SET thread=excluded.thread,role=excluded.role,environment=excluded.environment,"
                           "revision=excluded.revision,status='IDLE',evidence=excluded.evidence",
                           (args.slot, args.thread, args.role, args.id, args.revision, args.evidence))
                db.execute("DELETE FROM settings WHERE key=?", (f"worker-probed:{args.thread}",))
            elif action == "enqueue":
                verify_branch(args.issue, args.branch)
                db.execute("INSERT INTO job(issue,branch,paths,state,added) VALUES (?,?,?,'QUEUED',?)",
                           (args.issue, args.branch, json.dumps(args.paths), time.time()))
            elif action == "scope":
                changed = db.execute("UPDATE job SET paths=? WHERE issue=? AND state='QUEUED' AND slot IS NULL",
                                     (json.dumps(args.paths), args.issue)).rowcount
                require(changed, "JOB_SCOPE_LOCKED", "아직 배정되지 않은 대기 작업만 범위를 조정할 수 있습니다.")
            elif action == "retry":
                verify_branch(args.issue, args.branch)
                old = db.execute("SELECT * FROM job WHERE issue=? AND state='BLOCKED'", (args.issue,)).fetchone()
                require(old, "RECONCILE_REQUIRED", "종료가 확인된 BLOCKED 작업만 재등록할 수 있습니다.")
                unknown = db.execute("SELECT 1 FROM effect WHERE state='UNKNOWN' AND "
                                     "((kind='dispatch' AND target=?) OR (kind='merge' AND target=?))",
                                     (str(args.issue), str(old["pr"]))).fetchone()
                require(not unknown, "RECONCILE_REQUIRED", "이전 배정 또는 머지 요청을 먼저 대조하세요.")
                saved = {"prior": dict(old), "evidence": args.evidence}
                db.execute("INSERT INTO effect(kind,target,generation,state,detail,at) VALUES (?,?,?,?,?,?)",
                           ("retry", str(args.issue), registered["generation"], "CONFIRMED",
                            json.dumps(saved, ensure_ascii=False), time.time()))
                db.execute("UPDATE worker SET status='VERIFY_REQUIRED' WHERE slot=?", (old["slot"],))
                db.execute("UPDATE job SET branch=?,state='QUEUED',slot=NULL,pr=NULL,observation=NULL,evidence=?,added=? "
                           "WHERE issue=?", (args.branch, args.evidence, time.time(), args.issue))
                approvals = setting(db, "merge_approvals", {})
                approvals.pop(str(args.issue), None)
                save(db, "merge_approvals", approvals)
            elif action in ("merge-approve", "merge-revoke"):
                require(db.execute("SELECT 1 FROM job WHERE issue=?", (args.issue,)).fetchone(),
                        "ISSUE_UNTRACKED", "대기열에 등록된 이슈만 머지를 승인할 수 있습니다.")
                approvals = setting(db, "merge_approvals", {})
                if action == "merge-approve":
                    approvals[str(args.issue)] = {"evidence": args.evidence, "at": time.time()}
                else:
                    approvals.pop(str(args.issue), None)
                save(db, "merge_approvals", approvals)
                exclusions = set(setting(db, "merge_exclusions", []))
                if action == "merge-revoke":
                    exclusions.add(args.issue)
                else:
                    exclusions.discard(args.issue)
                save(db, "merge_exclusions", sorted(exclusions))
            elif action == "reconcile":
                self.reconcile(db, args)
        return action

    @staticmethod
    def environment(db):
        profile = setting(db, "environment")
        require(profile, "ENVIRONMENT_UNSET", "확인한 Cloud Environment ID와 리비전을 등록하세요.")
        return profile

    @staticmethod
    def pending_title(db, slot):
        worker = db.execute("SELECT thread FROM worker WHERE slot=?", (slot,)).fetchone()
        title = setting(db, f"title:{worker['thread']}") if worker else None
        require(title, "TITLE_UNTRACKED", "생성 시 제목을 기록한 Codex Cloud 슬롯을 선택하세요.")
        return worker["thread"], title

    def rename_session(self, slot):
        require(sys.stdin.isatty() and sys.stdout.isatty(), "TERMINAL_REQUIRED", "TTY에서 Cloud 제목 설정을 실행하세요.")
        with self.store.writer():
            with self.store.connect() as db:
                authorize(db, self.thread)
                thread, title = self.pending_title(db, slot)
            if not title["verified"]:
                self.remote.open_for_rename(thread, title["expected"])

    @staticmethod
    def reconcile(db, args):
        effect = db.execute("SELECT * FROM effect WHERE id=? AND state='UNKNOWN'", (args.effect,)).fetchone()
        require(effect, "EFFECT_UNVERIFIED", "UNKNOWN 상태의 외부 요청만 대조할 수 있습니다.")
        require(effect["kind"] != "worker_probe" or args.result == "not-applied", "WORKER_PROBE_PENDING",
                "환경 확인 결과는 collect-worker에서 수집하세요.")
        if effect["kind"] == "dispatch":
            state = "RUNNING" if args.result == "applied" else "QUEUED"
            if state == "QUEUED":
                db.execute("UPDATE worker SET status='VERIFY_REQUIRED' WHERE slot="
                           "(SELECT slot FROM job WHERE issue=? AND state='UNKNOWN')", (effect["target"],))
            db.execute("UPDATE job SET state=?,evidence=?,slot=CASE WHEN ?='QUEUED' THEN NULL ELSE slot END "
                       "WHERE issue=? AND state='UNKNOWN'", (state, args.evidence, state, effect["target"]))
        if effect["kind"] == "provision" and args.result == "applied":
            require(args.thread, "WORKER_UNVERIFIED", "Cloud에서 확인된 작업자 ID가 필요합니다.")
            profile = json.loads(effect["detail"])
            db.execute("INSERT INTO worker VALUES (?,?,?,?,?,'VERIFY_REQUIRED',?)",
                       (effect["target"], args.thread, "worker", profile["id"], profile["revision"] or "", args.evidence))
            store_title(db, args.thread, profile.get("session_title"))
        outcome(db, args.effect, "CONFIRMED" if args.result == "applied" else "NOT_APPLIED", args.evidence)

    def probe_worker(self, slot, thread):
        with self.store.writer():
            with self.store.connect() as db:
                registered = authorize(db, self.thread)
                recover(db)
                profile = self.environment(db)
                require(not pending_worker_probe(db, slot, thread), "WORKER_PROBE_PENDING",
                        "같은 슬롯 또는 세션에 보낸 환경 확인을 먼저 수집하세요.")
                self.require_probe_target(db, slot, thread)
                effect = journal(db, "worker_probe", slot, registered["generation"])
                detail = {"thread": thread, "profile": profile["id"]}
                outcome(db, effect, "IN_FLIGHT", json.dumps(detail))
            prompt = (
                f"Content Foundry {slot} 읽기 전용 작업자 확인입니다(확인 키 {effect}). "
                "이전 작업의 진행이나 수정 요청은 무시하고 현재 환경 정보만 확인하세요. "
                "cloud_environment.environment_status를 호출할 수 있으면 실행 중인 환경 ID와 현재 적용 설정 버전을 찾으세요. "
                "현재 체크아웃에서 git remote get-url origin과 git status --porcelain을 읽고, "
                "origin을 자격 증명과 URL 없이 GitHub의 owner/repo 형식으로만 보고하세요. "
                ".agents/skills/issue-start, orchestrator, pr의 SKILL.md를 읽을 수 있는지 확인하세요. "
                "현재 채팅에서 사용하거나 명령으로 실행할 수 있는 플러그인 이름을 확인할 수 있으면 기록하세요. "
                "작업, 설정, 연결, 파일을 변경하거나 브랜치 생성, 푸시, 배포를 하지 마세요. "
                '최종 응답은 JSON 객체 하나로만 제출하세요. {"repository": string 또는 null, '
                '"environment_id": string 또는 null, "applied_config_version": string 또는 null, '
                '"observations_current": boolean 또는 null, "checkout_clean": boolean 또는 null, '
                '"workflow_skills_ready": boolean 또는 null, "available_plugins": string 배열}. '
                "확인하지 못한 값은 null 또는 빈 배열로 두세요."
            )
            received = self.remote.cloud_turn(effect, prompt, thread=thread)
            with self.store.connect() as db:
                outcome(db, effect, "CONFIRMED" if received == thread else "UNKNOWN", json.dumps(detail))
            return "probe_submitted" if received == thread else "UNKNOWN"

    @staticmethod
    def require_probe_target(db, slot, thread):
        known = db.execute("SELECT slot, thread, status FROM worker WHERE slot=? OR thread=?", (slot, thread)).fetchall()
        require(not known or (len(known) == 1 and tuple(known[0]) == (slot, thread, "VERIFY_REQUIRED")),
                "SLOT_OCCUPIED", "작업 중이거나 이미 확인한 슬롯은 유지됩니다.")
        require(not any(job["state"] in OCCUPIED for job in db.execute("SELECT state FROM job WHERE slot=?", (slot,))),
                "SLOT_OCCUPIED", "배정이 남은 슬롯의 확인은 완료 또는 복구 뒤에만 실행할 수 있습니다.")
        require(not db.execute("SELECT 1 FROM effect WHERE kind='provision' AND target=? AND state='UNKNOWN'",
                               (slot,)).fetchone(), "RECONCILE_REQUIRED", "신규 작업자 요청을 먼저 대조하세요.")
        title = setting(db, f"title:{thread}")
        require(not title or title["verified"], "TITLE_UNVERIFIED", "신규 작업자의 Cloud 제목을 먼저 확인하세요.")

    def collect_worker(self, slot):
        with self.store.writer(), self.store.connect() as db:
            authorize(db, self.thread)
            recover(db)
            effect = db.execute("SELECT id,state,detail FROM effect WHERE kind='worker_probe' AND target=? "
                                "ORDER BY id DESC LIMIT 1", (slot,)).fetchone()
            require(effect and effect["state"] != "NOT_APPLIED", "WORKER_PROBE_MISSING", "먼저 작업자 확인을 보내세요.")
            detail = json.loads(effect["detail"])
            if "result" in detail:
                return detail["result"]
            report = self.remote.worker_probe_report(effect["id"], detail["thread"])
            if report is None:
                return "probe_pending"
            profile = self.environment(db)
            if detail["profile"] != profile["id"]:
                result = "profile_changed"
            elif not report or report.get("repository") != self.remote.repo:
                result = "repository_unverified"
            elif report.get("checkout_clean") is not True:
                result = "checkout_unverified"
            elif report.get("workflow_skills_ready") is not True:
                result = "workflow_skills_unverified"
            else:
                self.require_probe_target(db, slot, detail["thread"])
                runtime = report.get("environment_id")
                revision = report.get("applied_config_version")
                if isinstance(runtime, str) and re.fullmatch(r"[a-f0-9]{32}", runtime):
                    detail["observed_environment"] = runtime
                if report.get("observations_current") is not False and isinstance(revision, str) and (
                    re.fullmatch(r"cecfgver_[a-f0-9]{32}", revision)
                ):
                    detail["observed_version"] = revision
                plugins = report.get("available_plugins")
                if isinstance(plugins, list):
                    detail["available_plugins"] = [name for name in plugins if name in (
                        "Context7", "Context Mode", "TokenEconomizer"
                    )]
                db.execute("INSERT INTO worker VALUES (?,?,?,?,?,'IDLE',?) ON CONFLICT(slot) DO UPDATE "
                           "SET environment=excluded.environment,revision=excluded.revision,status='IDLE',evidence=excluded.evidence",
                           (slot, detail["thread"], "worker", detail.get("observed_environment", ""),
                            detail.get("observed_version", ""), f"Cloud 저장소·작업 스킬 확인 {effect['id']}"))
                save(db, f"worker-probed:{detail['thread']}", {"profile": profile["id"], "effect": effect["id"]})
                result = "attached"
            detail["result"] = result
            outcome(db, effect["id"], "CONFIRMED", json.dumps(detail, ensure_ascii=False))
            return result

    def provision(self, slot):
        with self.store.writer():
            with self.store.connect() as db:
                registered = authorize(db, self.thread)
                recover(db)
                profile = self.environment(db)
                require(not db.execute("SELECT 1 FROM worker WHERE slot=?", (slot,)).fetchone(),
                        "SLOT_OCCUPIED", "연결된 작업자가 있는 슬롯은 유지됩니다.")
                require(not pending_worker_probe(db, slot), "WORKER_PROBE_PENDING", "기존 작업자 확인을 먼저 수집하세요.")
                effect = journal(db, "provision", slot, registered["generation"])
                title = worker_title(slot)
                detail = json.dumps({**profile, "session_title": title}, ensure_ascii=False)
                outcome(db, effect, "IN_FLIGHT", detail)
            prompt = (f"{title}\n\n{self.remote.repo}의 Codex Cloud 작업자 {slot}입니다. 기준 브랜치는 main입니다. "
                      f"운영 확인 키는 {effect}입니다. 설정된 환경·저장소·모델과 스킬 접근을 확인해 보고하세요. "
                      "작업 배정 전 코드 변경·PR 생성·외부 서비스를 실행하지 마세요.")
            thread = self.remote.cloud_turn(effect, prompt, profile=profile)
            with self.store.connect() as db:
                if not thread:
                    outcome(db, effect, "UNKNOWN", detail)
                    return "UNKNOWN"
                db.execute("INSERT INTO worker VALUES (?,?,?,?,?,'VERIFY_REQUIRED',?)",
                           (slot, thread, "worker", profile["id"], profile["revision"] or "", f"Cloud turn {effect}"))
                store_title(db, thread, title)
                outcome(db, effect, "CONFIRMED", thread)
                return "title_verification_required"

    def dispatch(self, generation):
        with self.store.connect() as db:
            profile = setting(db, "environment", {})
            if not profile:
                return "environment_verification_required"
            candidates = rows(db, "SELECT * FROM worker WHERE status='IDLE' ORDER BY length(slot),slot")
            jobs = rows(db, "SELECT * FROM job ORDER BY added,issue")
            active = [job for job in jobs if job["state"] in OCCUPIED]
            worker = next((item for item in candidates if worker_matches_profile(db, item, profile)
                           and (self.ready_slots is None or item["slot"] in self.ready_slots)
                           and all(job["slot"] != item["slot"] for job in active)), None)
            if candidates and not worker and (profile.get("plugins") or {}).get("result") != "passed":
                return "environment_verification_required"
            job = next((item for item in jobs if item["state"] == "QUEUED" and not any(
                overlap(json.loads(item["paths"]), json.loads(other["paths"])) for other in active)), None)
        if not worker or not job:
            return "no_eligible_assignment"
        self.remote.validate_dispatch(job)
        with self.store.connect() as db:
            effect = journal(db, "dispatch", job["issue"], generation)
            db.execute("UPDATE job SET state='SUBMITTING',slot=? WHERE issue=?", (worker["slot"], job["issue"]))
            db.execute("UPDATE worker SET status='BUSY' WHERE slot=?", (worker["slot"],))
        scope = ", ".join(json.loads(job["paths"]))
        prompt = (f"배정 키 CF-{effect}. {self.remote.repo} 이슈 #{job['issue']}, 브랜치 {job['branch']}, "
                  f"소유 경로 {scope}, 기준 main. 동일 키 작업이 이미 진행 중이면 현황만 보고하세요. "
                  "키를 확인한 뒤 $issue-start → $orchestrator → 검증 → $pr로 진행하세요. "
                  "저장소 읽기와 이슈 전용 작업 영역의 소유 경로에서 파일 생성·쓰기·수정·삭제, 검증, 커밋, "
                  "지정 브랜치 push와 main 대상 PR 생성을 승인합니다. 필요하면 정상 권한 요청 절차를 사용하세요. "
                  "최신 origin/main에서 시작하고 다른 작업자의 변경을 보존하세요. "
                  "머지, 공유 인프라·배포, 계정 연결, 유료 호출, 실제 업로드·공개는 별도 승인 대상입니다. "
                  "PR은 이슈를 연결하고 실제 검증 결과를 한국어로 기록하세요. 배정 키와 세션 ID는 공개하지 마세요.")
        if not overlap(json.loads(job["paths"]), ["docs/project-log.md"]):
            prompt += " 공통 작업 기록은 감독이 합칩니다. 실행한 검증과 결과를 PR 본문에 남겨 주세요."
        with self.store.connect(read_only=True) as db:
            task = setting(db, "scope:" + job["branch"])
        if task:
            prompt += f" 이번 구현 범위: {task} 부분 완료는 Refs를 사용하세요. 경로의 대소문자는 저장소 기준입니다."
        received = self.remote.cloud_turn(effect, prompt, thread=worker["thread"])
        with self.store.connect() as db:
            state = "SUBMITTED" if received == worker["thread"] else "UNKNOWN"
            db.execute("UPDATE job SET state=? WHERE issue=?", (state, job["issue"]))
            outcome(db, effect, "CONFIRMED" if state == "SUBMITTED" else "UNKNOWN", received)
        return state

    def watch_prs(self, generation, automatic_merge):
        with self.store.connect() as db:
            approvals = setting(db, "merge_approvals", {})
            jobs = rows(db, "SELECT * FROM job WHERE state IN ('SUBMITTED','RUNNING','PR_OPEN','UNKNOWN','BLOCKED')")
        for job in jobs:
            try:
                pr = self.remote.observe_pr(job)
                if not pr:
                    self.observe_job_without_pr(job)
            except (SupervisorError, OSError, subprocess.SubprocessError, ValueError) as error:
                with self.store.connect() as db:
                    save(db, "last_observation_error", {"issue": job["issue"], "at": time.time(),
                                                        "error": getattr(error, "code", type(error).__name__)})
                continue
            if not pr:
                continue
            state = {"MERGED": "DONE", "OPEN": "PR_OPEN", "CLOSED": "BLOCKED"}[pr["state"]]
            with self.store.connect() as db:
                db.execute("UPDATE job SET state=?,pr=?,observation=? WHERE issue=?",
                           (state, pr["number"], json.dumps(pr), job["issue"]))
                db.execute("UPDATE effect SET state='CONFIRMED',detail=? WHERE kind='dispatch' AND target=? AND state='UNKNOWN'",
                           (f"PR #{pr['number']}", str(job["issue"])))
                if state == "DONE":
                    db.execute("UPDATE effect SET state='CONFIRMED',detail=? WHERE kind='merge' AND target=? AND state='UNKNOWN'",
                               ("GitHub MERGED", str(pr["number"])))
                    db.execute("UPDATE worker SET status='VERIFY_REQUIRED' WHERE slot=?", (job["slot"],))
            if (automatic_merge and state == "PR_OPEN" and str(job["issue"]) in approvals and pr["requiredCi"] and pr["inScope"]
                and pr["mergeStateStatus"] == "CLEAN" and pr["reviewDecision"] in ("", "APPROVED")
                and re.fullmatch(r"[0-9a-f]{40}", pr["headRefOid"])):
                with self.store.connect() as db:
                    pending = db.execute("SELECT 1 FROM effect WHERE kind='merge' AND target=? AND state IN ('UNKNOWN','CONFIRMED')",
                                         (str(pr["number"]),)).fetchone()
                    if pending:
                        continue
                    effect = journal(db, "merge", pr["number"], generation)
                merged = self.remote.merge(pr)
                with self.store.connect() as db:
                    outcome(db, effect, "CONFIRMED" if merged else "UNKNOWN", pr["headRefOid"])
                break
        return "checked"

    def observe_job_without_pr(self, job):
        if job["state"] not in ("SUBMITTED", "RUNNING", "UNKNOWN"):
            return
        branch_exists = job["state"] != "RUNNING" and self.remote.observe_branch(job)
        with self.store.connect() as db:
            if branch_exists:
                db.execute("UPDATE job SET state='RUNNING',evidence='GitHub branch' WHERE issue=?", (job["issue"],))
                db.execute("UPDATE effect SET state='CONFIRMED',detail='GitHub branch' "
                           "WHERE kind='dispatch' AND target=? AND state='UNKNOWN'", (str(job["issue"]),))
            attempt = db.execute("SELECT id FROM effect WHERE kind='dispatch' AND target=? AND state='CONFIRMED' "
                                 "AND at>=? ORDER BY id DESC LIMIT 1", (str(job["issue"]), job["added"])).fetchone()
            terminal = self.remote.terminal_event(attempt["id"]) if attempt else None
            if terminal in ("turn.completed", "turn.failed"):
                db.execute("UPDATE job SET state='BLOCKED',evidence=? WHERE issue=?", (terminal, job["issue"]))

    def tick(self, role, *, scheduled=False):
        with self.store.writer():
            with self.store.connect() as db:
                registered = owner(db)
                if scheduled and not setting(db, "enabled", False):
                    return "stopped"
                if scheduled and (not registered or registered["phase"] != "active"):
                    return "waiting_for_owner"
                registered = authorize(db, registered["thread"] if scheduled else self.thread,
                                       generation=registered["generation"] if scheduled else None, scheduler=scheduled)
                recover(db)
                enabled = setting(db, "enabled", False)
                paused = role in setting(db, "pause", [])
                if paused or (role == "assign" and not enabled):
                    return "paused"
                ticks = setting(db, "ticks", {})
                if scheduled and time.time() - ticks.get(role, {}).get("at", 0) < CADENCE[role]:
                    return "not_due"
                ticks[role] = {"at": time.time(), "result": "started"}
                save(db, "ticks", ticks)
            result = (self.dispatch(registered["generation"]) if role == "assign"
                      else self.watch_prs(registered["generation"], enabled))
            with self.store.connect() as db:
                ticks[role]["result"] = result
                save(db, "ticks", ticks)
        if scheduled and role == "assign":
            supervisor = Supervisor(self.store, self.remote, registered["thread"])
            report_after_assignment(supervisor, registered["generation"])
        return result

    def scheduler(self):
        with lock(self.store.root / "scheduler.lock", wait=8):
            with self.store.connect() as db:
                if setting(db, "continuous_delivery"):
                    from cloud_supervisor_schedule import run
                else:
                    run = None
            if run:
                return run(self)
            try:
                while True:
                    with self.store.connect() as db:
                        if not setting(db, "enabled", False) or not self.remote.cwd.is_dir():
                            return
                        save(db, "runner", {"pid": os.getpid(), "heartbeat": time.time()})
                    for role in CADENCE:
                        try:
                            self.tick(role, scheduled=True)
                        except (SupervisorError, OSError, subprocess.SubprocessError, ValueError) as error:
                            if getattr(error, "code", None) != "BUSY":
                                print(json.dumps({"tick": role, "error": getattr(error, "code", type(error).__name__)}),
                                      flush=True)
                    time.sleep(5)
            finally:
                with self.store.connect() as db:
                    save(db, "runner", None)


def label(value):
    if not re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9._:@+-]{0,127}", value):
        raise argparse.ArgumentTypeError("식별자 형식을 확인하세요.")
    return value


def worker_thread(value):
    thread = uuid_text(value.removeprefix("https://chatgpt.com/local/").removesuffix("/"))
    if not thread:
        raise argparse.ArgumentTypeError("확인한 Codex Cloud 작업자 UUID 또는 채팅 링크를 지정하세요.")
    return thread


def evidence(value):
    if not value.strip():
        raise argparse.ArgumentTypeError("확인 근거를 입력하세요.")
    return value.strip()


def slot_id(value):
    if value not in SLOTS:
        raise argparse.ArgumentTypeError("S1~S10 중 하나를 지정하세요.")
    return value


def options(argv=None):
    parser = argparse.ArgumentParser(description="Content Foundry Codex Cloud 감독")
    commands = parser.add_subparsers(dest="action")
    for name in ("enter", "takeover", "status", "environments", "whoami", "history", "help", "handoff", "stop", "_scheduler"):
        commands.add_parser(name)
    resume = commands.add_parser("resume")
    resume.add_argument("--continuous", action=argparse.BooleanOptionalAction, default=None,
                        help="중지 후 재개할 때 전체 PR 자동 머지·이슈 정리·대기열 보충을 명시적으로 설정")
    resume.add_argument("--evidence", type=evidence, required=True,
                        help="같은 저장소의 기존 감독·예약 작업 확인과 사용자 배정 승인 근거")
    pause = commands.add_parser("pause")
    pause.add_argument("roles", choices=CADENCE, nargs="+")
    report = commands.add_parser("assignment-report")
    report.add_argument("mode", choices=("on", "off"))
    summary = commands.add_parser("assignment-summary")
    summary.add_argument("issue", type=int)
    summary.add_argument("--file", required=True, type=Path, help="작업명 한 줄을 담은 UTF-8 파일")
    tick = commands.add_parser("tick")
    tick.add_argument("role", choices=CADENCE)
    env = commands.add_parser("environment")
    env.add_argument("id", type=label)
    env.add_argument("revision", type=label, nargs="?")
    env.add_argument("--name", required=True)
    env.add_argument("--model", choices=sorted(WORKER_MODELS), default="gpt-6.2-sol")
    env.add_argument("--effort", choices=("low", "medium", "high", "xhigh"), default="high")
    env.add_argument("--evidence", type=evidence, required=True)
    plugins = commands.add_parser("plugins-verify")
    plugins.add_argument("result", choices=("passed", "failed"))
    plugins.add_argument("--evidence", type=evidence, required=True)
    commands.add_parser("reuse").add_argument("slots", nargs="*", type=slot_id)
    commands.add_parser("rename-session").add_argument("slot", choices=SLOTS)
    probe = commands.add_parser("probe-worker")
    probe.add_argument("slot", choices=SLOTS)
    probe.add_argument("thread", type=worker_thread)
    commands.add_parser("collect-worker").add_argument("slot", choices=SLOTS)
    verify_title = commands.add_parser("verify-title")
    verify_title.add_argument("slot", choices=SLOTS)
    verify_title.add_argument("thread", type=worker_thread)
    verify_title.add_argument("title")
    verify_title.add_argument("--evidence", type=evidence, required=True)
    for action in ("attach", "replace-idle"):
        attach = commands.add_parser(action)
        attach.add_argument("slot", choices=SLOTS)
        attach.add_argument("thread", type=worker_thread)
        attach.add_argument("id", type=label)
        attach.add_argument("revision", type=label)
        attach.add_argument("--role", default="worker", type=label)
        attach.add_argument("--evidence", type=evidence, required=True)
    provision = commands.add_parser("provision")
    provision.add_argument("slot", choices=SLOTS)
    queue = commands.add_parser("enqueue")
    queue.add_argument("issue", type=int)
    queue.add_argument("branch")
    queue.add_argument("paths", type=safe_path, nargs="+")
    scope = commands.add_parser("scope")
    scope.add_argument("issue", type=int)
    scope.add_argument("paths", type=safe_path, nargs="+")
    retry = commands.add_parser("retry")
    retry.add_argument("issue", type=int)
    retry.add_argument("branch")
    retry.add_argument("--evidence", type=evidence, required=True)
    merge = commands.add_parser("merge-approve")
    merge.add_argument("issue", type=int)
    merge.add_argument("--evidence", type=evidence, required=True)
    commands.add_parser("merge-revoke").add_argument("issue", type=int)
    reconcile = commands.add_parser("reconcile")
    reconcile.add_argument("effect", type=int)
    reconcile.add_argument("result", choices=("applied", "not-applied"))
    reconcile.add_argument("--thread", type=worker_thread)
    reconcile.add_argument("--evidence", type=evidence, required=True)
    args = parser.parse_args(argv)
    args.action = args.action or "enter"
    return parser, args


def launch_scheduler(store, cwd):
    # All launches contend for the same scheduler lock, including existing service managers.
    try:
        with lock(store.root / "scheduler.lock"):
            pass
    except SupervisorError as error:
        if error.code == "BUSY":
            return
        raise
    executable = Path(sys.executable)
    flags = 0
    if os.name == "nt":
        windowless = executable.with_name("pythonw.exe")
        if windowless.is_file():
            executable = windowless
        flags = subprocess.CREATE_NO_WINDOW | subprocess.CREATE_NEW_PROCESS_GROUP
    with (store.root / "scheduler.log").open("ab") as log:
        subprocess.Popen([str(executable), "-B", "-X", "utf8", str(Path(__file__).resolve()), "_scheduler"],
                         cwd=cwd, stdin=subprocess.DEVNULL, stdout=log, stderr=log,
                         creationflags=flags, start_new_session=os.name != "nt")


def main(argv=None):
    parser, args = options(argv)
    if args.action == "help":
        parser.print_help()
        return 0
    try:
        repo, common, root, cwd = workspace()
        store = Store(root)
        supervisor = Supervisor(store, Remote(repo, cwd, root / "evidence"), current_thread())
        result = {"repository": repo, "workspace": str(common.parent), "checkout": str(cwd),
                  "user_scope": str(Path.home()), "host": sys.platform,
                  "identity_source": "CODEX_THREAD_ID" if supervisor.thread else None,
                  "session": supervisor.thread, "codex_version": os.environ.get("CODEX_VERSION")}
        if args.action == "_scheduler":
            supervisor.scheduler()
            return 0
        if args.action in ("enter", "takeover"):
            result["result"] = store.enter(supervisor.thread)
        elif args.action == "history":
            with store.connect(read_only=True) as db:
                result["history"] = rows(db, "SELECT * FROM history ORDER BY id DESC")
        elif args.action == "tick":
            result["result"] = supervisor.tick(args.role)
        elif args.action == "provision":
            result["result"] = supervisor.provision(args.slot)
        elif args.action == "rename-session":
            supervisor.rename_session(args.slot)
        elif args.action == "probe-worker":
            result["result"] = supervisor.probe_worker(args.slot, args.thread)
        elif args.action == "collect-worker":
            result["result"] = supervisor.collect_worker(args.slot)
        elif args.action not in ("status", "whoami", "environments", "reuse"):
            result["result"] = supervisor.update(args)
            if args.action == "resume":
                launch_scheduler(store, cwd)
        snapshot = supervisor.snapshot()
        if args.action == "whoami":
            result.update(owner=snapshot["owner"], active_here=snapshot["active_here"])
        elif args.action == "environments":
            result.update(default=snapshot["environment"], catalog="UNVERIFIED", scheduler=snapshot["scheduler"])
        elif args.action == "reuse":
            registered_slots = {worker["slot"] for worker in snapshot["workers"]}
            require(registered_slots and set(args.slots) <= registered_slots, "SLOT_UNTRACKED", "장부에 연결된 슬롯을 확인하세요.")
            result.update(selected=[worker for worker in snapshot["workers"] if not args.slots or worker["slot"] in args.slots],
                          scheduler=snapshot["scheduler"])
        elif args.action != "history":
            result.update(snapshot, legacy_claude=legacy_snapshot(common, repo))
        print(json.dumps(result, ensure_ascii=False))
        return 0
    except SupervisorError as error:
        print(json.dumps({"error": error.code, "message": str(error)}, ensure_ascii=False), file=sys.stderr)
    except sqlite3.IntegrityError:
        print(json.dumps({"error": "DUPLICATE", "message": "이미 기록된 슬롯, 세션, 이슈 또는 브랜치입니다."},
                         ensure_ascii=False), file=sys.stderr)
    except (OSError, subprocess.SubprocessError, ValueError, sqlite3.Error) as error:
        print(json.dumps({"error": "OPERATION_UNVERIFIED", "reason": type(error).__name__}), file=sys.stderr)
    return 1


if __name__ == "__main__":
    sys.exit(main())
