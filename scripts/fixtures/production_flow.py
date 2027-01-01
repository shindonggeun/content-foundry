"""1차 확인의 접수부터 완성본까지를 API, orchestrator, worker 세 프로세스로 이어서 확인한다."""
from array import array
from concurrent.futures import ThreadPoolExecutor
from contextlib import ExitStack, contextmanager
import hashlib
import json
import os
from pathlib import Path
import re
import secrets
import shutil
import socket
import subprocess
import sys
import tempfile
import time
import urllib.request

from local_api import Content, DRAFT, LocalApi
from production import (
    DOCKER, IMAGE as POSTGRES, JAR, ROOT, api_env, container, database, database_env, docker, isolated, ready, role, stop_interrupts,
)
from render_preview import WORKER, check_probe, execute, probe_movie

KAFKA = "apache/kafka:4.3.1"
# 공식 이미지를 더는 받을 수 없다(ADR-033). 시험의 TestMinio 와 같다
MINIO = "bitnamilegacy/minio@sha256:6dabb4a2088c9a79908de3bc05f4586c23ad2182c8908e7e3acbf61c1467fb20"
KAFKA_BIN = "/opt/kafka/bin"
KAFKA_ENV = "flow"
BUCKET = "content-foundry-flow"
PARTITIONS = 3
DURATION_MS = sum(scene["durationMs"] for scene in DRAFT["scenes"])
RATE = 48_000
AUDIBLE = 500  # 16비트 표본의 진폭. 시험 목소리는 10000 을 넘고 AAC 가 만드는 잡음은 이보다 훨씬 작다
# 저절로 더 진행하지 않는 상태
SETTLED = {"SUCCEEDED", "FAILED", "CANCELLED", "BLOCKED", "NEEDS_RECONCILIATION", "AWAITING_INPUT"}
GROUPS = {f"content-foundry.{KAFKA_ENV}.{name}" for name in ("render-v1", "orchestrator-v1", "notification-v1")}
REQUESTED = "RENDER_FINAL_REQUESTED render-v1"


def topics(manifest):
    """[manifest] 의 토픽과 보존 기간(ms). 작업 토픽과 workflow.events.v1 은 두 배로 보관하는 .dlt 를 함께 준다."""
    found = {}
    for line in manifest.splitlines():
        if not line.strip() or line.startswith("#"):
            continue
        name, retention = line.split()
        found[name] = int(retention)
        if name.startswith("job.") or name == "workflow.events.v1":
            found[f"{name}.dlt"] = int(retention) * 2
    return found


def redact(text, hidden):
    for secret in filter(None, hidden):
        text = text.replace(secret, "[가림]")
    return text


def expect(actual, wanted, what):
    if actual != wanted:
        raise RuntimeError(f"{what}: {actual} (기대값 {wanted})")


def wait(what, seconds, found, alive=lambda: None):
    """[found] 가 참인 값을 줄 때까지 기다려 그 값을 준다."""
    deadline = time.monotonic() + seconds
    while True:
        alive()
        if value := found():
            return value
        if time.monotonic() > deadline:
            raise TimeoutError(f"{seconds}초 안에 끝나지 않았습니다: {what}")
        time.sleep(1)


def run_in(name, *command):
    result = subprocess.run([*DOCKER, "exec", name, *command], capture_output=True, text=True, timeout=120)
    if result.returncode:
        raise RuntimeError(f"{command[0]} 종료 코드 {result.returncode}: {(result.stderr or result.stdout).strip()[-2000:]}")
    return result.stdout


