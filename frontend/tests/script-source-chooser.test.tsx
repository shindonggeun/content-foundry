import { cleanup, fireEvent, screen, waitFor } from '@testing-library/react';
import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import ScriptsPage from '@/app/scripts/page';
import { forgetDrafts } from '@/conversations/drafts';
import { CONTENT_ID, content, revision, withScript } from './content-helpers';
import { answer, CONVERSATION_ID, conversation, detailReply, question } from './conversation-helpers';
import { CHANNEL_ID, channel, failure, renderApp, reply, session, stubApi } from './helpers';

vi.mock('next/navigation', () => ({ usePathname: () => '/scripts' }));

const otherChannel = 'ace9ae12-3155-4b71-a163-10699df96720';
const wrongContent = '7a62e839-3567-4f6b-9de7-f8e4eb299675';
const older = {
  ...answer(2, '# 예전 원고\n첫 장면에 놓을 한국어 산문입니다.'),
  messageId: 'be841a62-2b06-4aca-89ac-7937d8e9bc2e',
};
const recent = {
  ...answer(6, '{"title":"구조화한 제목","scenes":[{"narration":"새 내레이션","caption":"새 자막","durationMs":5000}]}'),
  messageId: '15efb89c-f925-4a00-b553-a2c008deffc7',
};
const wrong = { ...conversation({ title: '다른 소재의 대화', contentId: wrongContent }), conversationId: '072d10b5-be0e-4ba6-bcc0-770a58d969f1' };
const source = conversation({ contentId: CONTENT_ID, createdBy: 'another-editor', title: '공동 편집 대화' });
const base = content('콘텐츠 제목', { version: 11 });
const latest = withScript('콘텐츠 제목', { version: 12 });
const contentPath = '/api/v1/contents/' + CONTENT_ID;
const detailsPath = '/api/v1/conversations/' + CONVERSATION_ID;
const channelPath = '/api/v1/channels/' + CHANNEL_ID;
const listPath = channelPath + '/conversations?contentId=' + CONTENT_ID;
const savePath = 'POST ' + detailsPath + '/drafts';
const saved = { version: 13, contentId: CONTENT_ID, revisionNo: 4, state: 'SCRIPT_READY', created: true };

beforeEach(() => {
  window.history.replaceState(null, '', `/scripts?id=${CONTENT_ID}&channel=${CHANNEL_ID}`);
});
afterEach(() => {
  forgetDrafts();
  window.history.replaceState(null, '', '/scripts');
});

function fakeApi(overrides: Parameters<typeof stubApi>[0] = {}) {
  const incomplete = { ...answer(4, '받다 끊긴 글', { state: 'INTERRUPTED' }), messageId: '4b187f72-3c07-4aa0-82e1-c682de143784' };
  return stubApi({
    'GET /api/v1/auth/session': () => reply(200, session({ admin: false })),
    'GET /api/v1/channels': () => reply(200, { items: [{ ...channel('공동 제작'), channelId: CHANNEL_ID }], nextCursor: null }),
    ['GET ' + channelPath + '/contents']: () => reply(200, { items: [base], nextCursor: null }),
    ['GET ' + contentPath]: () => reply(200, base),
    ['GET ' + listPath]: () => reply(200, { items: [wrong], nextCursor: 'list-page-2' }),
    ['GET ' + listPath + '&cursor=list-page-2']: () => reply(200, { items: [source], nextCursor: null }),
    ['GET ' + detailsPath]: () => detailReply([incomplete, question(5), recent], source, '4'),
    ['GET ' + detailsPath + '?cursor=4']: () => detailReply([question(1), older], source),
    [savePath]: () => reply(201, saved),
    ...overrides,
  });
}

const method = () => screen.findByRole('button', { name: '기존 대화에서 고르기' });
const saveButton = () => screen.getByRole<HTMLButtonElement>('button', { name: '답변을 초안으로 저장' });
const change = (field: HTMLElement, value: string) => fireEvent.change(field, { target: { value } });
const title = () => screen.getByLabelText<HTMLInputElement>('대본 제목');

