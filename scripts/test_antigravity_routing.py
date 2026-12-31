import json
import subprocess
import sys
import unittest
from pathlib import Path

from antigravity_routing import (
    detect_runtime,
    load_policy,
    parse_agy_models_output,
    recommend_builtin_orchestrator,
    route_role,
    route_task,
)


ROOT = Path(__file__).resolve().parents[1]

SAMPLE_AGY_MODELS = """
gemini-4-neon-high\tGemini Neon (High)
gemini-4-neon-xhigh\tGemini Neon (XHigh)
gemini-4-neon-medium\tGemini Neon (Medium)
gemini-4-neon-low\tGemini Neon (Low)
gemini-4-carbon-medium\tGemini Carbon (Medium)
gemini-4-carbon-high\tGemini Carbon (High)
gemini-4-carbon-low\tGemini Carbon (Low)
gemini-helium-high\tGemini Helium (High)
gemini-helium-xhigh\tGemini Helium (XHigh)
gemini-helium-medium\tGemini Helium (Medium)
gemini-helium-low\tGemini Helium (Low)
gemini-4-hydrogen-high\tGemini Hydrogen (High)
gemini-4-hydrogen-xhigh\tGemini Hydrogen (XHigh)
gemini-4-hydrogen-medium\tGemini Hydrogen (Medium)
gemini-4-hydrogen-low\tGemini Hydrogen (Low)
gemini-pro-orchestrator-neon\tOrchestrator (Neon)
gemini-pro-orchestrator\tOrchestrator (Carbon)
"""


