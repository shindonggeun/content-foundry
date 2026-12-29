#!/usr/bin/env python3
"""Build Codex role files and workflow entrypoints from the local Claude catalog."""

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
LOCAL_ROUTING = """## Codex 모델 라우팅

[Codex 역할과 등급](../../../docs/codex-agents.md)을 따른다. 운영체제와 도구의 실제 지원 모델 목록도 확인한다.
위임 범위가 승인되어 있으면 `.codex/agents/`의 같은 이름의 역할을 사용한다.
쓰기 역할은 기본 순차 실행이며, 동시 쓰기는 명시된 범위와 격리된 워크트리가 있을 때만 한다.
호출에 모델·추론 재지정이 지원되면 분류에 맞게 한 번만 지정한다. 지원 범위가 다르면 역할 기본값을 사용하고 실제 값이나 미확인 상태를 기록한다.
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


def files():
    for path in sorted((ROOT / ".claude/agents").glob("*.md")):
        fields, body = source(path)
        name = fields["name"]
        model, effort = MODELS[fields["model"]]
        body = adapt(body)
        header = {"name": name, "description": adapt(fields["description"]), "model": model,
                  "model_reasoning_effort": effort or fields["effort"]}
        instructions = (
            "Content Foundry Codex 역할이다. 상위 세션의 작업 범위와 프로젝트 승인 규칙을 따른다.\n"
            "하위 에이전트를 추가로 생성하지 않는다.\n\n" + body
        )
        content = "# scripts/sync_codex_skills.py에서 생성.\n"
        content += "".join(f"{key} = {json.dumps(value, ensure_ascii=False)}\n" for key, value in header.items())
        content += f"developer_instructions = '''\n{instructions.rstrip()}\n'''\n"
        yield ROOT / ".codex/agents" / (name + ".toml"), content

    for path in sorted((ROOT / ".claude/skills").glob("*/SKILL.md")):
        fields, _ = source(path)
        name = fields["name"]
        if name == "cloud-supervisor":
            continue
        description = adapt(fields["description"].strip('"'))
        content = (f"---\nname: {name}\ndescription: {json.dumps(description, ensure_ascii=False)}\n---\n\n"
                   f"# {name}\n\n"
                   f"[공유 작업 절차](../../../.claude/skills/{name}/SKILL.md)를 읽고 아래 Codex 규칙을 적용한다.\n"
                   "공유 문서의 검증·경로·GitHub 규칙을 따른다. 스킬 호출은 `$이름`으로 해석하고,\n"
                   "Claude 도구·frontmatter·모델 라우팅은 Codex 실행 설정으로 대체한다.\n\n" + LOCAL_ROUTING)
        if name in ("issue", "issue-start", "pr"):
            content += "\n작업 트리와 요청 범위를 먼저 확인하고, 승인된 Git/GitHub 변경만 실행한다.\n"
        yield ROOT / ".agents/skills" / name / "SKILL.md", content


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--check", action="store_true")
    args = parser.parse_args()
    mismatches = []
    for path, content in files():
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
