#!/usr/bin/env python3
"""Provider/runtime detection and Antigravity model & subagent routing policy."""

from __future__ import annotations

import os
import re
from pathlib import Path

try:
    import yaml
except ImportError:  # pragma: no cover
    yaml = None


ROOT = Path(__file__).resolve().parents[1]
ANTIGRAVITY_POLICY_PATH = ROOT / "config" / "agent-routing" / "antigravity.yaml"

RUNTIME_TYPES = (
    "CODEX_LOCAL",
    "CODEX_CLOUD",
    "CLAUDE_LOCAL",
    "CLAUDE_WEB",
    "ANTIGRAVITY_LOCAL",
    "ANTIGRAVITY_REMOTE_AGENTS",
    "ANTIGRAVITY_REMOTE_CONTROL",
    "ANTIGRAVITY_SSH",
    "UNKNOWN",
)

EFFORT_ORDER = ("low", "medium", "high", "xhigh")

# Exact model catalog observed on agy 1.6.7. Used as fallback when policy YAML cannot be parsed without PyYAML.
DEFAULT_SUPPORTED_MODELS = {
    "carbon": {"low": "gemini-4-carbon-low", "medium": "gemini-4-carbon-medium", "high": "gemini-4-carbon-high"},
    "neon": {
        "low": "gemini-4-neon-low",
        "medium": "gemini-4-neon-medium",
        "high": "gemini-4-neon-high",
        "xhigh": "gemini-4-neon-xhigh",
    },
    "helium": {
        "low": "gemini-helium-low",
        "medium": "gemini-helium-medium",
        "high": "gemini-helium-high",
        "xhigh": "gemini-helium-xhigh",
    },
    "hydrogen": {
        "low": "gemini-4-hydrogen-low",
        "medium": "gemini-4-hydrogen-medium",
        "high": "gemini-4-hydrogen-high",
        "xhigh": "gemini-4-hydrogen-xhigh",
    },
}

DEFAULT_ROLES = {
    "architect": ("carbon", "high", "pro", "read-only"),
    "explorer": ("hydrogen", "low", "flash", "read-only"),
    "be-executor": ("helium", "medium", "flash", "write"),
    "be-hexagonal-reviewer": ("helium", "medium", "flash", "read-only"),
    "be-db-reviewer": ("neon", "high", "pro", "read-only"),
    "be-security-reviewer": ("neon", "high", "pro", "read-only"),
    "be-workflow-reviewer": ("neon", "high", "pro", "read-only"),
    "fe-implementer": ("helium", "medium", "flash", "write"),
    "fe-reviewer": ("helium", "medium", "flash", "read-only"),
    "reviewer": ("helium", "medium", "flash", "read-only"),
    "git-ops": ("hydrogen", "low", "flash", "git-gh-only"),
}


def load_policy(path: Path = ANTIGRAVITY_POLICY_PATH) -> dict:
    if yaml is not None and path.is_file():
        data = yaml.safe_load(path.read_text(encoding="utf-8"))
        if isinstance(data, dict):
            return data
    return {
        "provider": "antigravity",
        "supported_models": {
            family: {"efforts": list(effs.keys()), "model_ids": effs}
            for family, effs in DEFAULT_SUPPORTED_MODELS.items()
        },
        "escalation": {
            "repeat_failure_threshold": 2,
            "require_reproduction_evidence": True,
            "max_escalations": 2,
            "auto_xhigh": False,
            "xhigh_requires_user_approval": True,
            "forbid_recursive_agents": True,
            "max_subagents_per_session": 2,
        },
        "roles": {
            name: {
                "requested_family": fam,
                "requested_effort": eff,
                "requested_model": DEFAULT_SUPPORTED_MODELS[fam][eff],
                "subagent_model_tier": tier,
                "access": access,
            }
            for name, (fam, eff, tier, access) in DEFAULT_ROLES.items()
        },
    }


