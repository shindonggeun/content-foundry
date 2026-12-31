import assert from 'node:assert/strict';
import {test} from 'node:test';
import {ProblemsError, unusableFile, type Problem} from '../src/problems.ts';
import {rejecting, RenderRejectedError} from '../src/render-timeline.ts';
import {callFf} from '../src/render-tools.ts';

const wrapped = (cause: unknown) => new Error('Asset "a" file a.png is not a readable IMAGE', {cause});
const problem: Problem = {code: 'SCENE_VIDEO_SHORT', sceneNo: 2, message: 'Scene 2 is short'};

test('a rejection keeps the code and scene, and an unnamed reason is a broken timeline', async () => {
  const codesOf = (error: Error) => rejecting(() => { throw error; }).then(() => assert.fail(), (rejected) => rejected.problems);
  assert.deepEqual(await codesOf(new ProblemsError('Scene 2 is short', [problem])), [problem]);
  assert.deepEqual(await codesOf(new Error('gap')), [{code: 'TIMELINE_INVALID', message: 'gap'}]);
});

test('a broken input is rejected with its reason', async () => {
  for (const cause of [undefined, new Error('Invalid data'), await callFf('ffprobe', ['missing.png']).catch((error) => error)]) {
    await assert.rejects(rejecting(() => { throw wrapped(cause); }), (error) => {
      assert(error instanceof RenderRejectedError);
      assert.deepEqual([error.stage, error.message], ['INPUT', 'Asset "a" file a.png is not a readable IMAGE']);
      return true;
    });
  }
});

test('a full disk or a killed FFmpeg is not blamed on the input', async () => {
  const full = Object.assign(new Error('ENOSPC: no space left on device, write'), {code: 'ENOSPC', errno: -28});
  // 입력을 주지 않아 제한 시간까지 기다리다 신호로 끝난다.
  const killed = await callFf('ffmpeg', ['-f', 's16le', '-i', 'pipe:0', '-f', 'null', '-'], {timeout: 300}).catch((error) => error);
  assert.equal(killed.signal, 'SIGTERM');
  for (const failure of [full, wrapped(full), wrapped(killed), unusableFile(wrapped(full), 1), unusableFile(killed, 1)]) {
    await assert.rejects(rejecting(() => Promise.reject(failure)), (error) => error === failure);
  }
});