async function chooseConversation() {
  fireEvent.click(await method());
  fireEvent.click(await screen.findByRole('button', { name: '대화 더 보기' }));
  await screen.findByRole('option', { name: /공동 편집 대화/ });
  change(screen.getByRole('combobox', { name: '콘텐츠 대화' }), CONVERSATION_ID);
}

async function chooseOlder() {
  await chooseConversation();
  fireEvent.click(await screen.findByRole('button', { name: '이전 답변 더 보기' }));
  fireEvent.click(await screen.findByRole('button', { name: '답변 2 검토하기' }));
}

it('다른 사용자가 만든 콘텐츠 대화의 이전 완료 답변을 확인하고 편집한 초안과 정확한 출처를 보낸다', async () => {
  const api = fakeApi();
  renderApp(<ScriptsPage />);
  await chooseOlder();
  expect(screen.queryByRole('option', { name: /다른 소재의 대화/ })).toBeNull();
  expect(screen.queryByRole('button', { name: '답변 4 검토하기' })).toBeNull();
  expect(title().value).toBe('예전 원고');
  change(title(), '내가 고친 제목');
  fireEvent.click(screen.getByRole('button', { name: '다른 답변 고르기' }));
  fireEvent.click(await screen.findByRole('button', { name: '답변 2 검토하기' }));
  expect(title().value).toBe('내가 고친 제목');
  fireEvent.click(saveButton());
  await screen.findByText(/초안 저장 완료/);

  const [request] = api.callsTo(savePath);
  const headers = new Headers(request.init.headers);
  expect(headers.get('If-Match')).toBe('"11"');
  expect(headers.get('Idempotency-Key')).toMatch(/^[a-f0-9]{32}$/);
  expect(headers.get('X-CSRF-Token')).toBe('csrf-1');
  expect(JSON.parse(String(request.init.body))).toEqual({
    contentId: CONTENT_ID, messageId: older.messageId,
    draft: { title: '내가 고친 제목', scenes: [{
      durationMs: 5000, narration: '첫 장면에 놓을 한국어 산문입니다.', caption: '첫 장면에 놓을 한국어 산문입니다.',
      imagePrompt: null, videoPrompt: null,
    }] },
  });
  expect(api.callsTo('POST ' + channelPath + '/conversations')).toHaveLength(0);
  expect(api.callsTo('GET /api/v1/provider-connections/chatgpt')).toHaveLength(0);
});

it('이전 쪽의 답변을 다시 확인한 뒤 유실된 저장을 동일한 키, 버전, 본문으로만 재시도한다', async () => {
  const api = fakeApi({ [savePath]: () => failure(503, 'INTERNAL_ERROR') });
  renderApp(<ScriptsPage />);
  await chooseOlder();
  change(title(), '재시도할 제목');
  fireEvent.click(saveButton());
  await screen.findByText(/저장 결과를 확인하지 못했습니다/);
  cleanup();
  renderApp(<ScriptsPage />);
  const retry = await screen.findByRole('button', { name: '같은 저장 다시 확인' });
  expect(title().value).toBe('재시도할 제목');
  expect(api.callsTo('GET ' + detailsPath + '?cursor=4')).toHaveLength(2);
  expect(api.callsTo(savePath)).toHaveLength(1);
  api.routes[savePath] = () => failure(403, 'CHANNEL_ACCESS_DENIED');
  fireEvent.click(retry);
  await screen.findByText('권한이 없습니다');
  const stillPossible = await screen.findByRole('button', { name: '같은 저장 다시 확인' });
  api.routes[savePath] = () => reply(201, saved);
  fireEvent.click(stillPossible);
  await screen.findByRole('link', { name: '저장한 대본 검수하기' });
  const requests = api.callsTo(savePath).map(request => request.init);
  expect(requests).toHaveLength(3);
  expect(requests.slice(1)).toEqual([requests[0], requests[0]]);
});

