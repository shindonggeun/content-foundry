import assert from 'node:assert/strict';
import test from 'node:test';
import { compare } from '../../scripts/upscale/compare.mjs';

const source = { width: 360, height: 640, frames: 72, durationSeconds: 3, fps: '24/1', sar: '1:1' };
const output = { ...source, width: 1080, height: 1920 };
const expected = { sourceSize: true, outputSize: true, frames: true, duration: true, fps: true, sar: true };

test('기준 영상의 크기만 세 배가 되면 통과한다', () => {
  assert.deepEqual(compare(source, output), expected);
});

for (const [field, value, check] of [
  ['width', 1079, 'outputSize'],
  ['height', 1919, 'outputSize'],
  ['frames', 71, 'frames'],
  ['durationSeconds', 3.01, 'duration'],
  ['fps', '25/1', 'fps'],
  ['sar', '4:3', 'sar'],
]) {
  test(`${field} 불일치를 검출한다`, () => {
    const changed = { ...output, [field]: value };
    assert.deepEqual(compare(source, changed), { ...expected, [check]: false });
    const wrongSource = { ...source, [field]: value };
    assert.equal(compare(wrongSource, changed)[check === 'outputSize' ? 'sourceSize' : check], false);
  });
}
