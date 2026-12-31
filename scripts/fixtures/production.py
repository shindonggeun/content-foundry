"""격리 제작 초안 시험 또는 독립적인 오프라인 영상 검사를 실행한다."""
import argparse
import os
from pathlib import Path
import re
import secrets
import signal
import subprocess
import tempfile
import time
import urllib.request

ROOT = Path(__file__).resolve().parents[2]
WEB = ROOT / "frontend"
JAR = ROOT / "backend/apps/api/build/libs/api.jar"
PLAYWRIGHT = WEB / "node_modules/.bin/playwright"
DOCKER = ["docker", "--host=unix:///var/run/docker.sock"]
IMAGE = "postgres:17.9-alpine"


def docker(*args, **kwargs):
    return subprocess.check_output([*DOCKER, *args], text=True, **kwargs).strip()


def ready(api, log):
    local = urllib.request.build_opener(urllib.request.ProxyHandler({}))
    for _ in range(90):
        if api.poll() is not None:
            raise RuntimeError("로컬 API 기동 실패. JDK와 bootJar를 확인하세요")
        match = re.search(r"Tomcat started on port (\d+)", log.read_text())
        if match:
            port = match[1]
            try:
                with local.open(f"http://127.0.0.1:{port}/actuator/health", timeout=1) as response:
                    if response.status == 200:
                        return port
            except OSError:
                pass
        time.sleep(1)
    raise TimeoutError("로컬 API가 준비되지 않았습니다")


def run(work):
    # application.yml이 읽는 현재 폴더와 두 단계 위의 .env도 임시 영역 안에 둔다.
    api_dir = work / "backend" / "api"
    api_dir.mkdir(parents=True)
    # 외부 계정, 프록시, 서비스 주소, Spring 설정을 상속하지 않는다.
    env = {"PATH": os.environ["PATH"], "HOME": str(work), "TMPDIR": str(work)}
    db_password = secrets.token_hex(24)
    login = "fixture-" + secrets.token_hex(5)
    password = secrets.token_hex(24)
    container = docker(
        "run", "--rm", "--pull=never", "-d", "-p", "127.0.0.1::5432",
        "-e", "POSTGRES_PASSWORD", IMAGE, env={**env, "POSTGRES_PASSWORD": db_password},
    )
    try:
        db_port = docker("port", container, "5432/tcp").removeprefix("127.0.0.1:")
        if not db_port.isdecimal():
            raise RuntimeError("로컬 DB 바인딩을 확인할 수 없습니다")
        for _ in range(40):
            if subprocess.run(
                [*DOCKER, "exec", container, "pg_isready", "-h", "127.0.0.1", "-U", "postgres"],
                stdout=subprocess.DEVNULL,
            ).returncode == 0:
                break
            time.sleep(1)
        else:
            raise TimeoutError("임시 DB가 준비되지 않았습니다")
        log = work / "api.log"
        with log.open("w") as output:
            api = subprocess.Popen(
                ["java", "-jar", str(JAR)], cwd=api_dir, stdout=output, stderr=subprocess.STDOUT,
                env=dict(env, SPRING_PROFILES_ACTIVE="api,dev", API_PORT="0",
                         AUTH_COOKIE_SECURE="false", BOOTSTRAP_ADMIN_LOGIN_ID=login,
                         BOOTSTRAP_ADMIN_PASSWORD=password, TEXT_PROVIDER="fake", SEARCH_PROVIDER="fake",
                         DB_URL=f"jdbc:postgresql://127.0.0.1:{db_port}/postgres",
                         DB_USERNAME="postgres", DB_PASSWORD=db_password),
            )
            try:
                port = ready(api, log)
                subprocess.run(
                    [str(PLAYWRIGHT), "test", "--config=e2e", "production-fixtures.spec.ts",
                     "--workers=1", "--trace=off", "--reporter=list", f"--output={work}/results"],
                    cwd=WEB, check=True,
                    env=dict(env, E2E_LOGIN_ID=login, E2E_PASSWORD=password, FIXTURE_API_PORT=port),
                )
            finally:
                api.terminate()
                try:
                    api.wait(timeout=12)
                except subprocess.TimeoutExpired:
                    api.kill()
                    api.wait()
    finally:
        docker("rm", "-f", container)


def interrupt(*_):
    raise KeyboardInterrupt


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--render-preview", type=Path, metavar="DIR", help="합성 대본만 렌더하고 DIR 아래에 검사 결과 저장")
    args = parser.parse_args()
    if args.render_preview is not None:
        from render_preview import run_preview

        raise SystemExit(run_preview(args.render_preview))

    if not JAR.is_file() or not PLAYWRIGHT.is_file():
        raise SystemExit("먼저 backend bootJar와 frontend npm ci를 실행하세요")
    signal.signal(signal.SIGTERM, interrupt)
    with tempfile.TemporaryDirectory(prefix="production-fixture-") as temp:
        run(Path(temp))
