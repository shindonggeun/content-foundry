import { expect, test } from '@playwright/test';
import { prepareProduction } from './fixtures/production';

test('가짜 검색과 합성 대본으로 승인 전 제작 초안을 준비한다', async ({ request }) => {
  test.skip(!process.env.FIXTURE_API_PORT, '일회용 API와 DB를 만드는 scripts/fixtures/production.py 전용');
  const { channelId, topicId, contentId, revision, current } = await prepareProduction(request);
  expect(current).toMatchObject({
    contentId, channelId, topic: { topicId }, state: 'DRAFT',
    currentRevision: { revisionId: revision.revisionId, revisionNo: 1, sceneCount: 2 },
  });
  expect(revision.scenes.map((scene: { seq: number }) => scene.seq)).toEqual([1, 2]);
  expect(revision.scenes[0].sceneId).not.toBe(revision.scenes[1].sceneId);
});
