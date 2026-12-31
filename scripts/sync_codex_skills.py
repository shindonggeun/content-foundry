#!/usr/bin/env python3
"""Build Codex and Antigravity role files and shared workflow entrypoints from the Claude catalog."""

import argparse
import json
from pathlib import Path


ROOT = Path(__file__).resolve().parents[1]
MODELS = {
    "fable": ("gpt-6.3-astra", "xhigh"),
    "opus": ("gpt-6.2-sol", "high"),
    "sonnet": ("gpt-6.2-sol", "medium"),
    "haiku": ("gpt-6.1-terra", None),
}
# Antigravity .agents/agents/<name>.md 공식 지원 모델 티어는 inherit | flash | pro 만 사용한다.
# 선호 세부 모델/추론 강도는 config/agent-routing/antigravity.yaml 및 docs/antigravity-agents.md에 별도 기록한다.
ANTIGRAVITY_ROLES = {
    "architect": ("pro", "Carbon", "High", ["read_file", "run_command", "send_message"]),
    "explorer": ("flash", "Hydrogen", "Low", ["read_file", "run_command", "send_message"]),
    "be-executor": ("flash", "Helium", "Medium", ["read_file", "write_file", "edit_file", "run_command", "send_message"]),
    "be-hexagonal-reviewer": ("flash", "Helium", "Medium", ["read_file", "run_command", "send_message"]),
    "be-db-reviewer": ("pro", "Neon", "Medium~High", ["read_file", "run_command", "send_message"]),
    "be-security-reviewer": ("pro", "Neon", "High", ["read_file", "run_command", "send_message"]),
    "be-workflow-reviewer": ("pro", "Neon", "High", ["read_file", "run_command", "send_message"]),
    "fe-implementer": ("flash", "Helium", "Medium", ["read_file", "write_file", "edit_file", "run_command", "send_message"]),
    "fe-reviewer": ("flash", "Helium", "Medium", ["read_file", "run_command", "send_message"]),
    "reviewer": ("flash", "Helium", "Medium", ["read_file", "run_command", "send_message"]),
    "git-ops": ("flash", "Hydrogen", "Low", ["read_file", "write_file", "run_command", "send_message"]),
}
PROTECTED_ANTIGRAVITY_FILES = (
    ".agents/environment.json",
    ".agents/skills/cloud-supervisor/SKILL.md",
)
LOCAL_ROUTING = """## Codex 모델 라우팅

[Codex 역할과 등급](../../../docs/codex-agents.md)을 따른다. 운영체제와 도구의 실제 지원 모델 목록도 확인한다.
위임 범위가 승인되어 있으면 `.codex/agents/`의 같은 이름의 역할을 사용한다.
쓰기 역할은 기본 순차 실행이며, 동시 쓰기는 명시된 범위와 격리된 워크트리가 있을 때만 한다.
호출에 모델·추론 재지정이 지원되면 분류에 맞게 한 번만 지정한다. 지원 범위가 다르면 역할 기본값을 사용하고 실제 값이나 미확인 상태를 기록한다.

## Antigravity 모델·서브에이전트 라우팅

Antigravity(`agy`, Antigravity App, Remote Agents)에서 실행할 때는 [Antigravity 역할과 라우팅](../../../docs/antigravity-agents.md) 및 [라우팅 정책](../../../config/agent-routing/antigravity.yaml)을 따른다.
스킬 호출은 `/이름`으로 해석하고, 커스텀 서브에이전트는 `.agents/agents/`의 동일 역할을 사용한다.
T0~T3 분류와 위험 신호에 따라 Carbon High(설계)·Neon High(핵심)·Helium Medium(일반)·Hydrogen Low(빠름)를 적용하며, `xhigh` 자동 실행과 재귀 에이전트 생성은 금지한다.
실제 적용 모델·추론 강도를 런타임에서 확인할 수 없으면 `UNCONFIRMED`로 기록한다.
"""


def source(path):
    _, frontmatter, body = path.read_text(encoding="utf-8").split("---\n", 2)
    fields = dict(line.split(": ", 1) for line in frontmatter.splitlines() if ": " in line)
    return fields, body.lstrip("\n")


def adapt(text):
    for name in ("orchestrator", "issue-start", "issue", "pr", "workflow-guard", "publish-guard",
                 "hexagonal-guard", "backend-api-check", "backend-feature-bootstrap", "backend-multi-agent"):
        for suffix in ("`", " "):
            text = text.replace(f"/{name}{suffix}", f"${name}{suffix}")
    return text


