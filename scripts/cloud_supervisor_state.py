"""Persistent, same-host authority and operation journal for the Codex supervisor."""

import hashlib
import json
import os
import re
import sqlite3
import subprocess
import time
import uuid
from contextlib import contextmanager
from pathlib import Path


NO_CONSOLE_WINDOW = subprocess.CREATE_NO_WINDOW if os.name == "nt" else 0


class SupervisorError(Exception):
    def __init__(self, code, message):
        super().__init__(message)
        self.code = code


def uuid_text(value):
    if value and re.fullmatch(r"[0-9a-fA-F]{8}(?:-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}", value):
        return str(uuid.UUID(value))
    return None


def current_thread(env=None):
    env = os.environ if env is None else env
    return uuid_text(env.get("CODEX_THREAD_ID"))


def workspace():
    def git(*args):
        return subprocess.check_output(["git", *args], encoding="utf-8",
                                       creationflags=NO_CONSOLE_WINDOW).strip()

    remote = git("remote", "get-url", "origin")
    match = re.fullmatch(r"(?:https?://github\.com/|ssh://git@github\.com/|git@github\.com:)"
                         r"([\w.-]+/[\w.-]+?)(?:\.git)?/?", remote, re.ASCII | re.IGNORECASE)
    if not match:
        raise SupervisorError("REPOSITORY_UNVERIFIED", "origin의 GitHub 저장소를 확인할 수 없습니다.")
    repo = match[1].lower()
    common = Path(git("rev-parse", "--path-format=absolute", "--git-common-dir")).resolve()
    scope = hashlib.sha256(os.fsencode(f"{repo}\n{os.path.normcase(common)}")).hexdigest()[:24]
    state = Path.home() / ".codex" / "cloud-supervisor" / scope
    return repo, common, state, Path(git("rev-parse", "--show-toplevel"))


@contextmanager
def lock(path, *, wait=0):
    path.parent.mkdir(parents=True, exist_ok=True, mode=0o700)
    with path.open("a+b") as stream:
        if os.name == "nt":
            import msvcrt

            def acquire():
                stream.seek(0)
                msvcrt.locking(stream.fileno(), msvcrt.LK_NBLCK, 1)
        else:
            import fcntl

            def acquire():
                fcntl.flock(stream, fcntl.LOCK_EX | fcntl.LOCK_NB)

        deadline = time.monotonic() + wait
        while True:
            try:
                acquire()
                break
            except OSError as error:
                if time.monotonic() >= deadline:
                    raise SupervisorError("BUSY", "다른 실행이 완료될 때까지 잠금이 유지됩니다.") from error
                time.sleep(0.1)
        yield  # Closing the descriptor releases the lock, including on process death.


SCHEMA = """
CREATE TABLE IF NOT EXISTS ownership (
    id INTEGER PRIMARY KEY CHECK(id=1), thread TEXT NOT NULL,
    generation INTEGER NOT NULL, phase TEXT NOT NULL, activity REAL NOT NULL
);
CREATE TABLE IF NOT EXISTS history (
    id INTEGER PRIMARY KEY, previous TEXT, current TEXT NOT NULL,
    generation INTEGER NOT NULL, action TEXT NOT NULL, at REAL NOT NULL
);
CREATE TABLE IF NOT EXISTS settings (key TEXT PRIMARY KEY, value TEXT NOT NULL);
CREATE TABLE IF NOT EXISTS worker (
    slot TEXT PRIMARY KEY, thread TEXT UNIQUE NOT NULL, role TEXT NOT NULL,
    environment TEXT NOT NULL, revision TEXT NOT NULL, status TEXT NOT NULL,
    evidence TEXT NOT NULL
);
CREATE TABLE IF NOT EXISTS job (
    issue INTEGER PRIMARY KEY, branch TEXT UNIQUE NOT NULL, paths TEXT NOT NULL,
    state TEXT NOT NULL, slot TEXT REFERENCES worker(slot), pr INTEGER UNIQUE,
    observation TEXT, evidence TEXT, added REAL NOT NULL
);
CREATE TABLE IF NOT EXISTS effect (
    id INTEGER PRIMARY KEY, kind TEXT NOT NULL, target TEXT NOT NULL,
    generation INTEGER NOT NULL, state TEXT NOT NULL, detail TEXT, at REAL NOT NULL
);
"""


