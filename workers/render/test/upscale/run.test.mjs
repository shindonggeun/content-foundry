import assert from 'node:assert/strict';
import {execFileSync} from 'node:child_process';
import {mkdtempSync, readFileSync, readdirSync, rmSync} from 'node:fs';
import {tmpdir} from 'node:os';
import {join} from 'node:path';
import {test} from 'node:test';
import {fileURLToPath} from 'node:url';

const script = fileURLToPath(new URL('../../scripts/upscale/run.mjs', import.meta.url));

test('실제 무음 영상의 확대 결과와 두 패널 비교 영상을 만들고 이전 실행을 보존한다', t => {
  const root = mkdtempSync(join(tmpdir(), 'offline upscale-'));
  t.after(() => rmSync(root, {recursive: true, force: true}));
  for (let i = 0; i < 2; i++) execFileSync(process.execPath, [script, root]);
  const runs = readdirSync(root);
  assert.equal(runs.length, 2);
  for (const name of runs) {
    const dir = join(root, name);
    const report = JSON.parse(readFileSync(join(dir, 'report.json'), 'utf8'));
    assert.equal(report.passed, true);
    assert.equal(report.before.frames, 72);
    assert.deepEqual(report.after, {...report.before, width: 1080, height: 1920});
    const {streams} = JSON.parse(execFileSync('ffprobe', [
      '-v', 'error', '-count_frames', '-show_entries', 'stream=width,height,nb_read_frames',
      '-of', 'json', join(dir, 'comparison.mp4'),
    ], {encoding: 'utf8'}));
    assert.deepEqual(streams, [{width: 1920, height: 480, nb_read_frames: '72'}]);
  }
});
