#!/usr/bin/env python3
"""Antigravity usage parsing, quota operating modes, and concurrency limits."""

from __future__ import annotations

import json
import math
import time
from dataclasses import asdict, dataclass
from datetime import datetime, timezone

from supervisor_provider_contract import USAGE_MODES, utc_now_iso


DEFAULT_THRESHOLDS = {
    "normal_gt": 0.40,    # > 40%
    "conserve_gt": 0.15,  # > 15% and <= 40%
    # <= 15% -> CRITICAL
}

HIGH_TIER_MODELS = {
    "gemini-4-carbon-high",
    "gemini-4-neon-high",
    "gemini-4-neon-xhigh",
}


@dataclass(frozen=True)
class AntigravityConcurrencyPolicy:
    registered_slots_max: int = 10
    default_concurrent_remote_agents: int = 2
    max_concurrent_remote_agents: int = 3
    burst_min_remaining: float = 0.60
    max_high_tier_concurrent: int = 1
    max_subagents_per_session: int = 2
    forbid_recursive_agents: bool = True
    auto_xhigh: bool = False
    allow_paid_credits: bool = False
    stale_after_seconds: int = 900
    normal_gt: float = 0.40
    conserve_gt: float = 0.15

    def to_dict(self) -> dict:
        return asdict(self)


def _clamp_fraction(value) -> float | None:
    if isinstance(value, bool) or not isinstance(value, (int, float)):
        return None
    if not math.isfinite(value) or value < 0 or value > 1.0:
        return None
    return float(value)


def _flatten_previous_observation(previous: dict | None) -> dict | None:
    if not isinstance(previous, dict):
        return None
    # Keep last confirmed reading flat so nested previous_observation never grows unboundedly.
    if previous.get("mode") == "UNKNOWN" and isinstance(previous.get("previous_observation"), dict):
        previous = previous["previous_observation"]
    if previous.get("remaining_5h") is None and previous.get("remaining_weekly") is None:
        return None
    return {
        "mode": previous.get("mode"),
        "remaining_5h": previous.get("remaining_5h"),
        "remaining_weekly": previous.get("remaining_weekly"),
        "reset_5h": previous.get("reset_5h"),
        "reset_weekly": previous.get("reset_weekly"),
        "observed_at": previous.get("observed_at"),
    }


def apply_staleness(usage_state: dict | None, *, now: float | None = None,
                    policy: AntigravityConcurrencyPolicy | None = None) -> dict:
    """Re-evaluate staleness of a stored usage observation at dispatch time."""
    policy = policy or AntigravityConcurrencyPolicy()
    if not isinstance(usage_state, dict):
        return {"mode": "UNKNOWN", "reason": "USAGE_UNSET", "stale": False, "previous_observation": None}
    if usage_state.get("mode") == "UNKNOWN":
        return usage_state
    obs_epoch = usage_state.get("observed_epoch")
    now_ts = time.time() if now is None else float(now)
    if not isinstance(obs_epoch, (int, float)) or (now_ts - float(obs_epoch)) > policy.stale_after_seconds:
        return {
            **usage_state,
            "mode": "UNKNOWN",
            "reason": "STALE_OBSERVATION",
            "stale": True,
            "remaining_5h": None,
            "remaining_weekly": None,
            "min_remaining": None,
            "previous_observation": _flatten_previous_observation(usage_state),
        }
    return usage_state


def evaluate_usage_mode(
    remaining_5h: float | None,
    remaining_weekly: float | None,
    *,
    normal_gt: float = 0.40,
    conserve_gt: float = 0.15,
    stale: bool = False,
) -> tuple[str, float | None]:
    if stale:
        return "UNKNOWN", None
    values = [float(v) for v in (remaining_5h, remaining_weekly)
              if not isinstance(v, bool) and isinstance(v, (int, float)) and math.isfinite(v)]
    if not values:
        return "UNKNOWN", None
    lowest = min(values)
    if lowest > normal_gt:
        return "NORMAL", lowest
    if lowest > conserve_gt:
        return "CONSERVE", lowest
    return "CRITICAL", lowest