def render_antigravity_agent(name, description, body):
    model_tier, preferred_model, preferred_effort, tools = ANTIGRAVITY_ROLES.get(
        name, ("inherit", "Helium", "Medium", ["read_file", "run_command", "send_message"])
    )
    tool_lines = "".join(f"  - {tool}\n" for tool in tools)
    header = (
        "---\n"
        f"name: {name}\n"
        f"description: {json.dumps(description, ensure_ascii=False)}\n"
        "tools:\n"
        f"{tool_lines}"
        "subagent: true\n"
        "mainAgent: false\n"
        f"model: {model_tier}\n"
        "commandExecutionPolicy: sandbox\n"
        "---\n\n"
    )
    preamble = (
        "<!-- scripts/sync_codex_skills.py에서 생성. 직접 수정하지 않고 .claude/agents/ 정본을 갱신한 뒤 동기화한다. -->\n\n"
        "# System Prompt\n\n"
        "Content Foundry Antigravity 커스텀 서브에이전트 역할이다. 상위 세션의 작업 범위·소유 경로와 프로젝트 승인 규칙을 따른다.\n"
        f"선호 프로필: {preferred_model} ({preferred_effort}) · 공식 서브에이전트 모델 티어: `{model_tier}`.\n"
        "하위 에이전트를 재귀적으로 생성하거나 추가 Remote Agent를 만들지 않는다.\n\n"
    )
    return header + preamble + body.rstrip() + "\n"


def files():
    for path in sorted((ROOT / ".claude/agents").glob("*.md")):
        fields, body = source(path)
        name = fields["name"]
        model, effort = MODELS[fields["model"]]
        codex_body = adapt(body)
        codex_desc = adapt(fields["description"].strip('"'))
        header = {"name": name, "description": codex_desc, "model": model,
                  "model_reasoning_effort": effort or fields["effort"]}
        instructions = (
            "Content Foundry Codex 역할이다. 상위 세션의 작업 범위와 프로젝트 승인 규칙을 따른다.\n"
            "하위 에이전트를 추가로 생성하지 않는다.\n\n" + codex_body
        )
        content = "# scripts/sync_codex_skills.py에서 생성.\n"
        content += "".join(f"{key} = {json.dumps(value, ensure_ascii=False)}\n" for key, value in header.items())
        content += f"developer_instructions = '''\n{instructions.rstrip()}\n'''\n"
        yield ROOT / ".codex/agents" / (name + ".toml"), content

        ag_desc = fields["description"].strip('"')
        yield ROOT / ".agents/agents" / (name + ".md"), render_antigravity_agent(name, ag_desc, body)

    for path in sorted((ROOT / ".claude/skills").glob("*/SKILL.md")):
        fields, _ = source(path)
        name = fields["name"]
        if name == "cloud-supervisor":
            continue
        description = adapt(fields["description"].strip('"'))
        content = (f"---\nname: {name}\ndescription: {json.dumps(description, ensure_ascii=False)}\n---\n\n"
                   f"# {name}\n\n"
                   f"[공유 작업 절차](../../../.claude/skills/{name}/SKILL.md)를 읽고 실행 중인 공급자 규칙을 적용한다.\n"
                   "공유 문서의 검증·경로·GitHub 규칙을 따른다. Codex에서는 `$이름`, Antigravity에서는 `/이름`으로 스킬을 해석하고,\n"
                   "Claude 도구·frontmatter·모델 라우팅은 현재 공급자의 실행 설정으로 대체한다.\n\n" + LOCAL_ROUTING)
        if name in ("issue", "issue-start", "pr"):
            content += "\n작업 트리와 요청 범위를 먼저 확인하고, 승인된 Git/GitHub 변경만 실행한다.\n"
        yield ROOT / ".agents/skills" / name / "SKILL.md", content


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--check", action="store_true")
    args = parser.parse_args()
    protected = {ROOT / rel for rel in PROTECTED_ANTIGRAVITY_FILES}
    mismatches = []
    for path, content in files():
        if path in protected:
            raise RuntimeError(f"Protected Antigravity file targeted by sync: {path}")
        expected = content.encode("utf-8")
        if args.check:
            if not path.is_file() or path.read_bytes() != expected:
                mismatches.append(str(path.relative_to(ROOT)))
        else:
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_bytes(expected)
    if mismatches:
        parser.exit(1, "\n".join(mismatches) + "\n")


if __name__ == "__main__":
    main()
