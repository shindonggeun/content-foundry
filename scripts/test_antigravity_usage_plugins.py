import json
import unittest

from antigravity_plugins import classify_plugins
from antigravity_usage_policy import (
    AntigravityConcurrencyPolicy,
    evaluate_dispatch_guard,
    evaluate_usage_mode,
    parse_usage_json,
)


def make_usage_payload(rem_5h=0.80, rem_weekly=0.75, *, include_weekly=True, include_5h=True):
    buckets = []
    if include_weekly:
        buckets.append({
            "id": "gemini-weekly",
            "window": "weekly",
            "remaining_fraction": rem_weekly,
            "reset_time": "2027-01-07T05:32:35Z",
        })
    if include_5h:
        buckets.append({
            "id": "gemini-5h",
            "window": "5h",
            "remaining_fraction": rem_5h,
            "reset_time": "2026-12-31T10:32:35Z",
        })
    return {
        "status": "SUCCESS",
        "command": {
            "name": "usage",
            "data": {
                "groups": [
                    {
                        "name": "Gemini Models",
                        "description": "Models within this group: Gemini Neon, Gemini Carbon, Gemini Helium, Gemini Hydrogen, Orchestrator (Neon), Orchestrator (Carbon)",
                        "buckets": buckets,
                    }
                ]
            },
        },
    }


class AntigravityUsagePolicyTest(unittest.TestCase):
    def test_threshold_boundaries_exact(self):
        # > 40% NORMAL, > 15%..<=40% CONSERVE, <= 15% CRITICAL
        self.assertEqual(evaluate_usage_mode(0.401, 0.90)[0], "NORMAL")
        self.assertEqual(evaluate_usage_mode(0.40, 0.90)[0], "CONSERVE")
        self.assertEqual(evaluate_usage_mode(0.151, 0.90)[0], "CONSERVE")
        self.assertEqual(evaluate_usage_mode(0.15, 0.90)[0], "CRITICAL")
        self.assertEqual(evaluate_usage_mode(0.90, 0.14)[0], "CRITICAL")  # lowest of 5h & weekly wins
        self.assertEqual(evaluate_usage_mode(None, None)[0], "UNKNOWN")

    def test_missing_weekly_uses_confirmed_5h_and_records_missing_bucket(self):
        parsed = parse_usage_json(make_usage_payload(rem_5h=0.65, include_weekly=False), now=1000.0, observed_at=1000.0)
        self.assertEqual(parsed["mode"], "NORMAL")
        self.assertEqual(parsed["remaining_5h"], 0.65)
        self.assertIsNone(parsed["remaining_weekly"])
        self.assertEqual(parsed["missing_buckets"], ["weekly"])
        self.assertIn("Gemini Neon", parsed["shared_group_models"])

    def test_fetch_failure_and_stale_observation_preserve_previous_and_return_unknown(self):
        prev = parse_usage_json(make_usage_payload(rem_5h=0.80, rem_weekly=0.80), now=1000.0, observed_at=1000.0)
        failed = parse_usage_json(None, now=1200.0, previous_observation=prev)
        self.assertEqual(failed["mode"], "UNKNOWN")
        self.assertEqual(failed["reason"], "USAGE_FETCH_FAILED")
        self.assertEqual(failed["previous_observation"]["remaining_5h"], 0.80)

        stale = parse_usage_json(make_usage_payload(rem_5h=0.80, rem_weekly=0.80), now=3000.0, observed_at=1000.0)
        self.assertEqual(stale["mode"], "UNKNOWN")
        self.assertTrue(stale["stale"])
        self.assertEqual(stale["previous_observation"]["remaining_5h"], 0.80)

        # M2: Repeated refreshes keep previous_observation flat (no unbounded nesting)
        cur = prev
        for step in range(5):
            cur = parse_usage_json(None if step % 2 else make_usage_payload(rem_5h=0.70, rem_weekly=0.70),
                                   now=1100.0 + step, observed_at=1100.0 + step, previous_observation=cur)
        self.assertIsNotNone(cur["previous_observation"])
        self.assertNotIn("previous_observation", cur["previous_observation"])

        # L4: Non-dict JSON and NaN values fail closed to UNKNOWN
        self.assertEqual(parse_usage_json("[]", now=1000.0)["mode"], "UNKNOWN")
        self.assertEqual(parse_usage_json({"command": "bad"}, now=1000.0)["mode"], "UNKNOWN")
        self.assertEqual(evaluate_usage_mode(float("nan"), 0.8)[0], "NORMAL")
        self.assertEqual(parse_usage_json(make_usage_payload(rem_5h=float("nan"), rem_weekly=float("nan")), now=1000.0)["mode"], "UNKNOWN")

    def test_concurrency_caps_burst_and_high_tier_limit(self):
        policy = AntigravityConcurrencyPolicy()
        normal_high = parse_usage_json(make_usage_payload(rem_5h=0.85, rem_weekly=0.80), now=1000.0, observed_at=1000.0)
        active_two = [
            {"status": "WORKING", "requested_model": "gemini-helium-medium"},
            {"status": "WORKING", "requested_model": "gemini-helium-medium"},
        ]
        # Default cap is 2
        blocked_default = evaluate_dispatch_guard(normal_high, active_two, requested_model="gemini-helium-medium",
                                                  policy=policy, allow_burst=False, now=1000.0)
        self.assertFalse(blocked_default["allowed"])
        self.assertEqual(blocked_default["code"], "CONCURRENCY_LIMIT_REACHED")

        # Burst cap allows 3 when remaining >= 60%
        allowed_burst = evaluate_dispatch_guard(normal_high, active_two, requested_model="gemini-helium-medium",
                                                policy=policy, allow_burst=True, now=1000.0)
        self.assertTrue(allowed_burst["allowed"])
        self.assertEqual(allowed_burst["cap"], 3)

        # Carbon High + Neon High combined max = 1
        active_one_carbon = [{"status": "WORKING", "requested_model": "gemini-4-carbon-high"}]
        blocked_neon = evaluate_dispatch_guard(normal_high, active_one_carbon, requested_model="gemini-4-neon-high",
                                               policy=policy, now=1000.0)
        self.assertFalse(blocked_neon["allowed"])
        self.assertEqual(blocked_neon["code"], "HIGH_TIER_CONCURRENCY_LIMIT")

        # Helium still allowed alongside 1 Carbon High
        allowed_helium = evaluate_dispatch_guard(normal_high, active_one_carbon, requested_model="gemini-helium-medium",
                                                 policy=policy, now=1000.0)
        self.assertTrue(allowed_helium["allowed"])

    def test_critical_holds_new_work_without_killing_active_or_falling_back_local(self):
        critical = parse_usage_json(make_usage_payload(rem_5h=0.10, rem_weekly=0.50), now=1000.0, observed_at=1000.0)
        res = evaluate_dispatch_guard(critical, [{"status": "WORKING", "requested_model": "gemini-helium-medium"}],
                                      requested_model="gemini-helium-low", now=1000.0)
        self.assertFalse(res["allowed"])
        self.assertEqual(res["code"], "QUOTA_CRITICAL_HOLD")
        self.assertFalse(res["interrupt_active_jobs"])
        self.assertFalse(res["fallback_to_local_worker"])
        self.assertTrue(res["suggest_provider_handoff"])

    def test_xhigh_and_paid_credits_require_explicit_approval(self):
        normal = parse_usage_json(make_usage_payload(rem_5h=0.80, rem_weekly=0.80), now=1000.0, observed_at=1000.0)
        xhigh_denied = evaluate_dispatch_guard(normal, [], requested_model="gemini-4-neon-xhigh", xhigh_approved=False, now=1000.0)
        self.assertFalse(xhigh_denied["allowed"])
        self.assertEqual(xhigh_denied["code"], "XHIGH_APPROVAL_REQUIRED")

        paid_denied = evaluate_dispatch_guard(normal, [], requested_model="gemini-helium-medium",
                                              paid_credits_required=True, paid_credits_approved=False, now=1000.0)
        self.assertFalse(paid_denied["allowed"])
        self.assertEqual(paid_denied["code"], "PAID_CREDITS_APPROVAL_REQUIRED")

    def test_conserve_mode_preserves_essential_security_review(self):
        conserve = parse_usage_json(make_usage_payload(rem_5h=0.30, rem_weekly=0.50), now=1000.0, observed_at=1000.0)
        sec = evaluate_dispatch_guard(
            conserve, [], requested_model="gemini-4-neon-high",
            is_essential_security_or_integrity_review=True,
            now=1000.0,
        )
        self.assertTrue(sec["allowed"])
        self.assertEqual(sec["recommended_model"], "gemini-4-neon-high")
        self.assertIn("강제 하향하지 않습니다", sec["note"])