class AntigravityRoutingTest(unittest.TestCase):
    def setUp(self):
        self.models = parse_agy_models_output(SAMPLE_AGY_MODELS)
        self.policy = load_policy()

    def test_runtime_detection_separates_remote_agents_from_remote_control_and_ssh(self):
        ra = detect_runtime({}, cli_flags=["--remote-agent"])
        self.assertEqual(ra["runtime_type"], "ANTIGRAVITY_REMOTE_AGENTS")
        self.assertTrue(ra["is_remote_agents"])

        rc = detect_runtime({}, cli_flags=["--remote-control"])
        self.assertEqual(rc["runtime_type"], "ANTIGRAVITY_REMOTE_CONTROL")
        self.assertFalse(rc["is_remote_agents"])

        ssh = detect_runtime({"SSH_CONNECTION": "1.2.3.4 22 5.6.7.8 54321", "AGY_SESSION_ID": "abc"})
        self.assertEqual(ssh["runtime_type"], "ANTIGRAVITY_SSH")
        self.assertFalse(ssh["is_remote_agents"])

        local = detect_runtime({"AGY_SESSION_ID": "abc"})
        self.assertEqual(local["runtime_type"], "ANTIGRAVITY_LOCAL")
        self.assertFalse(local["is_remote_agents"])

        unknown = detect_runtime({})
        self.assertEqual(unknown["runtime_type"], "UNKNOWN")

    def test_t0_to_t3_routing_profiles(self):
        t0 = route_task("T0", available_models=self.models, policy=self.policy)
        self.assertEqual(t0["effective_model"], "gemini-4-hydrogen-low")
        self.assertEqual(t0["verification_status"], "VERIFIED")

        t1 = route_task("T1", available_models=self.models, policy=self.policy)
        self.assertEqual(t1["effective_model"], "gemini-helium-medium")

        t2_risk = route_task("T2", risk_signals=2, available_models=self.models, policy=self.policy)
        self.assertEqual(t2_risk["effective_model"], "gemini-4-neon-high")

        t3_design = route_task("T3", phase="design", risk_signals=2, available_models=self.models, policy=self.policy)
        self.assertEqual(t3_design["effective_model"], "gemini-4-carbon-high")

        t3_core = route_task("T3", phase="core_impl", risk_signals=2, available_models=self.models, policy=self.policy)
        self.assertEqual(t3_core["effective_model"], "gemini-4-neon-high")

        t3_general = route_task("T3", phase="general_impl", risk_signals=0, available_models=self.models, policy=self.policy)
        self.assertEqual(t3_general["effective_model"], "gemini-helium-medium")

    def test_escalation_and_xhigh_approval_boundary(self):
        # Without reproduction evidence, no escalation
        no_ev = route_task("T3", phase="core_impl", repeat_failures=2, failure_evidence="",
                           available_models=self.models, policy=self.policy)
        self.assertFalse(no_ev["escalated"])
        self.assertEqual(no_ev["requested_model"], "gemini-4-neon-high")

        # With evidence but without approval, XHigh is blocked and marked APPROVAL_REQUIRED
        blocked = route_task("T3", phase="core_impl", repeat_failures=2, failure_evidence="CAS test failed twice",
                             xhigh_approved=False, available_models=self.models, policy=self.policy)
        self.assertTrue(blocked["xhigh_approval_required"])
        self.assertEqual(blocked["verification_status"], "APPROVAL_REQUIRED")
        self.assertEqual(blocked["requested_model"], "gemini-4-neon-high")

        # With explicit approval, Neon XHigh is permitted
        approved = route_task("T3", phase="core_impl", repeat_failures=2, failure_evidence="CAS test failed twice",
                              xhigh_approved=True, available_models=self.models, policy=self.policy)
        self.assertTrue(approved["escalated"])
        self.assertEqual(approved["effective_model"], "gemini-4-neon-xhigh")
        self.assertEqual(approved["verification_status"], "VERIFIED")

    def test_unsupported_model_and_hydrogen_fallback(self):
        # Missing Neon from runtime catalog -> rejected as UNSUPPORTED
        free_models = {"gemini-helium-low", "gemini-helium-medium"}
        rejected = route_task("T3", phase="core_impl", available_models=free_models, policy=self.policy)
        self.assertFalse(rejected["allowed"])
        self.assertEqual(rejected["verification_status"], "UNSUPPORTED")

        # Missing Hydrogen falls back cleanly to Helium Low
        t0_fallback = route_task("T0", available_models=free_models, policy=self.policy)
        self.assertTrue(t0_fallback["allowed"])
        self.assertEqual(t0_fallback["effective_model"], "gemini-helium-low")

    def test_recursive_subagent_blocked(self):
        blocked = route_task("T1", is_subagent=True, available_models=self.models, policy=self.policy)
        self.assertFalse(blocked["allowed"])
        self.assertEqual(blocked["reason"], "RECURSIVE_DELEGATION_FORBIDDEN")

    def test_role_routing_marks_unconfirmed_without_runtime_observation(self):
        r = route_role("architect", complexity="T3", available_models=self.models, policy=self.policy)
        self.assertEqual(r["requested_model"], "gemini-4-carbon-high")
        self.assertEqual(r["effective_model_tier"], "pro")
        self.assertIsNone(r["effective_model"])
        self.assertEqual(r["verification_status"], "UNCONFIRMED")

        exec_core = route_role("be-executor", complexity="T3", risk_signals=2, available_models=self.models, policy=self.policy)
        self.assertEqual(exec_core["requested_model"], "gemini-4-neon-high")
        self.assertEqual(exec_core["effective_model_tier"], "pro")

    def test_builtin_orchestrator_presets_and_account_limits(self):
        personal = recommend_builtin_orchestrator("complex_architecture", account_tier="personal", available_models=self.models)
        self.assertEqual(personal["preset_id"], "gemini-pro-orchestrator")
        self.assertTrue(personal["preset_available"])
        self.assertTrue(personal["custom_pairing_supported"])

        biz = recommend_builtin_orchestrator("general_composite", account_tier="business", available_models=self.models)
        self.assertEqual(biz["mode"], "PRESET_ONLY")
        self.assertFalse(biz["custom_pairing_supported"])

    def test_sync_idempotent_two_runs_and_protects_antigravity_and_codex_files(self):
        env_before = (ROOT / ".agents/environment.json").read_bytes()
        sup_before = (ROOT / ".agents/skills/cloud-supervisor/SKILL.md").read_bytes()
        for _ in range(2):
            res = subprocess.run(
                [sys.executable, "-B", "-X", "utf8", str(ROOT / "scripts/sync_codex_skills.py")],
                cwd=ROOT, capture_output=True, text=True, encoding="utf-8", check=False,
            )
            self.assertEqual(res.returncode, 0, res.stdout + res.stderr)
        check = subprocess.run(
            [sys.executable, "-B", "-X", "utf8", str(ROOT / "scripts/sync_codex_skills.py"), "--check"],
            cwd=ROOT, capture_output=True, text=True, encoding="utf-8", check=False,
        )
        self.assertEqual(check.returncode, 0, check.stdout + check.stderr)
        self.assertEqual(env_before, (ROOT / ".agents/environment.json").read_bytes())
        self.assertEqual(sup_before, (ROOT / ".agents/skills/cloud-supervisor/SKILL.md").read_bytes())

        # All 11 Antigravity custom subagent markdown files exist with valid official frontmatter only
        claude_roles = sorted(p.stem for p in (ROOT / ".claude/agents").glob("*.md"))
        ag_roles = sorted(p.stem for p in (ROOT / ".agents/agents").glob("*.md"))
        codex_roles = sorted(p.stem for p in (ROOT / ".codex/agents").glob("*.toml"))
        self.assertEqual(ag_roles, claude_roles)
        self.assertEqual(codex_roles, claude_roles)

        allowed_models = {"inherit", "flash", "pro"}
        for role in ag_roles:
            text = (ROOT / ".agents/agents" / f"{role}.md").read_text(encoding="utf-8")
            _, fm, _ = text.split("---\n", 2)
            self.assertNotIn("\neffort:", "\n" + fm)  # No invented unsupported frontmatter field
            self.assertIn("subagent: true", fm)
            self.assertIn("mainAgent: false", fm)
            model_lines = [l.split(": ", 1)[1].strip() for l in fm.splitlines() if l.startswith("model: ")]
            self.assertEqual(len(model_lines), 1)
            self.assertIn(model_lines[0], allowed_models)
            # Read-only roles must not have write_file/edit_file
            if role not in ("be-executor", "fe-implementer", "git-ops"):
                self.assertNotIn("write_file", fm)
                self.assertNotIn("edit_file", fm)
            # No subagent may spawn subagents recursively
            self.assertNotIn("invoke_subagent", fm)
            self.assertNotIn("define_subagent", fm)


if __name__ == "__main__":
    unittest.main()
