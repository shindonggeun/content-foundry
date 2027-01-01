"""격리 제작 초안 시험, 독립적인 오프라인 영상 검사, 1차 확인부터 완성본까지의 전체 흐름 시험을 실행한다."""
import argparse
from contextlib import contextmanager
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


def stop_interrupts():
    """정리를 끝까지 한다. 도중에 한 번 더 멈추라고 하면 프로세스와 컨테이너가 남는다. 하위 명령도 물려받는다."""
    for number in (signal.SIGINT, signal.SIGTERM):
        signal.signal(number, signal.SIG_IGN)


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


@contextmanager
def container(*args, env):
    """임시 컨테이너 하나. 이름을 준다. 띄우다 멈춰도 이 컨테이너만 지운다."""
    name = "content-foundry-fixture-" + secrets.token_hex(6)
    try:
        docker("run", "--rm", "--pull=never", "-d", "--name", name, *args, env=env)
        yield name
    finally:
        stop_interrupts()
        subprocess.run([*DOCKER, "rm", "-f", "-v", name], stdout=subprocess.DEVNULL, check=True)


@contextmanager
def database(env, db_password):
    """임시 PostgreSQL. 컨테이너와 루프백 포트를 준다."""
    with container("-p", "127.0.0.1::5432", "-e", "POSTGRES_PASSWORD", IMAGE, env={**env, "POSTGRES_PASSWORD": db_password}) as name:
        db_port = docker("port", name, "5432/tcp").removeprefix("127.0.0.1:")
        if not db_port.isdecimal():
            raise RuntimeError("로컬 DB 바인딩을 확인할 수 없습니다")
        for _ in range(40):
            if subprocess.run(
                [*DOCKER, "exec", name, "pg_isready", "-h", "127.0.0.1", "-U", "postgres"],
                stdout=subprocess.DEVNULL,
            ).returncode == 0:
                break
            time.sleep(1)
        else:
            raise TimeoutError("임시 DB가 준비되지 않았습니다")
        yield name, db_port


def isolated(work):
    # 외부 계정, 프록시, 서비스 주소, Spring 설정을 상속하지 않는다.
    return {"PATH": os.environ["PATH"], "HOME": str(work), "TMPDIR": str(work)}


def database_env(db_port, db_password):
    return {"DB_URL": f"jdbc:postgresql://127.0.0.1:{db_port}/postgres", "DB_USERNAME": "postgres", "DB_PASSWORD": db_password}


def api_env(login, password):
    return {"SPRING_PROFILES_ACTIVE": "api,dev", "API_PORT": "0", "AUTH_COOKIE_SECURE": "false",
            "BOOTSTRAP_ADMIN_LOGIN_ID": login, "BOOTSTRAP_ADMIN_PASSWORD": password,
            "TEXT_PROVIDER": "fake", "SEARCH_PROVIDER": "fake"}


@contextmanager
def role(log, work, env):
    """앱 프로세스 하나. 끝나면 정상 종료를 기다리고, 늦으면 강제로 끝낸다."""
    # application.yml이 읽는 현재 폴더와 두 단계 위의 .env도 임시 영역 안에 둔다.
    directory = work / "backend" / "api"
    directory.mkdir(parents=True, exist_ok=True)
    with log.open("w") as output:
        # 터미널의 Ctrl+C 를 함께 받지 않게 한다. 상태와 로그를 모은 뒤 여기서 끝낸다
        process = subprocess.Popen(
            ["java", "-jar", str(JAR)], cwd=directory, stdout=output, stderr=subprocess.STDOUT, env=env, start_new_session=True)
    try:
        yield process
    finally:
        stop_interrupts()
        process.terminate()
        try:
            process.wait(timeout=12)
        except subprocess.TimeoutExpired:
            process.kill()
            process.wait()


def run(work):
    env = isolated(work)
    db_password = secrets.token_hex(24)
    login = "fixture-" + secrets.token_hex(5)
    password = secrets.token_hex(24)
    log = work / "api.log"
    with (database(env, db_password) as (_, db_port),
          role(log, work, {**env, **api_env(login, password), **database_env(db_port, db_password)}) as api):
        port = ready(api, log)
        subprocess.run(
            [str(PLAYWRIGHT), "test", "--config=e2e", "production-fixtures.spec.ts",
             "--workers=1", "--trace=off", "--reporter=list", f"--output={work}/results"],
            cwd=WEB, check=True,
            env=dict(env, E2E_LOGIN_ID=login, E2E_PASSWORD=password, FIXTURE_API_PORT=port),
        )


def count(text):
    number = int(text)
    if number < 1:
        raise ValueError(text)
    return number


def interrupt(*_):
    raise KeyboardInterrupt


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--render-preview", type=Path, metavar="DIR", help="합성 대본만 렌더하고 DIR 아래에 검사 결과 저장")
    parser.add_argument("--produce", type=Path, metavar="DIR", help="1차 확인부터 완성본까지 이어서 확인하고 DIR 아래에 결과 저장")
    parser.add_argument("--repeat", type=count, default=1, metavar="N", help="--produce 를 되풀이할 횟수")
    args = parser.parse_args()
    if args.render_preview is not None:
        from render_preview import run_preview

        raise SystemExit(run_preview(args.render_preview))

    signal.signal(signal.SIGTERM, interrupt)
    if args.produce is not None:
        from production_flow import run_flow

        raise SystemExit(run_flow(args.produce, args.repeat))

    if not JAR.is_file() or not PLAYWRIGHT.is_file():
        raise SystemExit("먼저 backend bootJar와 frontend npm ci를 실행하세요")
    with tempfile.TemporaryDirectory(prefix="production-fixture-") as temp:
        run(Path(temp))