@contextmanager
def kafka(env):
    """임시 Kafka. 컨테이너와 접속 주소를 준다."""
    with socket.socket() as probe:
        probe.bind(("127.0.0.1", 0))
        port = probe.getsockname()[1]
    # 브로커가 알려 주는 주소로 다시 접속하므로 컨테이너 안과 밖의 포트가 같아야 한다
    settings = {
        "KAFKA_NODE_ID": 1, "KAFKA_PROCESS_ROLES": "broker,controller", "KAFKA_CONTROLLER_LISTENER_NAMES": "CONTROLLER",
        "KAFKA_CONTROLLER_QUORUM_VOTERS": "1@localhost:9093", "KAFKA_LISTENERS": f"PLAINTEXT://:{port},CONTROLLER://:9093",
        "KAFKA_ADVERTISED_LISTENERS": f"PLAINTEXT://127.0.0.1:{port}",
        "KAFKA_LISTENER_SECURITY_PROTOCOL_MAP": "PLAINTEXT:PLAINTEXT,CONTROLLER:PLAINTEXT",
        "KAFKA_OFFSETS_TOPIC_REPLICATION_FACTOR": 1, "KAFKA_AUTO_CREATE_TOPICS_ENABLE": "false",
    }
    options = [option for name, value in settings.items() for option in ("-e", f"{name}={value}")]
    server = f"127.0.0.1:{port}"
    with container("-p", f"127.0.0.1:{port}:{port}", *options, KAFKA, env=env) as name:
        def listening():
            command = [*DOCKER, "exec", name, f"{KAFKA_BIN}/kafka-broker-api-versions.sh", "--bootstrap-server", server]
            return subprocess.run(command, capture_output=True, timeout=60).returncode == 0
        wait("임시 Kafka 기동", 90, listening)

        def create(topic):
            run_in(name, f"{KAFKA_BIN}/kafka-topics.sh", "--bootstrap-server", server, "--create", "--topic", f"content-foundry.{KAFKA_ENV}.{topic[0]}",
                   "--partitions", str(PARTITIONS), "--replication-factor", "1", "--config", f"retention.ms={topic[1]}")
        with ThreadPoolExecutor(4) as pool:
            list(pool.map(create, topics((ROOT / "contracts/kafka/topics.txt").read_text(encoding="utf-8")).items()))
        yield name, server


@contextmanager
def storage(env, access_key, secret_key):
    """임시 MinIO. API 와 worker 에 줄 접속 정보를 준다."""
    keys = {"MINIO_ROOT_USER": access_key, "MINIO_ROOT_PASSWORD": secret_key}
    with container("-p", "127.0.0.1::9000", "-e", "MINIO_ROOT_USER", "-e", "MINIO_ROOT_PASSWORD",
                   "-e", f"MINIO_DEFAULT_BUCKETS={BUCKET}", MINIO, env={**env, **keys}) as name:
        endpoint = "http://" + docker("port", name, "9000/tcp")
        local = urllib.request.build_opener(urllib.request.ProxyHandler({}))

        def serving():
            # 버킷을 만드는 동안 임시 서버가 같은 포트로 떴다 꺼진다. 로그에 주소를 적는 것은 그 뒤의 서버다
            log = subprocess.run([*DOCKER, "logs", name], capture_output=True, text=True, timeout=30)
            if "API: http" not in log.stdout + log.stderr:
                return False
            try:
                with local.open(f"{endpoint}/minio/health/ready", timeout=2) as reply:
                    return reply.status == 200
            except OSError:
                return False
        wait("임시 MinIO 기동", 60, serving)
        yield {"STORAGE_ENDPOINT": endpoint, "STORAGE_REGION": "us-east-1", "STORAGE_BUCKET": BUCKET,
               "STORAGE_ACCESS_KEY": access_key, "STORAGE_SECRET_KEY": secret_key}


