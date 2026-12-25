import assert from 'node:assert/strict';
import {test} from 'node:test';
import {
  motionProgress, motionTransform, sceneFrames, transitionLayer, transitionProgress,
} from '../src/scene-motion.ts';
import type {CaptionTimeline, SceneMotion} from '../src/timeline.ts';

const motions: SceneMotion[] = ['zoom-in', 'zoom-out', 'pan-left', 'pan-right', 'pan-up', 'pan-down'];

test('no motion ever shows the edge of the picture', () => {
  for (const motion of motions) {
    for (let step = 0; step <= 1_000; step += 1) {
      const {scale, xPercent, yPercent} = motionTransform(motion, step / 1_000);
      const margin = (scale - 1) * 50 + 1e-9;
      assert(scale >= 1 && Math.abs(xPercent) <= margin && Math.abs(yPercent) <= margin, `${motion} at ${step}`);
    }
  }
});

test('each motion moves the picture in its own direction', () => {
  const ends = (motion: SceneMotion) => [motionTransform(motion, 0), motionTransform(motion, 1)];
  assert.deepEqual(motionTransform(undefined, 0.5), {scale: 1, xPercent: 0, yPercent: 0});
  assert.deepEqual(ends('zoom-in').map(({scale}) => scale), [1, 1.12]);
  assert.deepEqual(ends('zoom-out').map(({scale}) => Number(scale.toFixed(6))), [1.12, 1]);
  assert.deepEqual(ends('pan-right').map(({xPercent}) => xPercent), [5.5, -5.5]);
  assert.deepEqual(ends('pan-left').map(({xPercent}) => xPercent), [-5.5, 5.5]);
  assert.deepEqual(ends('pan-down').map(({yPercent}) => yPercent), [5.5, -5.5]);
  assert.deepEqual(ends('pan-up').map(({yPercent}) => yPercent), [-5.5, 5.5]);
  for (const motion of motions) assert.deepEqual(motionTransform(motion, 0.37), motionTransform(motion, 0.37));
});

test('transitions bring the new scene in over the old one', () => {
  assert.deepEqual(transitionLayer('crossfade', 0.25), {opacity: 0.25, xPercent: 0});
  assert.deepEqual(transitionLayer('slide-left', 0.25), {opacity: 1, xPercent: 75});
  for (const type of ['crossfade', 'slide-left'] as const) {
    assert.deepEqual(transitionLayer(type, 1), {opacity: 1, xPercent: 0});
  }
});

test('a scene stays on screen until the next transition has covered it', () => {
  const timeline: CaptionTimeline = {
    schemaVersion: 1, target: {width: 1080, height: 1920, fps: 30, durationMs: 3_000},
    tracks: {
      scenes: [
        {startMs: 0, endMs: 1_000, assetId: 'a'},
        {startMs: 1_000, endMs: 2_001, assetId: 'b', transition: {type: 'crossfade', durationMs: 100}},
        {startMs: 2_001, endMs: 3_000, assetId: 'c'},
      ],
      captions: [],
    },
  };
  const placements = sceneFrames(timeline);
  assert.deepEqual(
    placements.map(({from, frames, transitionFrames}) => [from, frames, transitionFrames]),
    [[0, 33, 0], [30, 31, 3], [61, 29, 0]],
  );

  const [first, second] = placements;
  assert.deepEqual([0, 32].map((frame) => motionProgress(frame, first)), [0, 1]);
  assert.equal(motionProgress(0, {...first, frames: 1}), 0);
  assert.deepEqual([0, 1, 2, 3, 30].map((frame) => transitionProgress(frame, second)), [0.25, 0.5, 0.75, 1, 1]);
  assert.equal(transitionProgress(0, first), 1);
});