class AntigravityPluginsTest(unittest.TestCase):
    def test_local_install_never_marks_remote_verified_and_optional_never_blocks(self):
        local_plugins = json.dumps([
            {"name": "context7", "enabled": True, "version": "1.0.1", "source": "antigravity-plugins-partners"},
            {"name": "tokeneconomizer", "enabled": True, "version": "0.1.0", "source": "antigravity"},
        ])
        local_mcp = (
            "NAME          TYPE   STATUS   COMMAND/URL\n"
            "context-mode  stdio  enabled  npx -y context-mode@1.0.169\n"
        )
        report = classify_plugins(local_plugins_json=local_plugins, local_mcp_text=local_mcp)
        self.assertFalse(report["blocks_general_dispatch"])

        # Local vs Remote strictly separated
        self.assertEqual(report["plugins"]["context7"]["local_status"], "ENABLED")
        self.assertEqual(report["plugins"]["context7"]["remote_status"], "UNCONFIRMED")
        self.assertEqual(report["plugins"]["github"]["remote_status"], "MANUAL_REQUIRED")
        self.assertEqual(report["plugins"]["context-mode"]["local_status"], "ENABLED")
        self.assertEqual(report["plugins"]["context-mode"]["remote_status"], "UNSUPPORTED")
        self.assertEqual(report["plugins"]["tokeneconomizer"]["local_status"], "ENABLED")
        self.assertEqual(report["plugins"]["tokeneconomizer"]["remote_status"], "EXPERIMENTAL")
        self.assertFalse(report["hook_conflicts"]["has_direct_event_collision"])

        # Only explicit remote MCP call evidence elevates remote_status to VERIFIED
        verified = classify_plugins(
            local_plugins_json=local_plugins,
            local_mcp_text=local_mcp,
            remote_evidence={"context7": {"mcp_call_verified": True, "persists_in_new_remote_session": True}},
        )
        self.assertEqual(verified["plugins"]["context7"]["remote_status"], "VERIFIED")


if __name__ == "__main__":
    unittest.main()