def detect_runtime(env: dict[str, str] | None = None, *, cli_flags: list[str] | None = None,
                   explicit_provider: str | None = None) -> dict:
    """Detect provider & execution environment from explicit runtime facts only.

    Never guesses runtime from directory name or presence of AGENTS.md.
    Explicitly separates Remote Agents from Remote Control, SSH Host, and Local sessions.
    """
    env = dict(os.environ) if env is None else dict(env)
    flags = set(cli_flags or [])
    evidence = []

    def truthy(key: str) -> bool:
        return str(env.get(key, "")).strip().lower() in ("1", "true", "yes")

    # 1. Antigravity signals (must separate Remote Agents vs Remote Control vs SSH vs Local)
    if "--remote-control" in flags or truthy("ANTIGRAVITY_REMOTE_CONTROL") or truthy("AGY_REMOTE_CONTROL"):
        evidence.append("remote-control-flag-or-env")
        return {"provider": "antigravity", "runtime_type": "ANTIGRAVITY_REMOTE_CONTROL",
                "is_remote_agents": False, "evidence": evidence}
    if truthy("ANTIGRAVITY_SSH_HOST") or (env.get("SSH_CONNECTION") and (explicit_provider == "antigravity" or env.get("AGY_SESSION_ID"))):
        evidence.append("ssh-host-env")
        return {"provider": "antigravity", "runtime_type": "ANTIGRAVITY_SSH",
                "is_remote_agents": False, "evidence": evidence}
    if "--remote-agent" in flags or truthy("ANTIGRAVITY_REMOTE_AGENT") or truthy("AGY_REMOTE_AGENT"):
        evidence.append("remote-agent-flag-or-env")
        return {"provider": "antigravity", "runtime_type": "ANTIGRAVITY_REMOTE_AGENTS",
                "is_remote_agents": True, "evidence": evidence}
    if explicit_provider == "antigravity" or env.get("AGY_SESSION_ID") or env.get("ANTIGRAVITY_SESSION_ID"):
        evidence.append("antigravity-local-session")
        return {"provider": "antigravity", "runtime_type": "ANTIGRAVITY_LOCAL",
                "is_remote_agents": False, "evidence": evidence}

    # 2. Codex signals
    if truthy("CODEX_CLOUD") or "--cloud" in flags:
        evidence.append("codex-cloud")
        return {"provider": "codex", "runtime_type": "CODEX_CLOUD",
                "is_remote_agents": False, "evidence": evidence}
    if explicit_provider == "codex" or env.get("CODEX_THREAD_ID") or env.get("CODEX_VERSION"):
        evidence.append("codex-local")
        return {"provider": "codex", "runtime_type": "CODEX_LOCAL",
                "is_remote_agents": False, "evidence": evidence}

    # 3. Claude signals
    if truthy("CLAUDE_CODE_REMOTE"):
        evidence.append("claude-web")
        return {"provider": "claude", "runtime_type": "CLAUDE_WEB",
                "is_remote_agents": False, "evidence": evidence}
    if explicit_provider == "claude" or env.get("CLAUDECODE") or env.get("CLAUDE_CODE_ENTRYPOINT"):
        evidence.append("claude-local")
        return {"provider": "claude", "runtime_type": "CLAUDE_LOCAL",
                "is_remote_agents": False, "evidence": evidence}

    return {"provider": "unknown", "runtime_type": "UNKNOWN", "is_remote_agents": False, "evidence": []}


def parse_agy_models_output(text: str) -> dict[str, str]:
    """Parse `agy models` stdout (`<id>\\t<display name>`) into a mapping."""
    models = {}
    for line in text.splitlines():
        line = line.strip()
        if not line or "\t" not in line:
            continue
        model_id, display = line.split("\t", 1)
        if re.fullmatch(r"[a-z0-9][a-z0-9._-]+", model_id):
            models[model_id] = display.strip()
    return models


def resolve_model_id(family: str, effort: str, policy: dict) -> str | None:
    entry = (policy.get("supported_models") or {}).get(family) or {}
    return (entry.get("model_ids") or {}).get(effort)


def _select_base_profile(complexity: str, *, phase: str = "general_impl", risk_signals: int = 0) -> tuple[str, str, str]:
    level = complexity.upper()
    if level == "T0":
        return "FAST", "hydrogen", "low"
    if level == "T1":
        if risk_signals >= 1:
            return "CORE", "neon", "medium"
        return "STANDARD", "helium", "medium"
    if level == "T2":
        if phase == "design":
            return "ARCHITECTURE", "carbon", "high"
        if risk_signals >= 1 or phase == "core_impl":
            return "CORE", "neon", "high" if risk_signals >= 2 else "medium"
        return "STANDARD", "helium", "medium"
    if level == "T3":
        if phase == "design":
            return "ARCHITECTURE", "carbon", "high"
        if phase == "general_impl" and risk_signals == 0:
            return "STANDARD", "helium", "medium"
        return "CORE", "neon", "high"
    raise ValueError(f"Unsupported complexity level: {complexity}")