class Stack:
    """임시 미들웨어와 세 프로세스. [work] 는 끝나면 부르는 쪽이 지운다."""

    def __init__(self, work, browser):
        self.work, self.browser = work, browser
        self.closing = ExitStack()
        self.logs = []
        self.running = {}
        self.abandoned = set()
        self.hidden = []
        self.api = self.postgres = self.broker = None

    def start(self):
        """[closing] 을 나갈 때 띄운 것을 거꾸로 끝낸다."""
        enter = self.closing.enter_context
        env = isolated(self.work)
        login = "fixture-" + secrets.token_hex(5)
        db_password, password, access_key, secret_key = self.hidden = [secrets.token_hex(24) for _ in range(4)]
        self.postgres, db_port = enter(database(env, db_password))
        self.broker, self.server = enter(kafka(env))
        shared = {**env, **database_env(db_port, db_password)}
        stored = enter(storage(env, access_key, secret_key))
        bus = {"KAFKA_BOOTSTRAP_SERVERS": self.server, "KAFKA_ENV": KAFKA_ENV}
        self.render_root = self.work / "render"
        self.worker_env = {
            **shared, **bus, **stored, "SPRING_PROFILES_ACTIVE": "worker", "PROVIDER_MODE": "fake", "WORKER_TYPES": "RENDER_FINAL",
            "RENDER_WORKER_DIR": str(WORKER), "RENDER_WORK_ROOT": str(self.render_root), "REMOTION_BROWSER_EXECUTABLE": self.browser,
        }
        # migration 은 API 만 하므로 먼저 띄운다
        port = ready(self.launch("api", {**shared, **stored, **api_env(login, password), "FIRST_REVIEW_ACCEPT": "true"}), self.logs[-1])
        self.await_started(self.launch("orchestrator", {**shared, **bus, "SPRING_PROFILES_ACTIVE": "orchestrator"}))
        self.start_worker()
        self.api = LocalApi(port)
        self.api.login(login, password)
        self.hidden += self.api.secrets

    def launch(self, name, env):
        log = self.work / f"{name}-{len(self.logs) + 1}.log"
        self.logs.append(log)
        self.running[name] = process = self.closing.enter_context(role(log, self.work, env))
        return process

    def await_started(self, process):
        log = self.logs[-1]

        def started():
            if process.poll() is not None:
                raise RuntimeError(f"프로세스가 기동하지 못했습니다: {log.name}")
            return "Started ContentFoundryApplication" in log.read_text(errors="replace")
        wait(f"기동 {log.name}", 90, started)

    def start_worker(self):
        self.await_started(self.launch("worker", self.worker_env))

    def kill_worker(self):
        """정상 종료의 기회를 주지 않는다."""
        worker = self.running.pop("worker")
        worker.kill()
        worker.wait()
        # 쓰던 폴더는 남는다. 다른 worker 가 쓰는 폴더일 수 있어 24시간이 지난 뒤에 뜨는 worker 가 지운다(RemotionEngine)
        self.abandoned |= self.render_folders()

    def render_folders(self):
        return {path.name for path in self.render_root.iterdir() if path.is_dir()}

    def alive(self):
        for name, process in self.running.items():
            if process.poll() is not None:
                raise RuntimeError(f"{name} 프로세스가 끝났습니다. 종료 코드 {process.returncode}")

    def render_processes(self):
        """실행기와 그 아래의 Chromium, FFmpeg. 명령이나 환경에 작업 폴더가 있다. PID 마다 명령을 준다."""
        marker = os.fsencode(self.render_root) + b"/render-"
        found = {}
        for process in Path("/proc").glob("[0-9]*"):
            try:
                command = (process / "cmdline").read_bytes()
                if marker in command or marker in (process / "environ").read_bytes():
                    found[int(process.name)] = command.split(b"\0")
            except OSError:
                continue
        return found

    def drawing(self):
        """프레임을 그리고 있다. 목소리만 재는 앞 단계에는 --tabs 가 없다."""
        return any(b"--tabs" in command for command in self.render_processes().values())

    def rows(self, query):
        """[query] 에는 서버가 만든 UUID 만 끼운다."""
        wrapped = f"SELECT coalesce(json_agg(found), '[]') FROM ({query}) found"
        return json.loads(run_in(self.postgres, "psql", "-U", "postgres", "-v", "ON_ERROR_STOP=1", "-Atc", wrapped))

    def dead_letters(self):
        """읽지 못해 .dlt 로 옮긴 레코드 수. .dlt 는 아무도 읽지 않아 lag 에 나오지 않는다."""
        command = [f"{KAFKA_BIN}/kafka-get-offsets.sh", "--bootstrap-server", self.server, "--topic", rf"content-foundry\.{KAFKA_ENV}\..*\.dlt"]
        return sum(int(line.rsplit(":", 1)[1]) for line in run_in(self.broker, *command).split())

    def groups(self):
        command = [f"{KAFKA_BIN}/kafka-consumer-groups.sh", "--bootstrap-server", self.server, "--describe", "--all-groups"]
        return run_in(self.broker, *command)


