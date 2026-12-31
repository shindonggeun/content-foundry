import json
import tempfile
import time
import unittest
from pathlib import Path
from unittest.mock import Mock

from antigravity_cloud_supervisor import AntigravitySupervisor, agy_session_title
from cloud_supervisor_state import Store, SupervisorError, save
from codex_cloud_supervisor import Supervisor as CodexSupervisor, options as codex_options
from supervisor_provider_contract import EXCHANGE_FIELDS


A = "11111111-1111-4111-8111-111111111111"
B = "22222222-2222-4222-8222-222222222222"
W_CODEX = "33333333-3333-4333-8333-333333333333"
REPO = "shindonggeun/content-foundry"

NORMAL_USAGE_FIXTURE = {
    "status": "SUCCESS",
    "command": {
        "name": "usage",
        "data": {
            "groups": [
                {
                    "name": "Gemini Models",
                    "description": "Models within this group: Gemini Neon, Gemini Carbon, Gemini Helium, Gemini Hydrogen",
                    "buckets": [
                        {"id": "gemini-weekly", "window": "weekly", "remaining_fraction": 0.90, "reset_time": "2027-01-07T05:32:35Z"},
                        {"id": "gemini-5h", "window": "5h", "remaining_fraction": 0.85, "reset_time": "2026-12-31T10:32:35Z"},
                    ],
                }
            ]
        },
    },
}


class AntigravityCloudSupervisorTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory(prefix="agy-supervisor-")
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name).resolve() / "state"
        self.store = Store(self.root)
        self.sup = AntigravitySupervisor(self.store, REPO, Path(self.temp.name), A)
        self.sup_b = AntigravitySupervisor(self.store, REPO, Path(self.temp.name), B)

    def assert_error(self, code, fn, *args, **kwargs):
        with self.assertRaises(SupervisorError) as ctx:
            fn(*args, **kwargs)
        self.assertEqual(ctx.exception.code, code)

    def _setup_ready_slot(self, slot="S1", session_id="remote-conv-1", env_version="envhash1"):
        self.store.enter(A)
        self.sup.register_project(
            project_id="proj-cf",
            project_name="Content Foundry",
            repository=REPO,
            evidence="verified in /projects",
        )
        self.sup.refresh_usage(NORMAL_USAGE_FIXTURE)
        self.sup.register_slot(
            slot,
            session_id=session_id,
            runtime_type="ANTIGRAVITY_REMOTE_AGENTS",
            project_id="proj-cf",
            evidence="opened remote session",
        )
        self.sup.verify_slot(
            slot,
            repository=REPO,
            branch="main",
            checkout_clean=True,
            required_runtimes_ok=True,
            core_skills_ready=True,
            environment_version=env_version,
            effective_model="gemini-helium-medium",
            effective_effort="medium",
            evidence="verify-environment.sh passed",
        )

    def test_blocks_unsupported_headless_remote_print(self):
        self._setup_ready_slot()
        self.assert_error(
            "HEADLESS_REMOTE_UNSUPPORTED",
            self.sup.prepare_dispatch,
            issue=318,
            branch="feat/infra/318-agy-supervisor",
            paths=["scripts/antigravity_cloud_supervisor.py"],
            attempt_headless=True,
        )

    def test_blocks_wrong_remote_project_and_default_fallback(self):
        self.store.enter(A)
        self.assert_error(
            "PROJECT_MISMATCH",
            self.sup.register_project,
            project_id="proj-other",
            project_name="Other Repo",
            repository="someone/other-repo",
            evidence="wrong repo",
        )
        self.assert_error(
            "DEFAULT_PROJECT_FALLBACK",
            self.sup.register_project,
            project_id="proj-default",
            project_name="CLI Project (myhost)",
            repository=REPO,
            is_default_fallback=True,
            evidence="fallback",
        )

    def test_blocks_non_remote_agents_runtime(self):
        self.store.enter(A)
        self.sup.register_project(project_id="proj-cf", project_name="Content Foundry", repository=REPO, evidence="ok")
        for rt in ("ANTIGRAVITY_LOCAL", "ANTIGRAVITY_REMOTE_CONTROL", "ANTIGRAVITY_SSH"):
            self.assert_error(
                "RUNTIME_NOT_REMOTE_AGENTS",
                self.sup.register_slot,
                "S1",
                session_id="conv-x",
                runtime_type=rt,
                project_id="proj-cf",
                evidence="bad runtime",
            )

    def test_blocks_unverified_environment_and_busy_session(self):
        self.store.enter(A)
        self.sup.register_project(project_id="proj-cf", project_name="Content Foundry", repository=REPO, evidence="ok")
        self.sup.refresh_usage(NORMAL_USAGE_FIXTURE)
        self.sup.register_slot("S1", session_id="conv-1", runtime_type="ANTIGRAVITY_REMOTE_AGENTS",
                               project_id="proj-cf", evidence="unverified")
        self.assert_error(
            "ENVIRONMENT_UNVERIFIED",
            self.sup.prepare_dispatch,
            issue=318,
            branch="feat/infra/318-test",
            paths=["scripts/a.py"],
        )

        # Verify S1, dispatch once -> becomes WORKING -> second dispatch to S1 blocked
        self.sup.verify_slot("S1", repository=REPO, branch="main", checkout_clean=True,
                             required_runtimes_ok=True, core_skills_ready=True,
                             environment_version="v1", evidence="ok")
        res = self.sup.prepare_dispatch(issue=318, branch="feat/infra/318-test", paths=["scripts/a.py"])
        self.assertEqual(res["slot_id"], "S1")
        self.assertEqual(res["delivery_mode"], "MANUAL_REQUIRED")
        self.assert_error(
            "SLOT_OCCUPIED",
            self.sup.prepare_dispatch,
            issue=319,
            branch="feat/infra/319-test",
            paths=["scripts/b.py"],
            slot="S1",
        )

    def test_blocks_duplicate_issue_and_overlapping_paths_across_codex_and_antigravity(self):
        self._setup_ready_slot()
        # Codex supervisor assigns issue #500 on backend/apps/api/
        codex_remote = Mock(repo=REPO)
        codex_remote.cloud_turn.return_value = W_CODEX
        codex = CodexSupervisor(self.store, codex_remote, A)
        codex.update(codex_options(["environment", "env-1", "rev-1", "--name", "CF", "--evidence", "ok"])[1])
        codex.update(codex_options(["plugins-verify", "passed", "--evidence", "ok"])[1])
        codex.update(codex_options(["attach", "S1", W_CODEX, "env-1", "rev-1", "--evidence", "ok"])[1])
        codex.update(codex_options(["enqueue", "500", "feat/be/500-api", "backend/apps/api"])[1])
        codex.update(codex_options(["resume", "--evidence", "ok"])[1])
        self.assertEqual(codex.tick("assign"), "SUBMITTED")

        # Antigravity MUST reject same issue #500
        self.assert_error(
            "ISSUE_ALREADY_ASSIGNED",
            self.sup.prepare_dispatch,
            issue=500,
            branch="feat/be/500-dup",
            paths=["scripts/other.py"],
        )
        # Antigravity MUST reject overlapping path backend/apps/api/sub.kt
        self.assert_error(
            "PATH_CONFLICT",
            self.sup.prepare_dispatch,
            issue=501,
            branch="feat/be/501-conflict",
            paths=["backend/apps/api/sub.kt"],
        )

    def test_handoff_contention_and_stale_owner_rejected(self):
        self._setup_ready_slot()
        # B takes over authority -> generation increments -> A becomes STALE_OWNER
        self.assertEqual(self.store.enter(B), "takeover")
        self.assert_error(
            "STALE_OWNER",
            self.sup.prepare_dispatch,
            issue=318,
            branch="feat/infra/318-stale",
            paths=["scripts/x.py"],
        )

    def test_uncertain_response_becomes_unknown_and_blocks_duplicate_submit(self):
        self._setup_ready_slot()
        prepared = self.sup.prepare_dispatch(
            issue=318,
            branch="feat/infra/318-lost",
            paths=["scripts/x.py"],
        )
        self.sup.confirm_dispatch(prepared["effect_id"], result="uncertain", evidence="network disconnect")
        snap = self.sup.snapshot()
        self.assertEqual(snap["slots"]["S1"]["status"], "UNKNOWN")
        self.assertEqual(snap["jobs"][0]["state"], "UNKNOWN")
        # Duplicate issue blocked until reconciled
        self.assert_error(
            "ISSUE_ALREADY_ASSIGNED",
            self.sup.prepare_dispatch,
            issue=318,
            branch="feat/infra/318-lost-2",
            paths=["scripts/y.py"],
        )

    def test_environment_invalidation_preserves_working_slot_and_invalidates_ready_slot(self):
        self._setup_ready_slot("S1", "conv-1", env_version="v1")
        self.sup.register_slot("S2", session_id="conv-2", runtime_type="ANTIGRAVITY_REMOTE_AGENTS",
                               project_id="proj-cf", evidence="ok")
        self.sup.verify_slot("S2", repository=REPO, branch="main", checkout_clean=True,
                             required_runtimes_ok=True, core_skills_ready=True,
                             environment_version="v1", evidence="ok")
        # S1 starts working, S2 stays READY
        self.sup.prepare_dispatch(issue=318, branch="feat/infra/318-a", paths=["scripts/a.py"], slot="S1")

        inv = self.sup.invalidate_environment("v2")
        self.assertEqual(inv["invalidated_slots"], ["S2"])
        self.assertEqual(inv["preserved_working_slots"], ["S1"])
        snap = self.sup.snapshot()
        self.assertEqual(snap["slots"]["S1"]["status"], "WORKING")
        self.assertEqual(snap["slots"]["S2"]["status"], "VERIFY_REQUIRED")

    def test_concurrent_codex_scheduler_blocks_scheduled_antigravity_dispatch(self):
        self._setup_ready_slot()
        with self.store.connect() as db:
            save(db, "runner", {"pid": 99999, "heartbeat": time.time()})
        self.assert_error(
            "CONCURRENT_PROVIDER_SCHEDULE_BLOCKED",
            self.sup.prepare_dispatch,
            issue=318,
            branch="feat/infra/318-sched",
            paths=["scripts/a.py"],
            scheduled=True,
        )

    def test_delta_only_reporting_and_global_exchange_fields(self):
        self._setup_ready_slot()
        first = self.sup.format_report(only_if_changed=True)
        self.assertTrue(first["changed"])
        self.assertIn("| AGY S1 | Antigravity |", first["markdown"])

        second = self.sup.format_report(only_if_changed=True)
        self.assertFalse(second["changed"])
        self.assertEqual(second["message"], "변화 없음")

        snap = self.sup.snapshot()
        self.assertEqual(len(snap["exchange_records"]), 1)
        record = snap["exchange_records"][0]
        for field in EXCHANGE_FIELDS:
            self.assertIn(field, record)
        self.assertTrue(agy_session_title("S1").startswith("Content Foundry AGY S1 - "))

    def test_review_fixes_codex_isolation_complete_guard_staleness_and_shell_safety(self):
        self._setup_ready_slot("S1", "conv-1", env_version="v1")
        self.sup.register_slot("S2", session_id="conv-2", runtime_type="ANTIGRAVITY_REMOTE_AGENTS",
                               project_id="proj-cf", evidence="ok")
        self.sup.verify_slot("S2", repository=REPO, branch="main", checkout_clean=True,
                             required_runtimes_ok=True, core_skills_ready=True,
                             environment_version="v1", evidence="ok")

        # M4: shell injection characters rejected in project_name / session_id
        self.assert_error(
            "IDENTIFIER_INVALID",
            self.sup.register_project,
            project_id="proj-bad",
            project_name='Content"; rm -rf / #',
            repository=REPO,
            evidence="bad",
        )
        self.assert_error(
            "IDENTIFIER_INVALID",
            self.sup.register_slot,
            "S3",
            session_id="conv$(whoami)",
            runtime_type="ANTIGRAVITY_REMOTE_AGENTS",
            project_id="proj-cf",
            evidence="bad",
        )

        # H1: AGY dispatch stays isolated from Codex `job` table so Codex watch_prs never desyncs AGY slots
        prepared = self.sup.prepare_dispatch(issue=318, branch="feat/infra/318-iso", paths=["scripts/a.py"], slot="S1")
        with self.store.connect(read_only=True) as db:
            self.assertEqual(db.execute("SELECT COUNT(*) FROM job WHERE issue=318").fetchone()[0], 0)

        # M1: complete_slot blocked while agy_dispatch is still IN_FLIGHT, and rejects mismatched issue
        self.assert_error("RECONCILE_REQUIRED", self.sup.complete_slot, "S1", issue=318, result="done", evidence="early")
        self.sup.confirm_dispatch(prepared["effect_id"], result="submitted", evidence="accepted")
        self.assert_error("ISSUE_SLOT_MISMATCH", self.sup.complete_slot, "S1", issue=999, result="done", evidence="wrong")
        done = self.sup.complete_slot("S1", issue=318, result="done", evidence="PR merged")
        self.assertEqual(done["status"], "VERIFY_REQUIRED")

        # M3: stale stored usage drops to UNKNOWN (cap 1) at dispatch time; UNKNOWN slot counts against cap
        self.sup.verify_slot("S1", repository=REPO, branch="main", checkout_clean=True,
                             required_runtimes_ok=True, core_skills_ready=True,
                             environment_version="v1", evidence="re-verified")
        self.sup.refresh_usage(NORMAL_USAGE_FIXTURE, now=time.time() - 3600)
        p1 = self.sup.prepare_dispatch(issue=319, branch="feat/infra/319-one", paths=["scripts/c.py"], slot="S1")
        self.sup.confirm_dispatch(p1["effect_id"], result="uncertain", evidence="timeout")
        # S1 is now UNKNOWN and usage is stale (UNKNOWN cap=1) -> S2 blocked by CONCURRENCY_LIMIT_REACHED
        self.assert_error(
            "CONCURRENCY_LIMIT_REACHED",
            self.sup.prepare_dispatch,
            issue=320,
            branch="feat/infra/320-two",
            paths=["scripts/d.py"],
            slot="S2",
        )

        # M5: unauthorized session cannot mutate report digest with only_if_changed=True
        self.assert_error("STALE_OWNER", self.sup_b.format_report, only_if_changed=True)


if __name__ == "__main__":
    unittest.main()