def route_task(
    complexity: str,
    *,
    phase: str = "general_impl",
    risk_signals: int = 0,
    repeat_failures: int = 0,
    failure_evidence: str | None = None,
    xhigh_approved: bool = False,
    usage_mode: str = "NORMAL",
    available_models: dict[str, str] | set[str] | None = None,
    is_subagent: bool = False,
    nesting_depth: int = 0,
    policy: dict | None = None,
) -> dict:
    """Compute an Antigravity routing decision with explicit verification status."""
    policy = load_policy() if policy is None else policy
    esc = policy.get("escalation") or {}

    if (is_subagent or nesting_depth > 0) and esc.get("forbid_recursive_agents", True):
        return {
            "allowed": False,
            "reason": "RECURSIVE_DELEGATION_FORBIDDEN",
            "verification_status": "UNSUPPORTED",
        }

    tier, family, effort = _select_base_profile(complexity, phase=phase, risk_signals=risk_signals)

    # Usage-aware conservation (never downgrade critical security/core verification or T3 design/core)
    essential_core = (complexity.upper() == "T3" and phase in ("design", "core_impl", "security_review")) or (
        phase == "security_review"
    )
    if usage_mode == "CONSERVE" and not essential_core:
        if family == "helium" and effort == "medium" and complexity.upper() in ("T0", "T1"):
            effort = "low"
        elif family == "neon" and effort == "high" and complexity.upper() == "T2" and risk_signals <= 1:
            effort = "medium"

    escalated = False
    approval_required = False
    notes = []

    threshold = int(esc.get("repeat_failure_threshold", 2))
    if repeat_failures >= threshold:
        if not (failure_evidence and failure_evidence.strip()):
            notes.append("반복 실패 상향에는 실패 원인·재현 근거가 필요합니다.")
        else:
            if family == "hydrogen":
                family, effort, tier, escalated = "helium", "medium", "STANDARD", True
            elif family == "helium" and effort in ("low", "medium"):
                effort, escalated = "high", True
            elif family == "helium" and effort == "high":
                family, effort, tier, escalated = "neon", "high", "CORE", True
            elif family == "neon" and effort == "medium":
                effort, escalated = "high", True
            elif family == "neon" and effort == "high":
                if xhigh_approved:
                    effort, escalated = "xhigh", True
                else:
                    approval_required = True
                    notes.append("Neon XHigh는 기본 비활성화이며 사용자 승인 후에만 사용할 수 있습니다.")
            elif family == "carbon" and effort == "high":
                # Carbon does not support xhigh in agy 1.6.7
                notes.append("Carbon은 xhigh를 지원하지 않습니다. 추가 심층 검증은 승인 후 Neon XHigh를 검토하세요.")

    requested_model = resolve_model_id(family, effort, policy)
    if not requested_model:
        return {
            "allowed": False,
            "reason": "UNSUPPORTED_MODEL_EFFORT",
            "tier": tier,
            "requested_family": family,
            "requested_model": f"{family}-{effort}",
            "requested_effort": effort,
            "effective_model": None,
            "effective_effort": None,
            "effective_model_tier": "pro" if tier in ("ARCHITECTURE", "CORE") else "flash",
            "verification_status": "UNSUPPORTED",
            "notes": notes,
        }

    # Check runtime availability if available_models was supplied
    verification_status = "UNCONFIRMED"
    effective_model = None
    effective_effort = None
    if available_models is not None:
        model_set = set(available_models.keys()) if isinstance(available_models, dict) else set(available_models)
        if requested_model in model_set:
            effective_model = requested_model
            effective_effort = effort
            verification_status = "APPROVAL_REQUIRED" if approval_required else "VERIFIED"
        elif family == "hydrogen" and resolve_model_id("helium", "low", policy) in model_set:
            fallback_id = resolve_model_id("helium", "low", policy)
            effective_model = fallback_id
            effective_effort = "low"
            verification_status = "VERIFIED"
            notes.append("Hydrogen 미확인/미지원으로 Helium Low로 대체했습니다.")
        else:
            return {
                "allowed": False,
                "reason": "MODEL_UNAVAILABLE_IN_RUNTIME",
                "tier": tier,
                "requested_family": family,
                "requested_model": requested_model,
                "requested_effort": effort,
                "effective_model": None,
                "effective_effort": None,
                "effective_model_tier": "pro" if tier in ("ARCHITECTURE", "CORE") else "flash",
                "verification_status": "UNSUPPORTED",
                "notes": notes,
            }
    elif approval_required:
        verification_status = "APPROVAL_REQUIRED"

    return {
        "allowed": True,
        "tier": tier,
        "requested_family": family,
        "requested_model": requested_model,
        "requested_effort": effort,
        "effective_model": effective_model,
        "effective_effort": effective_effort,
        "effective_model_tier": "pro" if tier in ("ARCHITECTURE", "CORE") else "flash",
        "escalated": escalated,
        "xhigh_approval_required": approval_required,
        "verification_status": verification_status,
        "notes": notes,
    }