it('버전 충돌 후 편집과 출처를 유지하고 사람이 최신 대본을 채택한 뒤에 새 키를 쓴다', async () => {
  const api = fakeApi({ [savePath]: () => failure(409, 'VERSION_CONFLICT') });
  renderApp(<ScriptsPage />);
  await chooseOlder();
  change(title(), '내 편집 유지');
  api.routes['GET ' + contentPath] = () => reply(200, latest);
  api.routes['GET ' + contentPath + '/revisions/3'] = () => reply(200, revision());
  fireEvent.click(saveButton());
  fireEvent.click(await screen.findByRole('button', { name: '최신 대본 확인' }));
  const rebase = await screen.findByRole('button', { name: '최신 버전을 기준으로 편집 계속' });
  expect(title().value).toBe('내 편집 유지');
  expect(saveButton().disabled).toBe(true);
  expect(api.callsTo(savePath)).toHaveLength(1);
  fireEvent.click(rebase);
  await waitFor(() => expect(saveButton().disabled).toBe(false));
  api.routes[savePath] = () => reply(201, saved);
  fireEvent.click(saveButton());
  await screen.findByText(/초안 저장 완료/);
  const [first, second] = api.callsTo(savePath);
  expect(new Headers(second.init.headers).get('If-Match')).toBe('"12"');
  expect(new Headers(second.init.headers).get('Idempotency-Key')).not.toBe(new Headers(first.init.headers).get('Idempotency-Key'));
  expect(second.init.body).toBe(first.init.body);
});

it('편집하지 않은 구조화 답변은 기존 JSON 저장 경로를 그대로 쓴다', async () => {
  const api = fakeApi();
  renderApp(<ScriptsPage />);
  await chooseConversation();
  fireEvent.click(await screen.findByRole('button', { name: '답변 6 검토하기' }));
  expect(screen.getByRole('article').textContent).toContain('새 내레이션');
  fireEvent.click(saveButton());
  await screen.findByText(/초안 저장 완료/);
  expect(JSON.parse(String(api.callsTo(savePath)[0].init.body))).toEqual({ contentId: CONTENT_ID, messageId: recent.messageId });
  const stored = Object.values(localStorage).join(' ');
  expect(stored).not.toContain('새 내레이션');
  expect(screen.queryByText(/최신 대본을 확인한 뒤/)).toBeNull();
});

it('JSON 예시를 인용한 답변의 앞뒤 산문을 편집한 초안에 남긴다', async () => {
  const wrapped = { ...recent, text: ['앞 설명을 꼭 남긴다.', recent.text, '뒤 설명도 함께 남긴다.'].join('\n') };
  const api = fakeApi({ ['GET ' + detailsPath]: () => detailReply([wrapped], source) });
  renderApp(<ScriptsPage />);
  await chooseConversation();
  fireEvent.click(await screen.findByRole('button', { name: '답변 6 검토하기' }));
  expect(screen.getByLabelText<HTMLTextAreaElement>('내레이션').value).toBe(wrapped.text);
  fireEvent.click(saveButton());
  await screen.findByText(/초안 저장 완료/);
  expect(JSON.parse(String(api.callsTo(savePath)[0].init.body))).toMatchObject({
    contentId: CONTENT_ID, messageId: recent.messageId, draft: { scenes: [{ narration: wrapped.text }] },
  });
});

it('목록에 있던 대화라도 상세의 콘텐츠가 다르면 답변을 선택하지 않는다', async () => {
  const api = fakeApi({ ['GET ' + detailsPath]: () => detailReply([recent], { ...source, contentId: wrongContent }) });
  renderApp(<ScriptsPage />);
  await chooseConversation();
  await screen.findByText('이 콘텐츠에 연결된 대화를 확인할 수 없습니다.');
  expect(screen.queryByRole('button', { name: '답변 6 검토하기' })).toBeNull();
  expect(api.callsTo(savePath)).toHaveLength(0);
});

it('주소가 다른 채널을 가리키면 콘텐츠의 쓰기 방법을 열지 않는다', async () => {
  window.history.replaceState(null, '', `/scripts?id=${CONTENT_ID}&channel=${otherChannel}`);
  const api = fakeApi({
    [`GET /api/v1/channels/${otherChannel}/contents`]: () => reply(200, { items: [], nextCursor: null }),
  });
  renderApp(<ScriptsPage />);
  await screen.findByText('콘텐츠 주소와 채널을 확인하세요.');
  expect(screen.queryByRole('button', { name: '기존 대화에서 고르기' })).toBeNull();
  await waitFor(() => expect(api.callsTo('GET ' + contentPath)).toHaveLength(1));
  expect(api.callsTo(savePath)).toHaveLength(0);
});