STATE_QUERIES = {
    "jobs": "SELECT id, channel_id, subject_id, type, status, attempt, max_attempts, dispatch_generation, last_error_code, "
            "next_run_at, lease_until, created_at, updated_at FROM jobs ORDER BY created_at",
    "attempts": "SELECT job_id, attempt_no, dispatch_generation, started_at, ended_at, outcome, error_code FROM job_attempts ORDER BY started_at",
    "outbox": "SELECT event_id, event_type, topic_suffix, job_id, dispatch_generation, status, created_at, sent_at FROM outbox_events ORDER BY created_at",
    "inbox": "SELECT consumer_role, event_id, outcome, reason, processed_at FROM inbox_events ORDER BY processed_at",
    "productions": "SELECT id, content_id, revision_id, production_no, created_at FROM productions ORDER BY created_at",
    "renders": "SELECT id, production_id, job_id, asset_id, created_at FROM renders ORDER BY created_at",
    "contents": "SELECT id, state, version FROM contents ORDER BY created_at",
}


def lag(described):
    """`kafka-consumer-groups --describe` 의 표에서 [GROUPS] 가 아직 확정하지 않은 레코드 수. 확정한 적이 없는 파티션은 끝까지 센다."""
    total = 0
    columns = []
    seen = set()
    for line in described.splitlines():
        fields = line.split()
        if fields[:2] == ["GROUP", "TOPIC"]:
            columns = fields
        elif columns and len(fields) == len(columns):
            row = dict(zip(columns, fields))
            seen.add(row["GROUP"])
            total += int(row["LOG-END-OFFSET"] if row["LAG"] == "-" else row["LAG"])
    if absent := GROUPS - seen:
        raise ValueError(f"구독하지 않는 consumer group 이 있습니다: {sorted(absent)}")
    return total


