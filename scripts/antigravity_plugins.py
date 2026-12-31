#!/usr/bin/env python3
"""Plugin & MCP status classification for Antigravity Local vs Remote Agents."""

from __future__ import annotations

import json
import re
from supervisor_provider_contract import PLUGIN_STATES, utc_now_iso


# Known Antigravity integration catalog and hook lifecycle coverage.
PLUGIN_CATALOG = {
    "github": {
        "display_name": "GitHub",
        "category": "account_oauth_marketplace",
        "optional": True,
        "remote_delivery": "Marketplace OAuth plugin (/plugin in --remote-agent or App Plugins > Marketplace)",
        "hooks": [],
        "notes": "개인 Google 계정 Remote Agents 지원(OAuth 계정 승인 필요). 저장소에 토큰 저장 금지.",
    },
    "context7": {
        "display_name": "Context7",
        "category": "partner_marketplace_remote_mcp",
        "optional": True,
        "remote_mcp_url": "https://mcp.context7.com/mcp",
        "remote_delivery": "Marketplace partner plugin (context7@antigravity-plugins-partners) / Streamable HTTP MCP",
        "hooks": [],
        "notes": "계정 단위 원격 플러그인/원격 MCP 우선 사용. 매 세션 npm install 반복 금지.",
    },
    "context-mode": {
        "display_name": "Context Mode",
        "category": "local_stdio_mcp_and_hooks",
        "optional": True,
        "repository": "https://github.com/mksglu/context-mode",
        "remote_delivery": "Local stdio MCP + hooks; Remote Agents 자동 이월 미지원(선택/미확인)",
        "hooks": ["PreToolUse", "PostToolUse"],
        "notes": "로컬 stdio MCP/Hook은 Remote Agents로 자동 이월되지 않음. 미지원 시 일반 개발 배정을 차단하지 않음.",
    },
    "tokeneconomizer": {
        "display_name": "Microsoft TokenEconomizer",
        "category": "experimental_hook_plugin",
        "optional": True,
        "repository": "https://github.com/microsoft/TokenEconomizer",
        "remote_delivery": "Experimental local agy CLI hook plugin; cross-session remote learning persistence unsupported",
        "hooks": ["SessionStart", "PreInvocation", "Stop"],
        "notes": "Antigravity CLI 실험적 지원(micro-skills envfacts). 새 Remote Agent 대화 간 ~/.tokeneconomizer 학습 상태 지속 불가.",
    },
}


def parse_agy_plugin_list_json(raw_json: str | list | None) -> dict[str, dict]:
    if not raw_json:
        return {}
    try:
        items = json.loads(raw_json) if isinstance(raw_json, str) else raw_json
    except ValueError:
        return {}
    if not isinstance(items, list):
        return {}
    found = {}
    for item in items:
        if isinstance(item, dict) and isinstance(item.get("name"), str):
            found[item["name"].lower()] = item
    return found


def parse_agy_mcp_list(raw_text: str | None) -> dict[str, dict]:
    if not raw_text:
        return {}
    servers = {}
    for line in raw_text.splitlines():
        line = line.strip()
        if not line or line.startswith("NAME"):
            continue
        parts = re.split(r"\s{2,}", line, maxsplit=3)
        if len(parts) >= 3:
            name = parts[0].lower()
            servers[name] = {
                "name": name,
                "transport": parts[1],
                "status": parts[2],
                "target": parts[3] if len(parts) > 3 else "",
            }
    return servers


def classify_plugins(
    *,
    local_plugins_json: str | list | None = None,
    local_mcp_text: str | None = None,
    remote_evidence: dict[str, dict] | None = None,
) -> dict:
    """Classify plugins separating local CLI observation from actual Remote Agents verification.

    Local installation alone NEVER yields `VERIFIED` for Remote Agents.
    Optional plugin failures/unconfirmed states NEVER block general work dispatch.
    """
    local_plugins = parse_agy_plugin_list_json(local_plugins_json)
    local_mcp = parse_agy_mcp_list(local_mcp_text)
    remote_evidence = remote_evidence or {}

    results = {}
    for key, meta in PLUGIN_CATALOG.items():
        lp = local_plugins.get(key)
        lm = local_mcp.get(key)
        re_ev = remote_evidence.get(key) or {}

        # 1. Local status
        if lp:
            local_status = "ENABLED" if lp.get("enabled") else "INSTALLED"
        elif lm:
            local_status = "ENABLED" if lm.get("status") == "enabled" else "REGISTERED"
        else:
            local_status = "NOT_INSTALLED"

        # 2. Remote Agents status (strictly requires remote evidence!)
        explicit_remote = re_ev.get("status")
        if explicit_remote in PLUGIN_STATES:
            remote_status = explicit_remote
        elif re_ev.get("mcp_call_verified") or re_ev.get("hook_verified"):
            remote_status = "VERIFIED"
        elif re_ev.get("remote_enabled"):
            remote_status = "ENABLED"
        elif re_ev.get("remote_registered"):
            remote_status = "REGISTERED"
        elif key == "github":
            remote_status = "MANUAL_REQUIRED"
        elif key == "context7":
            remote_status = "UNCONFIRMED"
        elif key == "context-mode":
            remote_status = "UNSUPPORTED" if (lm and lm.get("transport") == "stdio") else "UNCONFIRMED"
        elif key == "tokeneconomizer":
            remote_status = "EXPERIMENTAL"
        else:
            remote_status = "UNCONFIRMED"

        results[key] = {
            "name": meta["display_name"],
            "category": meta["category"],
            "optional": meta["optional"],
            "local_status": local_status,
            "remote_status": remote_status,
            "blocks_general_dispatch": False,  # Optional plugins never block general work
            "remote_evidence": {
                "tool_recognized": re_ev.get("tool_recognized"),
                "mcp_call_verified": re_ev.get("mcp_call_verified"),
                "hook_verified": re_ev.get("hook_verified"),
                "persists_in_new_remote_session": re_ev.get("persists_in_new_remote_session"),
                "observed_at": re_ev.get("observed_at"),
            },
            "hooks": meta["hooks"],
            "notes": meta["notes"],
        }

    conflicts = analyze_hook_conflicts(results)
    return {
        "observed_at": utc_now_iso(),
        "plugins": results,
        "hook_conflicts": conflicts,
        "blocks_general_dispatch": any(item["blocks_general_dispatch"] for item in results.values()),
    }


def analyze_hook_conflicts(plugin_results: dict[str, dict]) -> dict:
    """Check whether enabled plugins register overlapping Antigravity lifecycle hooks."""
    by_event: dict[str, list[str]] = {}
    for key, info in plugin_results.items():
        if info["local_status"] in ("ENABLED", "VERIFIED") or info["remote_status"] in ("ENABLED", "VERIFIED"):
            for event in info.get("hooks", []):
                by_event.setdefault(event, []).append(key)
    overlaps = {event: owners for event, owners in by_event.items() if len(owners) > 1}
    return {
        "has_direct_event_collision": bool(overlaps),
        "event_owners": by_event,
        "overlapping_events": overlaps,
        "note": (
            "Context Mode(PreToolUse/PostToolUse)와 TokenEconomizer(SessionStart/PreInvocation/Stop)는 "
            "직접 Hook 이벤트가 겹치지 않으나, 두 도구 모두 컨텍스트를 보강·압축하므로 Remote Agents에서는 "
            "실제 동작이 검증된 범위만 선택 적용합니다."
        ),
    }
