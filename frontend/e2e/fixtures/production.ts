import { randomUUID } from 'node:crypto';
import { readFileSync } from 'node:fs';
import { expect, type APIRequestContext } from '@playwright/test';
import { loginId, newSlug, password } from '../support';

const draft = JSON.parse(readFileSync(new URL('../../../scripts/fixtures/draft.json', import.meta.url), 'utf8'));

/** production.py가 만든 루프백 API에만 접속한다. 요청마다 리디렉션도 차단한다. */
export async function prepareProduction(request: APIRequestContext) {
  const port = process.env.FIXTURE_API_PORT;
  if (!port || !/^[1-9]\d{0,4}$/.test(port) || Number(port) > 65535 || !/^fixture-[0-9a-f]{10}$/.test(loginId)) {
    throw new Error('scripts/fixtures/production.py로 실행하세요');
  }
  const base = `http://127.0.0.1:${port}/api/v1`;
  const login = await request.post(`${base}/auth/login`, { data: { loginId, password }, maxRedirects: 0 });
  expect(login.status()).toBe(200);
  const { csrfToken, user } = await login.json();
  expect(user.loginId).toBe(loginId);

  async function post(path: string, data?: object, status = 201, headers: Record<string, string> = {}) {
    const response = await request.post(base + path, {
      maxRedirects: 0, data,
      headers: { 'X-CSRF-Token': csrfToken, 'Idempotency-Key': randomUUID(), ...headers },
    });
    expect(response.status(), path).toBe(status);
    return response;
  }
  async function get(path: string) {
    const response = await request.get(base + path, { maxRedirects: 0 });
    expect(response.status(), path).toBe(200);
    return response.json();
  }

  const slug = newSlug();
  const { channelId } = await (await post('/channels', {
    slug, name: `시험 채널 ${slug}`, locale: 'ko-KR', zoneId: 'Asia/Seoul',
  })).json();
  const question = '종이배는 물결을 따라 어떻게 움직일까?';
  const { candidate } = await (await post(`/channels/${channelId}/topic-candidates`, {
    kind: 'MANUAL', question,
  })).json();
  const selected = await (await post(`/topic-candidates/${candidate.candidateId}/select`, undefined, 200)).json();
  expect(selected).toMatchObject({ status: 'SELECTED', channelId });
  const { topicId } = selected;
  const content = await (await post(`/topics/${topicId}/contents`)).json();
  const { contentId } = content;
  const { conversationId } = await (await post(`/channels/${channelId}/conversations`, { contentId })).json();
  const thread = `/conversations/${conversationId}`;
  await post(`${thread}/messages`, { text: `검색: ${question}` }, 200);
  const { messages } = await get(thread);
  expect(messages).toHaveLength(2);
  const reply = messages[1];
  expect(reply.answer).toMatchObject({ provider: 'FAKE', state: 'COMPLETED' });
  const activity = await get(`${thread}/messages/${reply.messageId}/web-activity`);
  expect(activity.searches).toMatchObject([{ provider: 'FAKE', query: question, reason: null }]);
  expect(activity.reads).toMatchObject([{ provider: 'FAKE', reason: null, version: { versionId: expect.any(String) } }]);

  // 가짜 글 공급사는 설명만 돌려준다. 합성 대본은 별도 답변으로 기록한다.
  const { answer } = await (await post(`${thread}/imports`, {
    importedFrom: 'OTHER', format: 'SCRIPT_DRAFT', question, answer: JSON.stringify(draft),
  })).json();
  const headers = { 'If-Match': `"${content.version}"`, 'Idempotency-Key': randomUUID() };
  const save = async () => (await post(`${thread}/drafts`, { contentId, messageId: answer.messageId }, 201, headers)).json();
  const saved = await save();
  expect(saved).toMatchObject({ contentId, created: true, revisionNo: 1 });
  expect(await save()).toEqual(saved);
  const revision = await get(`/contents/${contentId}/revisions/1`);
  expect(revision).toMatchObject({
    ...draft, contentId, revisionId: saved.revisionId, contentHash: saved.contentHash,
    source: { conversationId, messageId: answer.messageId, importedFrom: 'OTHER' },
  });
  return { channelId, topicId, contentId, revision, current: await get(`/contents/${contentId}`) };
}