class Round:
    """채널 하나에서 네 콘텐츠를 만든다. 되풀이할 때마다 새 채널을 쓴다."""

    def __init__(self, stack, number, clips, output, report):
        self.stack, self.api, self.number, self.output, self.report = stack, stack.api, number, output, report
        self.channel = self.api.create_channel()
        durations = [scene["durationMs"] for scene in DRAFT["scenes"]]
        paths = [clips / f"clip-{index + 1}.mp4" for index in range(len(durations))]
        self.clips = [self.api.upload(self.channel, path, duration) for path, duration in zip(paths, durations)]
        self.other = self.api.upload(self.channel, clips / "clip-other.mp4", durations[0])
        self.expected = {}

    def run(self):
        for name, check in [("once", self.accept_once), ("restart", self.survive_restart_and_edit),
                            ("replaced", self.replace_video), ("settled", self.settle)]:
            self.report["stage"] = f"{self.number}회 {name}"
            started = time.monotonic()
            facts = check()
            self.report["checks"].append({"round": self.number, "check": name, "seconds": round(time.monotonic() - started, 1), **facts})
            print(f"{self.number}회 {name} 통과 ({time.monotonic() - started:.0f}초)", flush=True)

    def content(self, label):
        return Content(self.api, self.channel, self.clips, label)

    def accept(self, content):
        reviewed = content.review()
        return reviewed, content.accept(reviewed)

    def job(self, accepted):
        return self.api.get(f"/jobs/{accepted['jobId']}")

    def ended(self, accepted, seconds):
        def found():
            job = self.job(accepted)
            return job if job["status"] in SETTLED else None
        return wait(f"작업 {accepted['jobId']}", seconds, found, self.stack.alive)

    def rendering(self, accepted):
        """실행기가 이 작업의 프레임을 그리기 시작할 때까지 기다린다. 자리가 하나라 렌더는 한 번에 하나다."""
        def found():
            job = self.job(accepted)
            if job["status"] in SETTLED:
                raise RuntimeError(f"렌더를 보기 전에 끝났습니다: {job['status']} {job['lastErrorCode']}")
            return job["status"] == "RUNNING" and self.stack.drawing()
        wait(f"렌더 시작 {accepted['jobId']}", 180, found, self.stack.alive)

    def ends_as(self, content, accepted, status, error, attempts, state, events):
        """작업이 [attempts] 의 시도로 끝나고 콘텐츠의 제작은 하나다. [events] 는 [settle] 이 비교할 이 작업의 이벤트다."""
        self.expected[accepted["jobId"]] = {"status": status, "attempt": len(attempts), "events": sorted(events)}
        job = self.ended(accepted, 600)
        seen = [attempt["errorCode"] or attempt["outcome"] for attempt in job["attempts"]]
        expect((job["status"], job["lastErrorCode"], seen), (status, error, attempts), "합성 작업")
        expect(self.productions(content), [accepted["productionId"]], "제작")
        expect(content.state, state, "콘텐츠 상태")

    def finished(self, content, accepted, attempts):
        """완성본이 하나만 있다. 완성본의 파일 ID 를 준다."""
        events = [f"{REQUESTED} ACCEPTED"] * len(attempts) + ["JOB_SUCCEEDED orchestrator-v1 ACCEPTED"]
        self.ends_as(content, accepted, "SUCCEEDED", None, attempts, "REVIEW_REQUIRED", events)
        renders = self.renders(content)
        expect([(render["production_id"], render["job_id"]) for render in renders], [(accepted["productionId"], accepted["jobId"])], "완성본")
        return renders[0]["asset_id"]

    def renders(self, content):
        return self.stack.rows(f"SELECT r.production_id, r.job_id, r.asset_id FROM renders r JOIN productions p ON p.id = r.production_id WHERE p.content_id = '{content.id}'")

    def productions(self, content):
        return [row["id"] for row in self.stack.rows(f"SELECT id FROM productions WHERE content_id = '{content.id}' ORDER BY production_no")]

    def accept_once(self):
        content = self.content(f"{self.number}회 한 번")
        reviewed = content.review()
        key = secrets.token_hex(16)
        # 두 번 누른 요청이 겹쳐 도착한다
        with ThreadPoolExecutor(2) as pool:
            first, second = pool.map(lambda _: content.accept(reviewed, key), range(2))
        expect(second, first, "같은 키로 다시 보낸 접수")
        identity = [first["productionId"], first["jobId"]]
        again = content.accept(reviewed)
        expect([again["productionId"], again["jobId"]], identity, "새 키로 다시 보낸 접수")
        asset = self.finished(content, first, ["SUCCEEDED"])
        done = content.accept(reviewed)
        expect([done["productionId"], done["jobId"], done["finished"]], [*identity, True], "끝난 뒤 다시 보낸 접수")
        expect(len(self.renders(content)), 1, "끝난 뒤 다시 보낸 뒤의 완성본")
        return self.check_movie(asset, f"{self.number}-once.mp4")

    def survive_restart_and_edit(self):
        """렌더하는 worker 를 끝낸다. worker 가 없는 동안 다른 제작을 접수하고 대본을 고친 뒤 새 worker 를 띄운다."""
        survivor = self.content(f"{self.number}회 재시작")
        _, survived = self.accept(survivor)
        self.rendering(survived)
        self.stack.kill_worker()
        job = self.job(survived)
        expect((job["status"], [attempt["outcome"] for attempt in job["attempts"]]), ("RUNNING", [None]), "강제로 끝낸 직후의 작업")
        wait("남은 렌더 프로세스 종료", 30, lambda: not self.stack.render_processes())

        edited = self.content(f"{self.number}회 대본 수정")
        reviewed, stale = self.accept(edited)
        edited.edit_script()
        expect(edited.accept(reviewed, expect=409)["code"], "CONTENT_STATE_CONFLICT", "대본을 고친 뒤 다시 보낸 접수")
        self.stack.start_worker()

        asset = self.finished(survivor, survived, ["LEASE_EXPIRED", "SUCCEEDED"])
        facts = self.check_movie(asset, f"{self.number}-restart.mp4")
        self.ends_as(edited, stale, "BLOCKED", "APPROVAL_STALE", [], "SCRIPT_READY", [f"{REQUESTED} IGNORED APPROVAL_STALE"])
        expect(self.renders(edited), [], "대본을 고친 제작의 완성본")
        return facts

    def replace_video(self):
        content = self.content(f"{self.number}회 영상 교체")
        reviewed, stale = self.accept(content)
        self.rendering(stale)
        content.link(content.revision["scenes"][0], self.other)
        expect(content.accept(reviewed, expect=409)["code"], "APPROVAL_STALE", "영상을 바꾼 뒤 다시 보낸 접수")
        events = [f"{REQUESTED} ACCEPTED", "JOB_FAILED orchestrator-v1 ACCEPTED"]
        self.ends_as(content, stale, "FAILED", "PRODUCTION_SUPERSEDED", ["PRODUCTION_SUPERSEDED"], "ASSETS_PENDING", events)
        expect(self.renders(content), [], "영상을 바꾼 제작의 완성본")
        return {}

    def settle(self):
        """접수한 작업이 모두 정해진 대로 끝났다. 명령과 결과는 한 번씩만 오갔고 남은 이벤트, 레코드, 렌더의 파일과 프로세스가 없다."""
        channel = f"channel_id = '{self.channel}'"
        seen = {}

        def clean():
            seen.update({
                "시도": len(self.stack.rows(f"SELECT id FROM job_attempts WHERE {channel} AND ended_at IS NULL")),
                "보낼 이벤트": len(self.stack.rows(f"SELECT event_id FROM outbox_events WHERE {channel} AND status <> 'SENT'")),
                "읽지 않은 레코드": lag(self.stack.groups()),
                "작업 폴더": sorted(self.stack.render_folders() - self.stack.abandoned),
                "렌더 프로세스": len(self.stack.render_processes()),
            })
            return not any(seen.values())
        try:
            wait("남은 작업 정리", 60, clean, self.stack.alive)
        except TimeoutError as late:
            raise RuntimeError(f"끝난 뒤 남은 것이 있습니다: { {name: value for name, value in seen.items() if value} }") from late
        expect(self.stack.dead_letters(), 0, "DLT 로 옮긴 레코드")
        expect(self.stack.rows("SELECT scope, channel_id FROM production_pause_state WHERE paused"), [], "제작 정지")
        # 알림처럼 작업의 진행과 관계없는 이벤트는 비교하지 않는다
        jobs = self.stack.rows(f"""
            SELECT j.id, j.status, j.attempt, coalesce(json_agg(concat_ws(' ', o.event_type, i.consumer_role, i.outcome, i.reason))
                FILTER (WHERE o.topic_suffix LIKE 'job.%' OR o.topic_suffix = 'workflow.events.v1'), '[]') AS events
            FROM jobs j LEFT JOIN outbox_events o ON o.job_id = j.id LEFT JOIN inbox_events i ON i.event_id = o.event_id
            WHERE j.{channel} GROUP BY j.id""")
        expect({job.pop("id"): {**job, "events": sorted(job["events"])} for job in jobs}, self.expected, "채널의 작업과 이벤트")
        movies = self.stack.rows(f"SELECT id FROM assets WHERE {channel} AND kind = 'VIDEO' AND source_mode <> 'MANUAL_IMPORT'")
        expect(len(movies), 2, "채널에 기록된 완성본 파일")
        return {}

    def check_movie(self, asset, name):
        """API 로 받은 완성본이 기록과 같고 끝까지 재생되며 장면마다 목소리가 있다."""
        record = self.api.get(f"/assets/{asset}")
        expect(record["status"], "READY", "완성본 파일")
        data = self.api.call("GET", f"/assets/{asset}/content").body
        expect(hashlib.sha256(data).hexdigest(), record["sha256"], "완성본의 해시")
        movie = self.output / name
        movie.write_bytes(data)
        env = isolated(self.stack.work)
        check_probe(json.loads(probe_movie(movie, env)), DURATION_MS)
        pcm = execute(["ffmpeg", "-nostdin", "-v", "error", "-xerror", "-i", str(movie), "-map", "0:v:0", "-f", "null", "-",
                       "-map", "0:a:0", "-ac", "1", "-ar", str(RATE), "-f", "s16le", "pipe:1"], env)
        check_voices(pcm)
        return {"movie": name, "bytes": len(data)}


