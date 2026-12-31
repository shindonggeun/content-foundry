// Kotlin worker 가 부르는 방식 그대로 render-job.mjs 를 실행해 결과 파일, 종료 코드, 중단을 확인한다.
import assert from 'node:assert/strict';
import {spawn} from 'node:child_process';
import {createHash} from 'node:crypto';
import {copyFile, mkdir, mkdtemp, readdir, readFile, rm, writeFile} from 'node:fs/promises';
import {tmpdir} from 'node:os';
import {join} from 'node:path';
import {setTimeout as sleep} from 'node:timers/promises';
import {workerDir} from '../src/render-tools.ts';
import {encodeWav, shapePicture, speechLikeVoice} from './sample-media.mjs';

const target = {width: 1080, height: 1920, fps: 30, durationMs: 4_000};
const sha256 = (bytes) => createHash('sha256').update(bytes).digest('hex');
const root = await mkdtemp(join(tmpdir(), 'render-job-'));

async function createJob(name, {silent = false, changed = false, text = '화면 뒤에서는\n많은 일이 일어납니다'} = {}) {
  const jobDir = join(root, name);
  for (const folder of ['input', 'out', 'tmp']) await mkdir(join(jobDir, folder), {recursive: true});
  const spoken = speechLikeVoice('화면 뒤에서는\n많은 일이 일어납니다');
  const wav = silent ? encodeWav(new Int16Array(spoken.durationMs * 48)) : spoken.wav;
  const files = {'picture.png': shapePicture(0, target.width, target.height), 'voice.wav': wav};
  for (const [file, bytes] of Object.entries(files)) await writeFile(join(jobDir, 'input', file), bytes);
  const startMs = Math.floor((target.durationMs - spoken.durationMs) / 2);
  await writeFile(join(jobDir, 'timeline.json'), JSON.stringify({
    schemaVersion: 1, target,
    assets: [
      {id: 'picture', kind: 'IMAGE', file: 'picture.png', sha256: changed ? '0'.repeat(64) : sha256(files['picture.png']), rightsStatus: 'NOT_PUBLISHABLE'},
      {id: 'voice', kind: 'AUDIO', file: 'voice.wav', sha256: sha256(wav), durationMs: spoken.durationMs, rightsStatus: 'NOT_PUBLISHABLE'},
    ],
    tracks: {
      scenes: [{startMs: 0, endMs: target.durationMs, assetId: 'picture', motion: 'zoom-in'}],
      captions: [{startMs, endMs: target.durationMs, text, voiceAssetId: 'voice'}],
    },
  }));
  return jobDir;
}

function start(jobDir) {
  const child = spawn(process.execPath, ['scripts/render-job.mjs', jobDir, '--tabs', '64'], {
    cwd: workerDir, env: {...process.env, TMPDIR: join(jobDir, 'tmp')}, stdio: ['pipe', 'ignore', 'inherit'],
  });
  return {child, exited: new Promise((resolve) => child.on('exit', (code) => resolve(code)))};
}
const run = (jobDir) => start(jobDir).exited;
const readJson = async (jobDir, file) => JSON.parse(await readFile(join(jobDir, 'out', file), 'utf8'));

/** 실행 중인 자손의 pid 와 명령줄. 끝났지만 거두지 않은 프로세스는 명령줄이 비어 빠진다. */
async function descendantsOf(root) {
  const children = new Map();
  for (const pid of (await readdir('/proc')).filter((name) => /^\d+$/.test(name))) {
    const stat = await readFile(`/proc/${pid}/stat`, 'utf8').catch(() => '');
    const parent = stat.slice(stat.lastIndexOf(')') + 2).split(' ')[1];
    children.set(parent, [...children.get(parent) ?? [], pid]);
  }
  const found = new Map();
  for (const queue = [String(root)]; queue.length;) {
    for (const pid of children.get(queue.pop()) ?? []) {
      queue.push(pid);
      const command = await commandOf(pid);
      if (command) found.set(pid, command);
    }
  }
  return found;
}
const commandOf = (pid) => readFile(`/proc/${pid}/cmdline`, 'utf8').catch(() => '');

async function until(what, check) {
  for (let tries = 0; !await check(); tries += 1) {
    assert(tries < 240, `Timed out waiting: ${what}`);
    await sleep(250);
  }
}

try {
  const first = await createJob('first');
  assert.equal(await run(first), 0);
  const video = await readFile(join(first, 'out/video.mp4'));
  const report = await readJson(first, 'video.json');
  assert.equal(report.sha256, sha256(video));
  assert.equal(report.timelineSha256, sha256(await readFile(join(first, 'timeline.json'))));
  assert(Number.isFinite(report.checks.loudnessLufs));

  // 저장까지 하고 멈춘 실행의 영상은 다시 인코딩하지 않는다.
  async function reuses() {
    const jobDir = await createJob('again');
    await copyFile(join(first, 'out/video.mp4'), join(jobDir, 'existing.mp4'));
    assert.equal(await run(jobDir), 0);
    assert.equal((await readJson(jobDir, 'video.json')).sha256, report.sha256);
  }
  async function rejects(name, change, stage, ...problems) {
    const jobDir = await createJob(name, change);
    assert.equal(await run(jobDir), 3);
    const failure = await readJson(jobDir, 'failure.json');
    assert.deepEqual([failure.stage, failure.problems], [stage, problems]);
    assert.deepEqual(await readdir(join(jobDir, 'out')), ['failure.json']);
  }
  await Promise.all([reuses(), rejects('silent', {silent: true}, 'CHECK', {code: 'VIDEO_SILENT'}),
    rejects('changed', {changed: true}, 'INPUT', {code: 'INPUT_FILE_UNUSABLE', sceneNo: 1})]);
  // 자막 넘침은 브라우저의 오류 문구로 알아본다. 한 줄 22자를 넘기면 브라우저까지 가지 않는다.
  await rejects('overflow', {text: 'W'.repeat(22)}, 'INPUT', {code: 'CAPTION_OVERFLOW', sceneNo: 1});

  // 부모가 강제로 죽거나 신호를 보내면 브라우저와 FFmpeg 까지 끝나야 한다. 프로세스는 /proc 으로 찾으므로 Linux 에서만 본다.
  async function stops(name, running, stop, expected) {
    const {child, exited} = start(await createJob(name));
    let before = new Map();
    await until(`${name} to run ${running}`, async () => {
      before = await descendantsOf(child.pid);
      return [...before.values()].some((command) => running.test(command));
    });
    stop(child);
    assert.equal(await exited, expected);
    await until(`${name} to leave no process`, async () => {
      for (const [pid, command] of before) if (await commandOf(pid) === command) return false;
      return true;
    });
  }
  if (process.platform === 'linux') {
    await Promise.all([
      stops('parent', /chrom|headless/i, ({stdin}) => stdin.destroy(), 1),
      stops('signal', /libx264/, (child) => child.kill('SIGTERM'), 143),
    ]);
  }
  console.log('render-job: 성공, 재사용, 거절, 중단을 확인했습니다');
} finally {
  await rm(root, {recursive: true, force: true});
}
