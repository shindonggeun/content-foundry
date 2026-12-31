import io
import json
import os
import subprocess
import sys
import tempfile
import time
import unittest
from concurrent.futures import ThreadPoolExecutor
from contextlib import redirect_stdout
from datetime import datetime, timezone
from pathlib import Path
from unittest.mock import Mock, patch

from cloud_supervisor_remote import Remote, command
from cloud_supervisor_reporting import report_assignments, report_table
from cloud_supervisor_state import Store, SupervisorError, authorize, current_thread, journal, lock, rows, save, setting, workspace
from codex_cloud_supervisor import Supervisor, launch_scheduler, options, worker_title
from cloud_supervisor_schedule import assign, merge_open, refresh_workers


A = "11111111-1111-4111-8111-111111111111"
B = "22222222-2222-4222-8222-222222222222"
W = "33333333-3333-4333-8333-333333333333"


class SupervisorTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory(prefix="cloud-supervisor-")
        self.addCleanup(self.temp.cleanup)
        self.store = Store(Path(self.temp.name).resolve() / "project-a")
        self.remote = Mock(repo="shindonggeun/content-foundry")
        self.remote.cloud_turn.return_value = W
        self.old = Supervisor(self.store, self.remote, A)
        self.new = Supervisor(self.store, self.remote, B)

    def update(self, *args, supervisor=None):
        return (supervisor or self.old).update(options(args)[1])

    def prepare(self):
        self.store.enter(A)
        self.update("environment", "env-1", "rev-1", "--name", "콘텐츠", "--evidence", "Cloud 설정 화면")
        self.update("plugins-verify", "passed", "--evidence", "플러그인 점검")
        self.update("attach", "S1", W, "env-1", "rev-1", "--evidence", "유휴 환경과 세션 확인")
        self.update("enqueue", "1", "feat/be/1-job", "backend/api")
        self.update("resume", "--evidence", "스케줄 확인과 배정 승인")

    def assert_error(self, code, call, *args, **kwargs):
        with self.assertRaises(SupervisorError) as error:
            call(*args, **kwargs)
        self.assertEqual(error.exception.code, code)

    def test_merge_batch_waits_for_base_recalculation_and_skips_unfinished_ci(self):
        self.prepare()
        first = dict(number=12, state="OPEN", baseRefName="main", headRefName="feat/be/1-job", headRefOid="a" * 40,
                     isDraft=False, isCrossRepository=False, reviewDecision="", mergeStateStatus="CLEAN",
                     statusCheckRollup=[dict(status="COMPLETED", conclusion="SUCCESS")])
        second = dict(first, number=13, headRefOid="b" * 40)
        pending = dict(first, number=14, statusCheckRollup=[dict(status="IN_PROGRESS")])
        self.remote.github_json.side_effect = [
            [first, second, pending], first, dict(second, mergeStateStatus="UNKNOWN"), second,
        ]
        self.remote.merge.return_value = True
        with patch("cloud_supervisor_schedule.time.sleep"), redirect_stdout(io.StringIO()):
            merge_open(self.old, 1)
        self.assertEqual([call.args[0]["number"] for call in self.remote.merge.call_args_list], [12, 13])

    def test_live_ready_triggers_probe_without_terminal_log_and_collects_in_same_pass(self):
        self.prepare()
        with self.store.connect() as db:
            db.execute("UPDATE worker SET status='VERIFY_REQUIRED'")
        self.remote.terminal_event.return_value = None
        self.remote.worker_probe_report.return_value = dict(
            repository=self.remote.repo, checkout_clean=True, workflow_skills_ready=True)
        with patch("cloud_supervisor_schedule.cloud_states", return_value={"S1": "Working"}):
            refresh_workers(self.old, 1)
        self.remote.cloud_turn.assert_not_called()
        with patch("cloud_supervisor_schedule.cloud_states", return_value={"S1": "Ready"}):
            refresh_workers(self.old, 1)
        self.remote.cloud_turn.assert_called_once()
        self.assertEqual(self.old.snapshot()["workers"][0]["status"], "IDLE")

    def test_scheduled_assignment_queues_one_ordered_full_roster_report(self):
        self.prepare()
        self.assertEqual(self.old.tick("assign"), "SUBMITTED")
        self.update("assignment-report", "on")
        worker = "44444444-4444-4444-8444-444444444444"
        self.update("attach", "S10", worker, "env-1", "rev-1", "--evidence", "유휴 작업자")
        self.update("enqueue", "2", "feat/fe/2-editor", "frontend/app")
        with self.store.connect() as db:
            save(db, "summary:feat/be/1-job", "기존 작업")
            save(db, "summary:feat/fe/2-editor", "새 편집 | 확인")
        self.remote.cloud_turn.return_value = worker
        with patch("cloud_supervisor_schedule.cloud_states", return_value={"S10": "Ready"}), \
                patch("cloud_supervisor_schedule.plan_jobs"), \
                patch("cloud_supervisor_reporting.codex_cli", return_value="codex"), \
                patch("cloud_supervisor_reporting.subprocess.run", return_value=Mock(returncode=0, stderr=b"")) as queue, \
                redirect_stdout(io.StringIO()):
            assign(self.old, 1)
            self.assertIsNone(report_assignments(self.old, 1))
        queue.assert_called_once()
        args = queue.call_args.args[0]
        self.assertEqual(args[:4], ["codex", "queue", "--thread", A])
        message = args[args.index("--message") + 1]
        table = [line for line in message.splitlines() if line.startswith("| S")]
        self.assertEqual([line.split()[1] for line in table], [f"S{i}" for i in range(1, 11)])
        self.assertIn("기존 작업 #1 · 배정 수락", table[0])
        self.assertIn("연결 안 됨", table[1])
        self.assertIn(r"새 편집 \| 확인 #2 · **이번 배정**", table[9])
        self.assertEqual(self.old.snapshot()["scheduler"]["last_assignment_report"]["new_assignments"], 1)

    def test_uncertain_report_is_not_sent_again_and_does_not_follow_takeover(self):
        self.prepare()
        self.update("assignment-report", "on")
        self.assertEqual(self.old.tick("assign"), "SUBMITTED")
        self.update("pause", "assign")
        with patch("cloud_supervisor_reporting.codex_cli", return_value="codex"), \
                patch("cloud_supervisor_reporting.subprocess.run", side_effect=subprocess.TimeoutExpired("codex", 45)) as queue:
            self.assertIsNone(report_assignments(self.old, 1))
            queue.assert_not_called()
            self.update("resume", "--evidence", "시험 배정 재개")
            self.assertEqual(report_assignments(self.old, 1), "TimeoutExpired")
            self.assertIsNone(report_assignments(self.old, 1))
            self.store.enter(B)
            self.assertIsNone(report_assignments(self.new, 2))
        queue.assert_called_once()
        self.assertFalse(self.new.snapshot()["scheduler"]["assignment_reports"])

    def test_assignment_summary_file_requires_utf8_and_preserves_korean(self):
        self.prepare()
        label_file = Path(self.temp.name) / "assignment-title.txt"
        key = "summary:feat/be/1-job"
        title = "최신 CI 통과 커밋 배포 및 격리 리허설"
        label_file.write_bytes((title + "\n").encode("utf-8-sig"))
        self.update("assignment-summary", "1", "--file", str(label_file))
        label_file.write_bytes(b"\xff\x82")
        self.assert_error("ASSIGNMENT_SUMMARY_ENCODING", self.update, "assignment-summary", "1", "--file", str(label_file))
        label_file.write_bytes(b"Jenkins ?? CI ??\n")
        self.assert_error("ASSIGNMENT_SUMMARY_INVALID", self.update, "assignment-summary", "1", "--file", str(label_file))
        with self.store.connect(read_only=True) as db:
            self.assertEqual(setting(db, key), title)

    def test_report_ignores_old_corrupted_assignment_summary(self):
        self.prepare()
        self.assertEqual(self.old.tick("assign"), "SUBMITTED")
        with self.store.connect() as db:
            db.execute("INSERT INTO settings VALUES (?,?)", ("summary:feat/be/1-job", json.dumps("Jenkins ?? CI \ufffd")))
            save(db, "scope:feat/be/1-job", "최신 CI 통과 커밋으로 배포를 검증한다. 배포는 가짜 환경에서 한다.")
            table = report_table(db, [])
        self.assertIn("최신 CI 통과 커밋으로 배포를 검증한다.", table)
        self.assertNotIn("??", table)
        self.assertNotIn("\ufffd", table)

    def test_scheduler_background_launch_and_explicit_continuous_mode(self):
        self.prepare()
        self.assertIsNone(self.old.snapshot()["policy"]["continuous_delivery"])
        self.update("resume", "--continuous", "--evidence", "전체 PR과 재배정 승인")
        with patch("codex_cloud_supervisor.subprocess.Popen") as launch:
            launch_scheduler(self.store, self.store.root)
        args, kwargs = launch.call_args
        self.assertEqual(args[0][-1], "_scheduler")
        self.assertEqual(kwargs["stdin"], subprocess.DEVNULL)
        self.assertEqual(Path(kwargs["stdout"].name), self.store.root / "scheduler.log")
        if os.name == "nt":
            self.assertTrue(kwargs["creationflags"] & subprocess.CREATE_NO_WINDOW)
            if Path(sys.executable).with_name("pythonw.exe").is_file():
                self.assertEqual(Path(args[0][0]).name, "pythonw.exe")
        self.update("stop")
        self.update("resume", "--evidence", "기존 설정 유지")
        self.assertTrue(self.old.snapshot()["policy"]["continuous_delivery"]["all_checks"])
        self.update("resume", "--no-continuous", "--evidence", "일반 예약")
        self.assertIsNone(self.old.snapshot()["policy"]["continuous_delivery"])

    def test_01_first_registration_uses_the_runtime_thread_only(self):
        self.assertEqual(options([])[1].action, "enter")
        self.assertIsNone(current_thread({"CODEX_SESSION_ID": A}))
        self.assertIsNone(current_thread({"CODEX_THREAD_ID": "latest"}))
        self.assert_error("IDENTITY_UNAVAILABLE", self.store.enter, None)
        self.assertFalse(self.store.root.exists())
        self.assertEqual(self.store.enter(current_thread({"CODEX_THREAD_ID": A})), "registered")
        self.assertEqual(self.old.snapshot()["owner"]["thread"], A)
        self.assertFalse(self.old.snapshot()["scheduler"]["enabled"])

    def test_02_second_session_takes_over_without_old_session(self):
        self.store.enter(A)
        self.assertEqual(self.store.enter(B), "takeover")
        self.assertTrue(self.new.snapshot()["active_here"])
        self.assertFalse(self.old.snapshot()["active_here"])

    def test_03_worker_queue_pr_approval_and_settings_survive_takeover(self):
        self.prepare()
        self.assertEqual(self.old.tick("assign"), "SUBMITTED")
        self.update("merge-approve", "1", "--evidence", "승인")
        before = self.old.snapshot()
        self.store.enter(B)
        after = self.new.snapshot()
        for key in ("workers", "jobs", "scheduler", "environment", "policy", "effects"):
            self.assertEqual(before[key], after[key])
        self.assertEqual(after["workers"][0]["thread"], W)
        self.remote.cloud_turn.assert_called_once()

    def test_04_default_environment_revision_and_plugins_restored(self):
        self.prepare()
        self.store.enter(B)
        profile = self.new.snapshot()["environment"]
        self.assertEqual((profile["id"], profile["revision"], profile["name"]), ("env-1", "rev-1", "콘텐츠"))
        self.assertEqual(profile["plugins"]["result"], "passed")

    def test_05_same_thread_is_idempotent(self):
        self.prepare()
        before = self.old.snapshot()
        self.assertEqual(self.store.enter(A), "unchanged")
        self.assertEqual(self.old.snapshot(), before)
        with self.store.connect(read_only=True) as db:
            self.assertEqual(len(rows(db, "SELECT * FROM history")), 1)

    def test_06_two_dispatchers_cannot_send_the_same_job(self):
        self.prepare()
        with ThreadPoolExecutor(max_workers=2) as pool:
            def tick():
                try:
                    return self.old.tick("assign")
                except SupervisorError as error:
                    return error.code

            outcomes = list(pool.map(lambda _: tick(), range(2)))
        self.assertIn("SUBMITTED", outcomes)
        self.assertEqual(self.remote.cloud_turn.call_count, 1)

    def test_07_stale_owner_cannot_dispatch_merge_or_change_state(self):
        self.prepare()
        self.store.enter(B)
        for role in ("pr", "assign"):
            self.assert_error("STALE_OWNER", self.old.tick, role)
        self.assert_error("STALE_OWNER", self.update, "stop")
        self.assert_error("STALE_OWNER", self.old.provision, "S2")
        self.remote.cloud_turn.assert_not_called()
        self.remote.merge.assert_not_called()

    def test_08_scheduler_lock_and_tick_checkpoint_prevent_duplicates(self):
        self.prepare()
        with lock(self.store.root / "scheduler.lock"):
            self.assert_error("BUSY", self.lock_now)
        self.assertEqual(self.old.tick("assign", scheduled=True), "SUBMITTED")
        self.store.enter(B)
        self.assertEqual(self.new.tick("assign", scheduled=True), "not_due")
        self.remote.cloud_turn.assert_called_once()

    def lock_now(self):
        with lock(self.store.root / "scheduler.lock"):
            self.fail("중복 스케줄러가 잠금을 얻음")

    def test_09_real_process_death_releases_lock_and_records_unknown(self):
        self.prepare()
        code = """
import sys, time
from pathlib import Path
from cloud_supervisor_state import Store, journal
s = Store(Path(sys.argv[1]))
with s.writer():
    with s.connect() as db:
        journal(db, 'dispatch', 1, 1)
        db.execute('UPDATE job SET state=?, slot=? WHERE issue=1', ('SUBMITTING', 'S1'))
    (s.root / 'ready').touch()
    time.sleep(60)
"""
        child = subprocess.Popen([sys.executable, "-B", "-c", code, str(self.store.root)], cwd=Path(__file__).parent)
        try:
            limit = time.monotonic() + 20
            while not (self.store.root / "ready").exists() and child.poll() is None and time.monotonic() < limit:
                time.sleep(0.02)
            self.assertTrue((self.store.root / "ready").exists())
            self.assert_error("BUSY", self.new.tick, "assign")
        finally:
            child.kill()
            child.wait(timeout=5)
        self.assertEqual(self.store.enter(B), "takeover")
        self.assertEqual(self.new.snapshot()["jobs"][0]["state"], "UNKNOWN")
        self.assertEqual(self.new.tick("assign"), "no_eligible_assignment")
        self.remote.cloud_turn.assert_not_called()

    def test_10_project_and_user_state_isolated(self):
        self.prepare()
        different = Store(Path(self.temp.name).resolve() / "project-b")
        different.enter(B)
        self.assertEqual(self.old.snapshot()["owner"]["thread"], A)
        self.assertEqual(Supervisor(different, self.remote, B).snapshot()["workers"], [])

    def test_11_environment_changes_do_not_replace_worker_or_reuse_plugin_proof(self):
        self.prepare()
        self.update("environment", "env-2", "rev-2", "--name", "다른 환경", "--evidence", "환경 화면")
        self.store.enter(B)
        snapshot = self.new.snapshot()
        self.assertIsNone(snapshot["environment"].get("plugins"))
        self.assertEqual(snapshot["workers"][0]["environment"], "env-1")
        self.assertEqual(self.new.tick("assign"), "environment_verification_required")

    def test_12_status_and_history_are_read_only(self):
        self.assertIsNone(self.new.snapshot()["owner"])
        self.assertFalse(self.store.root.exists())
        self.prepare()
        before = self.old.snapshot()
        from codex_cloud_supervisor import main
        with patch("codex_cloud_supervisor.workspace", return_value=(self.remote.repo, self.store.root,
                                                                   self.store.root, self.store.root)), \
             patch.dict(os.environ, {"CODEX_THREAD_ID": B}), redirect_stdout(io.StringIO()):
            for name in ("status", "whoami", "environments", "history", "help"):
                self.assertEqual(main([name]), 0)
        self.assertEqual(self.new.snapshot()["owner"], before["owner"])

    def test_13_unfinished_submission_blocks_takeover_then_conflicting_queue(self):
        self.prepare()
        self.update("attach", "S2", B, "env-1", "rev-1", "--evidence", "유휴 확인")
        self.update("enqueue", "2", "feat/be/2-job", "backend")

        def assert_fence(*args, **kwargs):
            self.assert_error("BUSY", self.new.tick, "assign")
            return None

        self.remote.cloud_turn.side_effect = assert_fence
        self.assertEqual(self.old.tick("assign"), "UNKNOWN")
        self.store.enter(B)
        self.assertEqual(self.new.tick("assign"), "no_eligible_assignment")
        self.remote.cloud_turn.assert_called_once()
        self.update("reconcile", "1", "applied", "--evidence", "동일 배정 키 작업 확인", supervisor=self.new)
        self.assertEqual(self.new.snapshot()["jobs"][0]["state"], "RUNNING")

    def test_prepared_handoff_keeps_stopped_scheduler_and_fences_generation(self):
        self.prepare()
        self.update("handoff")
        self.assert_error("HANDOFF_PREPARED", self.old.tick, "assign")
        self.store.enter(B)
        self.assertEqual(self.new.tick("assign", scheduled=True), "stopped")
        with self.store.writer(), self.store.connect() as db:
            self.assert_error("STALE_OWNER", authorize, db, B, generation=1)

    def test_merge_requires_ci_and_head_and_never_retries_unknown_automatically(self):
        self.prepare()
        self.old.tick("assign")
        self.update("merge-approve", "1", "--evidence", "이슈 범위 승인")
        pr = {"number": 14, "state": "OPEN", "requiredCi": False, "inScope": True, "mergeStateStatus": "CLEAN",
              "reviewDecision": "APPROVED", "headRefOid": "a" * 40}
        self.remote.observe_pr.return_value = pr
        self.old.tick("pr")
        self.remote.merge.assert_not_called()
        pr["requiredCi"] = True
        pr["inScope"] = False
        self.old.tick("pr")
        self.remote.merge.assert_not_called()
        pr["inScope"] = True
        self.remote.merge.return_value = False
        self.old.tick("pr")
        self.store.enter(B)
        self.new.tick("pr")
        self.remote.merge.assert_called_once_with(pr)
        pr["state"] = "MERGED"
        self.new.tick("pr")
        self.assertEqual(self.new.snapshot()["jobs"][0]["state"], "DONE")

    def test_failed_turn_and_retry_keep_previous_attempt_and_require_reattest(self):
        self.prepare()
        self.old.tick("assign")
        self.remote.observe_pr.return_value = None
        self.remote.observe_branch.return_value = True
        self.remote.terminal_event.return_value = "turn.failed"
        self.old.tick("pr")
        self.assertEqual(self.old.snapshot()["jobs"][0]["state"], "BLOCKED")
        self.store.enter(B)
        self.update("retry", "1", "feat/be/1-retry", "--evidence", "이전 작업과 PR 종료 확인", supervisor=self.new)
        after = self.new.snapshot()
        self.assertEqual(after["jobs"][0]["state"], "QUEUED")
        self.assertEqual(after["workers"][0]["status"], "VERIFY_REQUIRED")
        self.assertEqual([item["kind"] for item in after["effects"]], ["retry", "dispatch"])

    def test_cli_pr_observation_verifies_paths_and_ci_head(self):
        remote = Remote(self.remote.repo, self.store.root, self.store.root)
        job = {"pr": None, "branch": "feat/be/1-job", "paths": '["backend"]'}
        pr = {"number": 3, "baseRefName": "main", "headRefName": job["branch"], "isCrossRepository": False,
              "isDraft": False, "state": "OPEN", "headRefOid": "a" * 40,
              "changedFiles": 1, "files": [{"path": "backend/api/example.kt"}]}
        with patch.object(remote, "github_json", side_effect=[[dict(pr)], {"headRefOid": "b" * 40, "baseRefName": "main"}]), \
             patch.object(remote, "github", return_value=Mock(returncode=0, stdout='[{"bucket":"pass"}]')):
            observed = remote.observe_pr(job)
        self.assertTrue(observed["inScope"])
        self.assertFalse(observed["requiredCi"])

    def test_git_worktrees_share_scope(self):
        root = Path(self.temp.name).resolve()
        checkout, linked = root / "checkout", root / "linked"
        commands = [
            ["git", "init", "-q", str(checkout)],
            ["git", "-C", str(checkout), "remote", "add", "origin", "https://github.com/example/content-foundry.git"],
            ["git", "-C", str(checkout), "-c", "user.name=Fixture", "-c", "user.email=fixture@example.test",
             "-c", "commit.gpgsign=false", "commit", "--allow-empty", "-qm", "fixture"],
            ["git", "-C", str(checkout), "worktree", "add", "--detach", "-q", str(linked)],
        ]
        for command in commands:
            subprocess.run(command, check=True, capture_output=True)
        original = Path.cwd()
        with patch("cloud_supervisor_state.subprocess.check_output", wraps=subprocess.check_output) as git:
            try:
                os.chdir(checkout)
                first = workspace()
                os.chdir(linked)
                second = workspace()
            finally:
                os.chdir(original)
        self.assertEqual(first[:3], second[:3])
        self.assertNotEqual(first[3], second[3])
        expected = getattr(subprocess, "CREATE_NO_WINDOW", 0)
        self.assertEqual({call.kwargs.get("creationflags", 0) for call in git.call_args_list}, {expected})

    def test_background_command_preserves_output_and_exit_status(self):
        code = 'import sys; print("조회 결과"); print("실패 이유", file=sys.stderr); sys.exit(7)'
        with patch("cloud_supervisor_remote.subprocess.run", wraps=subprocess.run) as run:
            result = command([sys.executable, "-B", "-X", "utf8", "-c", code], self.temp.name)
        self.assertEqual(run.call_args.kwargs.get("creationflags", 0), getattr(subprocess, "CREATE_NO_WINDOW", 0))
        self.assertEqual(run.call_args.kwargs["timeout"], 45)
        self.assertEqual(result.returncode, 7)
        self.assertEqual(result.stdout.strip(), "조회 결과")
        self.assertEqual(result.stderr.strip(), "실패 이유")

    def test_worker_probe_attaches_only_after_the_matching_report(self):
        self.prepare()
        self.remote.cloud_turn.return_value = B
        self.remote.worker_probe_report.return_value = None
        self.assert_error("STALE_OWNER", self.new.probe_worker, "S2", B)
        self.assertEqual(self.old.probe_worker("S2", B), "probe_submitted")
        self.assertEqual(self.old.collect_worker("S2"), "probe_pending")
        self.assert_error("WORKER_PROBE_PENDING", self.old.probe_worker, "S3", B)
        self.assert_error("WORKER_PROBE_PENDING", self.update, "attach", "S2", B, "env-1", "rev-1",
                          "--evidence", "유휴 확인")
        self.remote.worker_probe_report.return_value = {
            "applied_config_version": "rev-1", "repository": self.remote.repo, "checkout_clean": True,
            "workflow_skills_ready": True,
        }
        self.assertEqual(self.old.collect_worker("S2"), "attached")
        self.assertEqual(self.old.collect_worker("S2"), "attached")
        self.assertEqual(self.old.snapshot()["workers"][1]["status"], "IDLE")
        self.remote.cloud_turn.assert_called_once()

    def test_worker_probe_does_not_attach_a_different_repository(self):
        self.prepare()
        self.remote.cloud_turn.return_value = B
        self.old.probe_worker("S2", B)
        self.remote.worker_probe_report.return_value = {
            "repository": "example/other", "checkout_clean": True, "workflow_skills_ready": True,
        }
        self.assertEqual(self.old.collect_worker("S2"), "repository_unverified")
        self.assertEqual(self.old.snapshot()["counts"]["workers"], 1)

    def test_worker_can_be_dispatched_with_environment_id_and_probe_only(self):
        self.store.enter(A)
        self.update("environment", "env-1", "--name", "콘텐츠", "--evidence", "사용자 환경 ID")
        self.remote.cloud_turn.return_value = B
        self.remote.worker_probe_report.return_value = {
            "repository": self.remote.repo, "checkout_clean": True, "workflow_skills_ready": True,
            "environment_id": "a" * 32, "applied_config_version": "cecfgver_" + "b" * 32,
        }
        args = options(["probe-worker", "S2", f"https://chatgpt.com/local/{B}"])[1]
        self.assertEqual(self.old.probe_worker(args.slot, args.thread), "probe_submitted")
        self.assertEqual(self.old.collect_worker("S2"), "attached")
        self.update("enqueue", "1", "feat/be/1-job", "backend/api", "docs/project-log.md")
        self.update("scope", "1", "backend/api")
        self.update("resume", "--evidence", "배정 승인")
        self.assertEqual(self.old.tick("assign"), "SUBMITTED")
        self.assert_error("JOB_SCOPE_LOCKED", self.update, "scope", "1", "backend/other")
        snapshot = self.old.snapshot()
        self.assertIsNone(snapshot["environment"]["revision"])
        self.assertEqual(snapshot["workers"][0]["revision"], "cecfgver_" + "b" * 32)
        self.assertEqual(snapshot["jobs"][0]["slot"], "S2")
        self.assertIn("공통 작업 기록은 감독이 합칩니다", self.remote.cloud_turn.call_args.args[1])

    def test_worker_probe_needs_a_completed_turn_for_the_requested_thread(self):
        root = Path(self.temp.name)
        remote = Remote(self.remote.repo, root, root)
        report = {"repository": self.remote.repo, "applied_config_version": "rev-1", "checkout_clean": True}
        log_file = root / "123.jsonl"
        events = [
            {"type": "thread.started", "thread_id": W},
            {"type": "turn.started"},
            {"type": "item.completed", "item": {"type": "agent_message", "text": json.dumps(report)}},
        ]
        log_file.write_text("".join(json.dumps(event) + "\n" for event in events), encoding="utf-8")
        self.assertIsNone(remote.worker_probe_report(123, W))
        with log_file.open("a", encoding="utf-8") as log:
            log.write('{"type":"turn.completed"}\n')
        self.assertEqual(remote.worker_probe_report(123, W), report)
        self.assertEqual(remote.worker_probe_report(123, B), {})

    def test_cloud_resume_uses_resolved_cli_and_utf8_prompt(self):
        self.prepare()
        remote = Remote(self.remote.repo, self.store.root, self.store.root / "evidence")

        def fake_process(arguments, **kwargs):
            self.assertEqual(arguments, ["codex.CMD", "exec", "resume", "--cloud", "--json", W, "-"])
            self.assertEqual(kwargs["creationflags"], getattr(subprocess, "CREATE_NO_WINDOW", 0))
            self.assertEqual(kwargs["stdin"].read(), "작업 배정".encode("utf-8"))
            kwargs["stdout"].write((f'{{"type":"thread.started","thread_id":"{W}"}}\n'
                                     '{"type":"turn.started"}\n').encode("utf-8"))
            kwargs["stdout"].flush()
            return Mock()

        with patch("cloud_supervisor_remote.shutil.which", return_value="codex.CMD"), \
             patch("cloud_supervisor_remote.subprocess.Popen", side_effect=fake_process):
            self.assertEqual(remote.cloud_turn(123, "작업 배정", thread=W), W)

    def test_existing_worker_selection_keeps_session_and_scheduler(self):
        from codex_cloud_supervisor import main

        self.prepare()
        before = self.old.snapshot()
        output = io.StringIO()
        with patch("codex_cloud_supervisor.workspace", return_value=(self.remote.repo, self.store.root,
                                                                   self.store.root, self.store.root)), \
             patch.dict(os.environ, {"CODEX_THREAD_ID": A}), redirect_stdout(output):
            self.assertEqual(main(["reuse", "S1"]), 0)
        self.assertIn(W, output.getvalue())
        self.assertEqual(self.old.snapshot(), before)
        self.remote.cloud_turn.assert_not_called()

    def test_new_title_uses_seoul_day_and_gates_attachment_after_takeover(self):
        self.prepare()
        current = datetime(2026, 12, 28, 15, 0, tzinfo=timezone.utc)
        title = worker_title("S2", current)
        self.assertEqual(title, "Content Foundry S2 - 20261229")
        self.assertEqual(worker_title("S10", current.replace(hour=14)), "Content Foundry S10 - 20261228")
        self.remote.cloud_turn.return_value = B
        with patch("codex_cloud_supervisor.worker_title", return_value=title):
            self.assertEqual(self.old.provision("S2"), "title_verification_required")
        self.assertTrue(self.remote.cloud_turn.call_args.args[1].startswith(title + "\n"))
        self.store.enter(B)
        self.assertEqual(self.new.snapshot()["workers"][1]["title"], {"expected": title, "verified": False})
        attach = ("attach", "S2", B, "env-1", "rev-1", "--evidence", "유휴 확인")
        self.assert_error("TITLE_UNVERIFIED", self.update, *attach, supervisor=self.new)
        verify = ("verify-title", "S2", B)
        self.assert_error("TITLE_MISMATCH", self.update, *verify, "다른 제목", "--evidence", "재조회", supervisor=self.new)
        with patch("sys.stdin.isatty", return_value=True), patch("sys.stdout.isatty", return_value=True):
            self.assert_error("STALE_OWNER", self.old.rename_session, "S2")
            self.new.rename_session("S2")
        self.remote.open_for_rename.assert_called_once_with(B, title)
        self.update(*verify, title, "--evidence", "Cloud 제목 재조회", supervisor=self.new)
        self.update(*attach, supervisor=self.new)
        self.assertEqual(self.new.snapshot()["workers"][1]["status"], "IDLE")

    def test_provision_unknown_retains_the_original_title_after_reconcile(self):
        self.prepare()
        title = "Content Foundry S2 - 20261229"
        self.remote.cloud_turn.return_value = None
        with patch("codex_cloud_supervisor.worker_title", return_value=title):
            self.assertEqual(self.old.provision("S2"), "UNKNOWN")
        self.store.enter(B)
        self.assert_error("RECONCILE_REQUIRED", self.new.provision, "S2")
        self.update("reconcile", "1", "applied", "--thread", B, "--evidence", "Cloud 세션 대조", supervisor=self.new)
        self.assertEqual(self.new.snapshot()["workers"][1]["title"]["expected"], title)
        self.remote.cloud_turn.assert_called_once()


if __name__ == "__main__":
    unittest.main()