def check_voices(pcm):
    """[pcm] 은 16비트 모노다. 장면마다 말소리만큼 큰 표본이 있어야 한다."""
    samples = array("h", pcm)
    if sys.byteorder == "big":
        samples.byteswap()
    start = 0
    for number, scene in enumerate(DRAFT["scenes"], 1):
        end = start + scene["durationMs"] * RATE // 1000
        peak = max(map(abs, samples[start:end]), default=0)
        if peak < AUDIBLE:
            raise ValueError(f"장면 {number}에 목소리가 없습니다. 최대 진폭 {peak}")
        start = end


def missing():
    """시험에 필요한데 없는 것. 내려받지는 않는다."""
    found = []
    if not JAR.is_file():
        found.append("backend 의 bootJar")
    if not (WORKER / "node_modules").is_dir():
        found.append("workers/render 의 npm ci")
    found += [tool for tool in ("java", "node", "ffmpeg", "ffprobe") if not shutil.which(tool)]
    if not shutil.which(os.environ.get("REMOTION_BROWSER_EXECUTABLE", "chromium")):
        found.append("Chromium (REMOTION_BROWSER_EXECUTABLE)")
    for image in (POSTGRES, KAFKA, MINIO):
        if subprocess.run([*DOCKER, "image", "inspect", image], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL).returncode:
            found.append(f"docker pull {image}")
    return found


