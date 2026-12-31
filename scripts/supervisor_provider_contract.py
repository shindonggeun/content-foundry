#!/usr/bin/env python3
"""Minimal shared provider contract for Content Foundry and future global agent-supervisor."""

from __future__ import annotations

from datetime import datetime, timezone


CAPABILITY_STATES = (
    "SUPPORTED",
    "PARTIALLY_SUPPORTED",
    "MANUAL_REQUIRED",
    "UNSUPPORTED",
    "UNCONFIRMED",
)

SESSION_STATES = (
    "PROVISIONING",
    "INITIALIZING",
    "VERIFY_REQUIRED",
    "READY",
    "WORKING",
    "BLOCKED",
    "QUOTA_LIMITED",
    "FAILED",
    "UNKNOWN",
)

PLUGIN_STATES = (
    "NOT_INSTALLED",
    "INSTALLED",
    "REGISTERED",
    "ENABLED",
    "VERIFIED",
    "EXPERIMENTAL",
    "UNSUPPORTED",
    "UNCONFIRMED",
    "FAILED",
    "MANUAL_REQUIRED",
)

USAGE_MODES = ("NORMAL", "CONSERVE", "CRITICAL", "UNKNOWN")

# Minimal exchange fields shared between per-project supervisors and a future global agent-supervisor.
EXCHANGE_FIELDS = (
    "provider",
    "project_id",
    "project_name",
    "repository",
    "session_id",
    "slot_id",
    "session_title",
    "runtime_type",
    "requested_model",
    "requested_effort",
    "effective_model",
    "effective_effort",
    "issue_number",
    "branch",
    "owned_paths",
    "status",
    "environment_status",
    "environment_version",
    "plugin_status",
    "quota_status",
    "last_observed_at",
    "supervisor_generation",
)


def utc_now_iso() -> str:
    return datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")


def build_exchange_record(
    *,
    provider: str,
    project_id: str | None,
    project_name: str | None,
    repository: str,
    session_id: str | None,
    slot_id: str,
    session_title: str | None,
    runtime_type: str,
    requested_model: str | None = None,
    requested_effort: str | None = None,
    effective_model: str | None = None,
    effective_effort: str | None = None,
    issue_number: int | None = None,
    branch: str | None = None,
    owned_paths: list[str] | None = None,
    status: str = "UNKNOWN",
    environment_status: str = "VERIFY_REQUIRED",
    environment_version: str | None = None,
    plugin_status: dict | None = None,
    quota_status: dict | None = None,
    last_observed_at: str | None = None,
    supervisor_generation: int | None = None,
) -> dict:
    if status not in SESSION_STATES:
        raise ValueError(f"Unsupported session state: {status}")
    return {
        "provider": provider,
        "project_id": project_id,
        "project_name": project_name,
        "repository": repository,
        "session_id": session_id,
        "slot_id": slot_id,
        "session_title": session_title,
        "runtime_type": runtime_type,
        "requested_model": requested_model,
        "requested_effort": requested_effort,
        "effective_model": effective_model,
        "effective_effort": effective_effort,
        "issue_number": issue_number,
        "branch": branch,
        "owned_paths": list(owned_paths or []),
        "status": status,
        "environment_status": environment_status,
        "environment_version": environment_version,
        "plugin_status": plugin_status or {},
        "quota_status": quota_status or {},
        "last_observed_at": last_observed_at or utc_now_iso(),
        "supervisor_generation": supervisor_generation,
    }
