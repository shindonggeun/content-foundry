import assert from 'node:assert/strict';
import {execFileSync} from 'node:child_process';
import {mkdtempSync, readFileSync, readdirSync, rmSync, writeFileSync} from 'node:fs';
import {tmpdir} from 'node:os';
import {basename, dirname, join} from 'node:path';
import {test} from 'node:test';
import {fileURLToPath} from 'node:url';

const script = fileURLToPath(new URL('../scripts/thumbnail-candidates.mjs', import.meta.url));
const width = 90;
const height = 160;
const fps = 10;

function fixture(t, count, timing = []) {
  const root = mkdtempSync(join(tmpdir(), 'thumbnail candidates-'));
  t.after(() => rmSync(root, {recursive: true, force: true}));
  const video = join(root, 'silent source.mp4');
  const output = join(root, 'output');
  // 프레임마다 밝기가 달라 한 프레임만 밀려도 원본과 구별된다.
  const frames = Array.from({length: count}, (_, index) => Buffer.alloc(width * height, 20 + index * 20));
  execFileSync('ffmpeg', [
    '-v', 'error', '-f', 'rawvideo', '-pixel_format', 'gray', '-video_size', `${width}x${height}`,
    '-framerate', String(fps), '-i', 'pipe:0', ...timing, '-an', '-c:v', 'libx264', '-pix_fmt', 'yuv420p', video,
  ], {input: Buffer.concat(frames)});
  const run = () => JSON.parse(execFileSync(process.execPath, [script, video, output], {
    encoding: 'utf8', stdio: ['ignore', 'pipe', 'pipe'],
  }));
  return {video, output, run};
}

const pixels = file => execFileSync('ffmpeg', [
  '-v', 'error', '-i', file, '-f', 'rawvideo', '-pix_fmt', 'rgb24', 'pipe:1',
]);

for (const [count, indices] of [[11, [2, 5, 8]], [3, [0, 1, 2]]]) {
  test(`${count}프레임 영상에서 세 후보의 위치와 시각, 실제 화소를 확인한다`, t => {
    const {video, output, run} = fixture(t, count);
    const original = readFileSync(video);
    const decoded = pixels(video);
    const size = width * height * 3;
    assert.equal(decoded.length, size * count);
    const {directory, frameCount, candidates} = run();
    assert.equal(dirname(directory), output);
    assert.equal(frameCount, count);
    assert.deepEqual(candidates.map(item => item.frameIndex), indices);
    const files = candidates.map(item => item.file);
    assert.equal(new Set(files).size, 3);
    assert.deepEqual(readdirSync(directory).filter(name => name.endsWith('.png')).sort(), files.sort());
    const snapshots = candidates.map(({frameIndex, timeSeconds, file}) => {
      assert.equal(file, basename(file));
      assert.equal(timeSeconds, frameIndex / fps);
      const path = join(directory, file);
      const bytes = readFileSync(path);
      assert.equal(bytes.subarray(0, 8).toString('hex'), '89504e470d0a1a0a');
      assert.equal(bytes.readUInt32BE(16), width);
      assert.equal(bytes.readUInt32BE(20), height);
      assert.ok(pixels(path).equals(decoded.subarray(frameIndex * size, (frameIndex + 1) * size)));
      return {path, bytes};
    });
    if (count === 11) {
      const repeat = run();
      assert.notEqual(repeat.directory, directory);
      assert.deepEqual(repeat.candidates, candidates);
      for (const {file} of candidates) {
        assert.deepEqual(readFileSync(join(repeat.directory, file)), readFileSync(join(directory, file)));
      }
      for (const {path, bytes} of snapshots) assert.deepEqual(readFileSync(path), bytes);
    }
    assert.deepEqual(readFileSync(video), original);
  });
}

test('가변 프레임 영상의 실제 표시 시각을 기록한다', t => {
  const {run} = fixture(t, 8, ['-vf', 'setpts=N*N', '-bf', '0', '-fps_mode', 'vfr', '-use_editlist', '0']);
  const {candidates} = run();
  assert.deepEqual(candidates.map(item => item.timeSeconds), [0.4, 1.6, 3.6]);
});

test('MP4 편집 목록에서 제외한 앞부분은 후보 수에 포함하지 않는다', t => {
  const {video, run} = fixture(t, 11);
  const trimmed = join(dirname(video), 'trimmed.mp4');
  execFileSync('ffmpeg', ['-v', 'error', '-ss', '0.3', '-i', video, '-c', 'copy', trimmed]);
  writeFileSync(video, readFileSync(trimmed));
  const {frameCount, candidates} = run();
  assert.equal(frameCount, 8);
  assert.deepEqual(candidates.map(item => item.timeSeconds), [0.2, 0.4, 0.6]);
});

test('두 프레임 영상과 손상된 파일은 원본을 바꾸지 않고 거절한다', t => {
  const {video, output, run} = fixture(t, 2);
  for (const bytes of [readFileSync(video), Buffer.from('damaged mp4')]) {
    writeFileSync(video, bytes);
    assert.throws(run, error => Number.isInteger(error.status) && error.status !== 0);
    assert.deepEqual(readFileSync(video), bytes);
    assert.deepEqual(readdirSync(dirname(output)), [basename(video)]);
  }
});

test('헤더가 남아 있어도 영상 패킷이 잘리면 후보를 남기지 않는다', t => {
  const {video, output, run} = fixture(t, 11, ['-movflags', '+faststart']);
  const damaged = readFileSync(video).subarray(0, -10);
  writeFileSync(video, damaged);
  assert.throws(run, error => error.status === 1 && /ffprobe|ffmpeg/.test(error.stderr));
  assert.deepEqual(readFileSync(video), damaged);
  assert.deepEqual(readdirSync(dirname(output)), [basename(video)]);
});