def keep_evidence(stack, output, report):
    """작업의 상태와 세 프로세스의 로그를 비밀값을 가려 남긴다. 하나를 읽지 못해도 나머지는 남긴다."""
    state = {}
    for name, query in STATE_QUERIES.items() if stack.postgres else ():
        try:
            state[name] = stack.rows(query)
        except (OSError, RuntimeError, ValueError, subprocess.SubprocessError) as unread:
            state[name] = f"읽지 못했습니다: {unread}"
    texts = {"state.json": json.dumps(state, ensure_ascii=False, indent=2)}
    if stack.broker:
        try:
            texts["kafka-groups.txt"] = stack.groups()
        except (OSError, RuntimeError, subprocess.SubprocessError) as unread:
            texts["kafka-groups.txt"] = f"읽지 못했습니다: {unread}"
    for log in [*stack.logs, stack.work / "render/last-failure.log"]:
        if log.is_file():
            texts[log.name] = log.read_text(errors="replace")
    for name, text in texts.items():
        (output / name).write_text(redact(text, stack.hidden) + "\n", encoding="utf-8")
    report["evidence"] = sorted(texts)


def run_flow(root, repeat):
    if lacking := missing():
        print("먼저 준비하세요: " + ", ".join(lacking), file=sys.stderr)
        return 1
    root.mkdir(parents=True, exist_ok=True)
    output = Path(tempfile.mkdtemp(prefix="flow-", dir=root.resolve()))
    report = {"repeat": repeat, "stage": "prepare", "checks": []}
    # Chromium 의 소켓 경로 한도 때문에 짧아야 하고(RemotionSettings), 렌더의 파일은 메모리에 두지 않는다
    with tempfile.TemporaryDirectory(prefix="cf-", dir="/var/tmp") as temp:
        work = Path(temp)
        browser = str(Path(shutil.which(os.environ.get("REMOTION_BROWSER_EXECUTABLE", "chromium"))).absolute())
        stack = Stack(work, browser)
        try:
            with stack.closing:
                try:
                    clips = work / "clips"
                    clips.mkdir()
                    execute(["node", str(Path(__file__).with_name("scene-clips.mjs")), str(clips)], isolated(work))
                    stack.start()
                    for number in range(1, repeat + 1):
                        Round(stack, number, clips, output, report).run()
                except (Exception, KeyboardInterrupt):
                    stop_interrupts()
                    print("멈췄습니다. 상태를 모으고 정리합니다", file=sys.stderr, flush=True)
                    # 프로세스와 컨테이너를 끝내기 전에 읽는다
                    keep_evidence(stack, output, report)
                    raise
            report.update(status="passed", stage="complete")
        except (Exception, KeyboardInterrupt) as failure:
            report.update(status="failed", error=redact(f"{type(failure).__name__}: {failure}", stack.hidden))
        path = output / "report.json"
        path.write_text(json.dumps(report, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    print(path)
    if "error" in report:
        print(report["error"], file=sys.stderr)
        return 1
    return 0
