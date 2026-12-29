#!/usr/bin/env bash
# 배포할 커밋의 전체 SHA 를 찍는다. WANTED 가 비면 HEAD(main 의 끝)다.
set -euo pipefail

wanted="${WANTED:-}"
if [ -z "$wanted" ]; then
  git rev-parse HEAD
  exit 0
fi
[[ "$wanted" =~ ^[0-9a-f]{7,40}$ ]] || { echo "DEPLOY_COMMIT 은 소문자 16진수 7~40자여야 한다" >&2; exit 1; }
sha="$(git rev-parse --verify --quiet "$wanted^{commit}")" || { echo "$wanted 커밋이 없다" >&2; exit 1; }
git merge-base --is-ancestor "$sha" HEAD || { echo "$wanted 은 main 에 없다" >&2; exit 1; }
# 이 파일이 생기기 전의 커밋은 2단계 인증을 검사하지 않는 이미지일 수 있다(docs/infra-integration.md 의 "외부 공개 조건")
git cat-file -e "$sha:Jenkinsfile-api" 2>/dev/null || { echo "$wanted 은 Jenkins 배포를 넣기 전의 커밋이라 배포하지 않는다" >&2; exit 1; }
echo "$sha"