class Store:
    def __init__(self, root):
        self.root = root
        self.file = root / "supervisor.sqlite3"

    @contextmanager
    def connect(self, *, read_only=False):
        if read_only and not self.file.is_file():
            yield None
            return
        address = self.file.as_uri() + "?mode=ro" if read_only else self.file
        db = sqlite3.connect(address, uri=read_only, timeout=10)
        db.row_factory = sqlite3.Row
        db.execute("PRAGMA foreign_keys=ON")
        try:
            with db:
                if not read_only:
                    db.executescript(SCHEMA)
                db.execute("BEGIN" if read_only else "BEGIN IMMEDIATE")
                yield db
        finally:
            db.close()

    @contextmanager
    def writer(self, *, wait=0):
        with lock(self.root / "authority.lock", wait=wait):
            yield

    def enter(self, thread):
        if not thread:
            raise SupervisorError("IDENTITY_UNAVAILABLE", "대상 저장소를 연 로컬 Codex 채팅에서 다시 호출하세요. 조회는 status로 할 수 있습니다.")
        with self.writer(wait=5), self.connect() as db:
            previous = owner(db)
            recover(db)
            if previous and previous["thread"] == thread:
                return "unchanged"
            generation = previous["generation"] + 1 if previous else 1
            action = "takeover" if previous else "registered"
            db.execute("REPLACE INTO ownership VALUES (1,?,?,?,?)", (thread, generation, "active", time.time()))
            db.execute("INSERT INTO history(previous,current,generation,action,at) VALUES (?,?,?,?,?)",
                       (previous["thread"] if previous else None, thread, generation, action, time.time()))
            return action


def owner(db):
    row = db.execute("SELECT thread,generation,phase,activity FROM ownership").fetchone() if db else None
    return dict(row) if row else None


def authorize(db, thread, *, generation=None, scheduler=False, prepared=False):
    registered = owner(db)
    if not registered or not thread or registered["thread"] != thread or (
        generation is not None and registered["generation"] != generation
    ):
        raise SupervisorError("STALE_OWNER", "현재 감독의 세션과 권한 세대를 확인하세요.")
    if not prepared and registered["phase"] != "active":
        raise SupervisorError("HANDOFF_PREPARED", "감독 인계 준비 중입니다.")
    if not scheduler:
        db.execute("UPDATE ownership SET activity=? WHERE id=1", (time.time(),))
    return registered


def setting(db, key, default=None):
    row = db.execute("SELECT value FROM settings WHERE key=?", (key,)).fetchone() if db else None
    return json.loads(row[0]) if row else default


def valid_assignment_summary(value):
    return (isinstance(value, str) and bool(value.strip()) and value.isprintable()
            and "?" not in value and "\ufffd" not in value)


def save(db, key, value):
    if key.startswith("summary:") and not valid_assignment_summary(value):
        raise SupervisorError("ASSIGNMENT_SUMMARY_INVALID", "작업명을 깨진 문자 없이 한 줄의 UTF-8 파일로 준비하세요.")
    db.execute("REPLACE INTO settings VALUES (?,?)", (key, json.dumps(value, ensure_ascii=False)))


def rows(db, query):
    return [dict(row) for row in db.execute(query)] if db else []


def recover(db):
    # Under the authority lock, any uncommitted outcome belongs to a dead launcher.
    db.execute("UPDATE job SET state='UNKNOWN' WHERE state='SUBMITTING'")
    db.execute("UPDATE effect SET state='UNKNOWN' WHERE state='IN_FLIGHT'")


def journal(db, kind, target, generation):
    pending = db.execute("SELECT 1 FROM effect WHERE kind=? AND target=? AND state='UNKNOWN'",
                         (kind, str(target))).fetchone()
    if pending:
        raise SupervisorError("RECONCILE_REQUIRED", "이전 외부 요청 결과를 대조해야 합니다.")
    return db.execute("INSERT INTO effect(kind,target,generation,state,at) VALUES (?,?,?,'IN_FLIGHT',?)",
                      (kind, str(target), generation, time.time())).lastrowid


def outcome(db, effect, state, detail):
    db.execute("UPDATE effect SET state=?,detail=? WHERE id=?", (state, detail, effect))