def parse_usage_json(
    raw_output: str | dict | None,
    *,
    group_name: str = "Gemini Models",
    observed_at: float | None = None,
    now: float | None = None,
    policy: AntigravityConcurrencyPolicy | None = None,
    previous_observation: dict | None = None,
) -> dict:
    """Parse real `agy usage --json` output without fabricating missing limits or model multipliers."""
    policy = policy or AntigravityConcurrencyPolicy()
    now_ts = time.time() if now is None else float(now)
    obs_ts = now_ts if observed_at is None else float(observed_at)
    obs_iso = datetime.fromtimestamp(obs_ts, timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")

    flat_prev = _flatten_previous_observation(previous_observation)

    def unknown_result(reason: str) -> dict:
        return {
            "mode": "UNKNOWN",
            "reason": reason,
            "model_group": group_name,
            "shared_group_models": None,
            "remaining_5h": None,
            "remaining_weekly": None,
            "min_remaining": None,
            "reset_5h": None,
            "reset_weekly": None,
            "observed_at": obs_iso,
            "observed_epoch": obs_ts,
            "stale": reason == "STALE_OBSERVATION",
            "previous_observation": flat_prev,
            "confirmed_buckets": [],
            "missing_buckets": ["5h", "weekly"],
        }

    if raw_output is None or (isinstance(raw_output, str) and not raw_output.strip()):
        return unknown_result("USAGE_FETCH_FAILED")

    if isinstance(raw_output, str):
        try:
            payload = json.loads(raw_output)
        except ValueError:
            return unknown_result("USAGE_JSON_INVALID")
    elif isinstance(raw_output, dict):
        payload = raw_output
    else:
        return unknown_result("USAGE_JSON_INVALID")

    if not isinstance(payload, dict):
        return unknown_result("USAGE_JSON_INVALID")

    if payload.get("status") not in (None, "SUCCESS"):
        return unknown_result(f"USAGE_STATUS_{payload.get('status')}")

    cmd_obj = payload.get("command")
    data_obj = cmd_obj.get("data") if isinstance(cmd_obj, dict) else None
    groups = data_obj.get("groups") if isinstance(data_obj, dict) else None
    if not isinstance(groups, list) or not groups:
        return unknown_result("USAGE_GROUPS_MISSING")

    target = next((g for g in groups if isinstance(g, dict) and g.get("name") == group_name), None)
    if target is None:
        return unknown_result("TARGET_MODEL_GROUP_MISSING")

    buckets = target.get("buckets")
    if not isinstance(buckets, list):
        return unknown_result("USAGE_BUCKETS_MISSING")

    rem_5h = None
    rem_weekly = None
    reset_5h = None
    reset_weekly = None
    confirmed = []

    for bucket in buckets:
        if not isinstance(bucket, dict):
            continue
        window = bucket.get("window")
        frac = _clamp_fraction(bucket.get("remaining_fraction"))
        reset = bucket.get("reset_time") if isinstance(bucket.get("reset_time"), str) else None
        if window == "5h" and frac is not None:
            rem_5h = frac
            reset_5h = reset
            confirmed.append("5h")
        elif window == "weekly" and frac is not None:
            rem_weekly = frac
            reset_weekly = reset
            confirmed.append("weekly")

    missing = [w for w in ("5h", "weekly") if w not in confirmed]
    is_stale = (now_ts - obs_ts) > policy.stale_after_seconds
    mode, lowest = evaluate_usage_mode(
        rem_5h,
        rem_weekly,
        normal_gt=policy.normal_gt,
        conserve_gt=policy.conserve_gt,
        stale=is_stale,
    )
    if is_stale:
        res = unknown_result("STALE_OBSERVATION")
        res["previous_observation"] = flat_prev or {
            "mode": evaluate_usage_mode(rem_5h, rem_weekly, normal_gt=policy.normal_gt, conserve_gt=policy.conserve_gt)[0],
            "remaining_5h": rem_5h,
            "remaining_weekly": rem_weekly,
            "reset_5h": reset_5h,
            "reset_weekly": reset_weekly,
            "observed_at": obs_iso,
        }
        return res

    if mode == "UNKNOWN":
        return unknown_result("NO_VALID_REMAINING_FRACTION")

    return {
        "mode": mode,
        "reason": "OK" if not missing else f"PARTIAL_MISSING_{'_'.join(missing).upper()}",
        "model_group": target.get("name"),
        "shared_group_models": target.get("description"),
        "remaining_5h": rem_5h,
        "remaining_weekly": rem_weekly,
        "min_remaining": lowest,
        "reset_5h": reset_5h,
        "reset_weekly": reset_weekly,
        "observed_at": obs_iso,
        "observed_epoch": obs_ts,
        "stale": False,
        "previous_observation": flat_prev,
        "confirmed_buckets": confirmed,
        "missing_buckets": missing,
    }


def effective_concurrency_cap(usage_state: dict, policy: AntigravityConcurrencyPolicy, *, allow_burst: bool = False) -> int:
    mode = (usage_state or {}).get("mode", "UNKNOWN")
    if mode not in USAGE_MODES:
        mode = "UNKNOWN"
    if mode == "CRITICAL":
        return 0
    if mode in ("CONSERVE", "UNKNOWN"):
        return min(1, policy.default_concurrent_remote_agents)
    # NORMAL
    min_rem = usage_state.get("min_remaining")
    if allow_burst and isinstance(min_rem, (int, float)) and min_rem >= policy.burst_min_remaining:
        return policy.max_concurrent_remote_agents
    return policy.default_concurrent_remote_agents


def is_high_tier_model(model_id: str | None) -> bool:
    return bool(model_id and model_id in HIGH_TIER_MODELS)


def evaluate_dispatch_guard(
    usage_state: dict,
    active_sessions: list[dict],
    *,
    requested_model: str | None,
    policy: AntigravityConcurrencyPolicy | None = None,
    allow_burst: bool = False,
    xhigh_approved: bool = False,
    paid_credits_required: bool = False,
    paid_credits_approved: bool = False,
    is_essential_security_or_integrity_review: bool = False,
    now: float | None = None,
) -> dict:
    """Decide whether a new Antigravity Remote Agent dispatch is allowed under quota & concurrency policy."""
    policy = policy or AntigravityConcurrencyPolicy()
    usage_state = apply_staleness(usage_state, now=now, policy=policy)
    mode = (usage_state or {}).get("mode", "UNKNOWN")
    # Count both WORKING and UNKNOWN sessions because an UNKNOWN remote turn may still be active.
    working = [s for s in active_sessions if s.get("status") in ("WORKING", "UNKNOWN")]
    active_count = len(working)
    active_high_tier = sum(
        1 for s in working if is_high_tier_model(s.get("effective_model") or s.get("requested_model"))
    )

    if requested_model and requested_model.endswith("-xhigh") and not (policy.auto_xhigh or xhigh_approved):
        return {
            "allowed": False,
            "code": "XHIGH_APPROVAL_REQUIRED",
            "mode": mode,
            "active_count": active_count,
            "cap": effective_concurrency_cap(usage_state, policy, allow_burst=allow_burst),
            "interrupt_active_jobs": False,
            "fallback_to_local_worker": False,
            "message": "XHigh 추론은 기본 비활성화입니다. 사용자 승인 후 실행하세요.",
        }

    if paid_credits_required and not (policy.allow_paid_credits or paid_credits_approved):
        return {
            "allowed": False,
            "code": "PAID_CREDITS_APPROVAL_REQUIRED",
            "mode": mode,
            "active_count": active_count,
            "cap": effective_concurrency_cap(usage_state, policy, allow_burst=allow_burst),
            "interrupt_active_jobs": False,
            "fallback_to_local_worker": False,
            "message": "추가 유료 AI 크레딧 소비는 사용자 승인 없이 자동 실행하지 않습니다.",
        }

    cap = effective_concurrency_cap(usage_state, policy, allow_burst=allow_burst)
    if mode == "CRITICAL":
        return {
            "allowed": False,
            "code": "QUOTA_CRITICAL_HOLD",
            "mode": mode,
            "active_count": active_count,
            "cap": 0,
            "interrupt_active_jobs": False,  # Never forcibly kill in-progress work
            "fallback_to_local_worker": False,  # Cloud-Only policy
            "suggest_provider_handoff": True,
            "message": "사용량 CRITICAL(15% 이하): 신규 배정을 보류합니다. 진행 중인 작업은 안전하게 완료/체크포인트 처리하세요.",
        }

    if active_count >= cap:
        return {
            "allowed": False,
            "code": "CONCURRENCY_LIMIT_REACHED",
            "mode": mode,
            "active_count": active_count,
            "cap": cap,
            "interrupt_active_jobs": False,
            "fallback_to_local_worker": False,
            "message": f"동시 Remote Agents 상한({cap}개, 모드={mode})에 도달했습니다.",
        }

    if is_high_tier_model(requested_model) and active_high_tier >= policy.max_high_tier_concurrent:
        return {
            "allowed": False,
            "code": "HIGH_TIER_CONCURRENCY_LIMIT",
            "mode": mode,
            "active_count": active_count,
            "active_high_tier": active_high_tier,
            "cap": cap,
            "interrupt_active_jobs": False,
            "fallback_to_local_worker": False,
            "message": f"Carbon High / Neon High 동시 작업 상한({policy.max_high_tier_concurrent}개)에 도달했습니다.",
        }

    recommended_model = requested_model
    note = None
    if mode == "CONSERVE" and is_high_tier_model(requested_model):
        if is_essential_security_or_integrity_review:
            note = "CONSERVE 모드이지만 필수 보안·정합성 검증이므로 모델을 강제 하향하지 않습니다."
        else:
            note = "CONSERVE 모드: 신규 일반 작업은 경량 모델(Helium Low/Medium 또는 Hydrogen Low)을 우선 검토하세요."

    return {
        "allowed": True,
        "code": "ALLOWED",
        "mode": mode,
        "active_count": active_count,
        "active_high_tier": active_high_tier,
        "cap": cap,
        "recommended_model": recommended_model,
        "interrupt_active_jobs": False,
        "fallback_to_local_worker": False,
        "note": note,
    }