def route_role(
    role: str,
    *,
    complexity: str = "T1",
    risk_signals: int = 0,
    available_models: dict[str, str] | set[str] | None = None,
    runtime_effective_model: str | None = None,
    runtime_effective_effort: str | None = None,
    policy: dict | None = None,
) -> dict:
    """Resolve an Antigravity subagent role with explicit requested vs effective fields."""
    policy = load_policy() if policy is None else policy
    roles = policy.get("roles") or {}
    if role not in roles:
        raise ValueError(f"Unknown role: {role}")
    spec = roles[role]
    family = spec["requested_family"]
    effort = spec["requested_effort"]
    tier = spec["subagent_model_tier"]

    # Dynamic complexity upgrade for executor/reviewer when risk signals exist
    if role in ("be-executor", "reviewer") and (complexity.upper() == "T3" or risk_signals >= 2):
        family, effort, tier = "neon", "high", "pro"
    elif role == "be-db-reviewer" and complexity.upper() in ("T1", "T2") and risk_signals == 0:
        effort = "medium"

    requested_model = resolve_model_id(family, effort, policy)
    if runtime_effective_model:
        status = "VERIFIED"
        eff_model = runtime_effective_model
        eff_effort = runtime_effective_effort or "UNCONFIRMED"
    elif available_models is not None:
        model_set = set(available_models.keys()) if isinstance(available_models, dict) else set(available_models)
        if requested_model not in model_set:
            status = "UNSUPPORTED"
            eff_model = None
            eff_effort = None
        else:
            # Official .agents/agents/<name>.md only sets model tier (pro/flash/inherit); exact runtime model is UNCONFIRMED unless verified.
            status = "UNCONFIRMED"
            eff_model = None
            eff_effort = None
    else:
        status = "UNCONFIRMED"
        eff_model = None
        eff_effort = None

    return {
        "role": role,
        "access": spec["access"],
        "requested_model": requested_model,
        "requested_effort": effort,
        "effective_model": eff_model,
        "effective_effort": eff_effort,
        "effective_model_tier": tier,
        "verification_status": status,
    }


def recommend_builtin_orchestrator(
    task_kind: str,
    *,
    account_tier: str = "personal",
    available_models: dict[str, str] | set[str] | None = None,
) -> dict:
    """Recommend built-in Antigravity Orchestrator preset/custom pairing separately from project /orchestrator skill."""
    presets = {
        "general_composite": ("gemini-pro-orchestrator-neon", "gemini-4-neon-medium", "gemini-helium-medium"),
        "complex_architecture": ("gemini-pro-orchestrator", "gemini-4-carbon-high", "gemini-helium-medium"),
        "core_business_logic": ("gemini-pro-orchestrator-neon", "gemini-4-neon-high", "gemini-helium-medium"),
    }
    if task_kind not in presets:
        raise ValueError(f"Unknown built-in orchestrator task kind: {task_kind}")
    preset_id, planner, executor = presets[task_kind]
    custom_supported = account_tier == "personal"
    preset_available = None
    if available_models is not None:
        model_set = set(available_models.keys()) if isinstance(available_models, dict) else set(available_models)
        preset_available = preset_id in model_set
    return {
        "preset_id": preset_id,
        "preset_available": preset_available,
        "recommended_planner": planner,
        "recommended_executor": executor,
        "custom_pairing_supported": custom_supported,
        "mode": "CUSTOM_OR_PRESET" if custom_supported else "PRESET_ONLY",
        "avoid_duplicate_project_design": True,
    }
