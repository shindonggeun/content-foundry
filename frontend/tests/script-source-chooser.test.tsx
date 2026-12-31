import { cleanup, fireEvent, screen, waitFor } from '@testing-library/react';
import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import ScriptsPage from '@/app/scripts/page';
import { forgetDrafts, readDraft } from '@/conversations/drafts';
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

it('상세 주소에서 고른 이전 답변과 편집값을 대본 메뉴로 돌아와도 복원한다', async () => {
  fakeApi();
  renderApp(<ScriptsPage />);
  await chooseOlder();
  change(title(), '계속 쓰던 제목');
  cleanup();
  window.history.replaceState(null, '', '/scripts');
  renderApp(<ScriptsPage />);
  await screen.findByRole('button', { name: '답변을 초안으로 저장' });
  expect(title().value).toBe('계속 쓰던 제목');
  expect(screen.getByRole('combobox', { name: '소재' })).toHaveProperty('value', CONTENT_ID);
});

it('한도 거절 뒤 직접 쓴 요청과 기존 붙여넣기 원문을 각각 유지하며 재전송하지 않는다', async () => {
  const own = conversation({ contentId: CONTENT_ID });
  const send = 'POST ' + detailsPath + '/messages';
  const create = 'POST ' + channelPath + '/conversations';
  const api = fakeApi({
    [create]: () => reply(201, own),
    ['GET ' + detailsPath]: () => detailReply([], own),
    ['GET ' + detailsPath + '/prompt-export?format=SCRIPT_DRAFT']: () =>
      reply(200, { text: '', outputRule: '대본으로 답하세요', question: null, omittedMessages: 0 }),
    [send]: () => failure(429, 'PROVIDER_LIMIT_REACHED'),
  });
  renderApp(<ScriptsPage />);
  const paste = () => screen.findByLabelText<HTMLTextAreaElement>('대본 원문');
  const request = () => screen.findByLabelText<HTMLTextAreaElement>('직접 쓴 요청');
  fireEvent.click(await screen.findByRole('button', { name: '대본 붙여넣기' }));
  change(await paste(), '편집 중인 별도 원문');
  fireEvent.click(screen.getByRole('button', { name: '앱에서 바로' }));
  change(await request(), '보존할 요청');
  const submit = screen.getByRole<HTMLButtonElement>('button', { name: 'GPT로 보내기' });
  await waitFor(() => expect(submit.disabled).toBe(false));
  fireEvent.click(submit);
  await screen.findByText(/^사용 한도에 닿았습니다/);
  fireEvent.click(screen.getByRole('button', { name: '요청 유지하고 붙여넣기로 계속' }));
  expect((await paste()).value).toBe('편집 중인 별도 원문');
  cleanup();
  renderApp(<ScriptsPage />);
  expect((await paste()).value).toBe('편집 중인 별도 원문');
  fireEvent.click(screen.getByRole('button', { name: '요청으로 돌아가기' }));
  expect((await request()).value).toBe('보존할 요청');
  expect(api.callsTo(create)).toHaveLength(1);
  expect(api.callsTo(send)).toHaveLength(1);
  expect(api.callsTo(savePath)).toHaveLength(0);
});

it('형식을 읽지 못하거나 서버가 거절한 답변을 붙여넣기 편집으로 옮기고 있던 원문은 확인받아 바꾼다', async () => {
  const own = conversation({ contentId: CONTENT_ID });
  const bring = 'POST ' + detailsPath + '/imports';
  const api = fakeApi({
    ['POST ' + channelPath + '/conversations']: () => reply(201, own),
    ['GET ' + detailsPath]: () => detailReply([], own),
    ['GET ' + detailsPath + '/prompt-export?format=SCRIPT_DRAFT']: () =>
      reply(200, { text: '', outputRule: '대본으로 답하세요', question: null, omittedMessages: 0 }),
    [bring]: () => failure(503, 'INTERNAL_ERROR'),
  });
  const ask = vi.spyOn(window, 'confirm').mockReturnValue(false);
  renderApp(<ScriptsPage />);
  fireEvent.click(await screen.findByRole('button', { name: '대본 붙여넣기' }));
  change(await screen.findByLabelText('대본 원문'), '먼저 쓰던 원문');
  fireEvent.click(screen.getByRole('button', { name: 'ChatGPT에서' }));
  const field = () => screen.findByLabelText<HTMLTextAreaElement>('외부 답변 붙여넣기');
  const edit = () => screen.queryByRole('button', { name: '붙여넣은 글을 편집해서 저장' });

  change(await field(), JSON.stringify({ title: '달', scenes: [{ narration: '달을 봅니다.', caption: '달', durationMs: 5000 }] }));
  expect(edit()).toBeNull();
  change(screen.getByLabelText('직접 쓴 요청'), '달 대본');
  const submit = () => screen.getByRole<HTMLButtonElement>('button', { name: '대화에 가져오기' });
  await waitFor(() => expect(submit().disabled).toBe(false));
  fireEvent.click(submit());
  await screen.findByText(/붙여넣은 답변은 그대로 있습니다. 처리됐는지 확인하지 못했습니다/);
  expect(edit()).toBeNull();
  api.routes[bring] = () => failure(422, 'UNPROCESSABLE_REQUEST');
  await waitFor(() => expect(submit().disabled).toBe(false));
  fireEvent.click(submit());
  await screen.findByText('쓸 수 없는 값이 있습니다');
  expect(edit()).toBeTruthy();
  const keys = api.callsTo(bring).map(call => new Headers(call.init.headers).get('Idempotency-Key'));
  expect(keys[1]).toBe(keys[0]);

  change(await field(), '달 이야기\n\n형식 없이 받은 산문입니다.');
  expect(screen.getByText(/JSON 형식을 확인하세요/)).toBeTruthy();
  fireEvent.click(edit()!);
  expect(ask).toHaveBeenCalledTimes(1);
  const stored = () => readDraft('user-1', 'script-paste-source-' + CONTENT_ID).text;
  expect(stored()).toBe('먼저 쓰던 원문');
  expect((await field()).value).toContain('형식 없이 받은 산문');
  ask.mockReturnValue(true);
  fireEvent.click(edit()!);
  expect((await screen.findByLabelText<HTMLTextAreaElement>('대본 원문')).value).toBe('달 이야기\n\n형식 없이 받은 산문입니다.');
  await waitFor(() => expect(document.activeElement).toBe(screen.getByRole('heading', { name: '3. 대본 붙여넣고 편집' })));
  fireEvent.click(screen.getByRole('button', { name: 'ChatGPT에서' }));
  expect((await field()).value).toContain('형식 없이 받은 산문');
  expect(api.callsTo(bring)).toHaveLength(2);

  // 편집 중인 장면은 원문을 바꿔도 남고, 남는다고 먼저 알린다.
  fireEvent.click(screen.getByRole('button', { name: '대본 붙여넣기' }));
  fireEvent.click(await screen.findByRole('button', { name: '다음 · 장면 검토하기' }));
  change(await screen.findByLabelText('내레이션'), '손으로 고친 장면');
  change(screen.getByLabelText('대본 원문'), '');
  fireEvent.click(screen.getByRole('button', { name: 'ChatGPT에서' }));
  change(await field(), '새로 받은 산문');
  fireEvent.click(edit()!);
  expect(ask.mock.lastCall?.[0]).toMatch(/편집 중인 장면은 이전 원문의 것으로 남습니다/);
  expect((await screen.findByLabelText<HTMLTextAreaElement>('대본 원문')).value).toBe('새로 받은 산문');
  expect(screen.getByLabelText<HTMLTextAreaElement>('내레이션').value).toBe('손으로 고친 장면');
  ask.mockRestore();
});

it.each([
  [422, 'UNPROCESSABLE_REQUEST', '쓸 수 없는 값이 있습니다', /내용을 고친 뒤 다시 저장하세요/],
  [403, 'CHANNEL_ACCESS_DENIED', '권한이 없습니다', /채널 편집 권한을 확인하세요/],
  [409, 'CONTENT_STATE_CONFLICT', '지금은 콘텐츠를 바꿀 수 없습니다', /콘텐츠 화면에서 현재 상태를 확인하세요/],
] as const)('저장을 %i로 거절하면 편집값을 두고 다음에 할 일을 오류보다 먼저 알린다', async (status, code, heading, step) => {
  fakeApi({ [savePath]: () => failure(status, code) });
  renderApp(<ScriptsPage />);
  await chooseOlder();
  change(title(), '남을 제목');
  fireEvent.click(saveButton());
  const alert = (await screen.findByText(heading)).closest('[role=alert]')!;
  const next = screen.getByText(/편집한 내용과 답변 출처는 그대로 있습니다/);
  expect(next.textContent).toMatch(step);
  expect(next.compareDocumentPosition(alert) & Node.DOCUMENT_POSITION_FOLLOWING).toBeTruthy();
  expect(title().value).toBe('남을 제목');
  expect(saveButton().disabled).toBe(false);
});

it('전송 결과가 불명확하면 다시 열어 같은 요청을 보낼 때만 같은 키를 쓴다', async () => {
  const own = conversation({ contentId: CONTENT_ID });
  const send = 'POST ' + detailsPath + '/messages';
  const api = fakeApi({
    ['POST ' + channelPath + '/conversations']: () => reply(201, own),
    ['GET ' + detailsPath]: () => detailReply([], own),
    ['GET ' + detailsPath + '/prompt-export?format=SCRIPT_DRAFT']: () =>
      reply(200, { text: '', outputRule: '대본으로 답하세요', question: null, omittedMessages: 0 }),
    [send]: () => failure(503, 'INTERNAL_ERROR'),
  });
  const submit = async () => {
    const button = await screen.findByRole<HTMLButtonElement>('button', { name: 'GPT로 보내기' });
    await waitFor(() => expect(button.disabled).toBe(false));
    fireEvent.click(button);
    await screen.findByText(/HTTP 503/);
  };
  renderApp(<ScriptsPage />);
  fireEvent.click(await screen.findByRole('button', { name: '앱에서 바로' }));
  change(await screen.findByLabelText('직접 쓴 요청'), '결과를 모르는 요청');
  await submit();
  cleanup();
  renderApp(<ScriptsPage />);
  await submit();
  change(screen.getByLabelText('직접 쓴 요청'), '바꾼 요청');
  await submit();
  const keys = api.callsTo(send).map(call => new Headers(call.init.headers).get('Idempotency-Key'));
  expect(keys[0]).toBeTruthy();
  expect(keys[1]).toBe(keys[0]);
  expect(keys[2]).not.toBe(keys[0]);
});

const form = {
  templateId: 'b43ac489-22cc-4c2b-921e-3e955ddf7901', channelId: CHANNEL_ID,
  name: '인터뷰 양식', archivedAt: null, version: 2, body: '{{주제}}에 대한 질문을 적어 주세요.',
};
const forms = 'GET ' + channelPath + '/prompt-templates';
const formDetail = 'GET /api/v1/prompt-templates/' + form.templateId;

it('참고 요청과 양식을 바꿔도 검토 중인 제목과 장면, 저장 출처를 유지한다', async () => {
  const api = fakeApi({
    [forms]: () => reply(200, { items: [{ ...form, name: '보관 양식', archivedAt: '2026-01-01' }], nextCursor: 'next' }),
    [forms + '?cursor=next']: () => reply(200, { items: [form], nextCursor: null }),
    [formDetail]: () => reply(200, form),
  });
  renderApp(<ScriptsPage />);
  await chooseOlder();
  change(title(), '수정한 대본');
  change(screen.getByLabelText('내레이션'), '고친 문장');
  expect(api.callsTo(forms)).toHaveLength(0);
  fireEvent.click(screen.getByText('이전 요청과 양식 참고'));
  await screen.findByRole('option', { name: /요청 5/ });
  const request = screen.getByLabelText('이전 요청');
  change(request, question(5).messageId);
  expect(screen.getByText('질문 5')).toBeTruthy();
  fireEvent.click(screen.getByText('이전 요청 더 보기'));
  await screen.findByRole('option', { name: /요청 1/ });
  change(request, question(1).messageId);
  expect(screen.queryByText('질문 5')).toBeNull();
  expect(screen.getByText('질문 1')).toBeTruthy();
  expect(screen.queryByRole('option', { name: /다른 소재|보관 양식|예전 원고/ })).toBeNull();
  fireEvent.click(await screen.findByText('양식 더 보기'));
  await screen.findByRole('option', { name: /인터뷰 양식/ });
  change(screen.getByLabelText('참고할 양식'), form.templateId);
  await screen.findByText(form.body);
  expect(screen.queryByText('템플릿 선택')).toBeNull();
  expect(title().value).toBe('수정한 대본');
  fireEvent.click(saveButton());
  await screen.findByText(/초안 저장 완료/);
  expect(JSON.parse(String(api.callsTo(savePath)[0].init.body))).toMatchObject({
    messageId: older.messageId, draft: { title: '수정한 대본', scenes: [{ narration: '고친 문장' }] },
  });
});

it('다른 콘텐츠의 요청이나 다른 채널의 양식 본문은 참고 영역에 표시하지 않는다', async () => {
  const extra = { ...wrong, title: '참고 대화', contentId: CONTENT_ID };
  fakeApi({
    ['GET ' + listPath]: () => reply(200, { items: [extra], nextCursor: 'list-page-2' }),
    ['GET /api/v1/conversations/' + extra.conversationId]: () => detailReply([question(1, '잘못된 요청')], wrong),
    [forms]: () => reply(200, { items: [form], nextCursor: null }),
    [formDetail]: () => reply(200, { ...form, channelId: otherChannel }),
  });
  renderApp(<ScriptsPage />);
  await chooseOlder();
  fireEvent.click(screen.getByText('이전 요청과 양식 참고'));
  await screen.findByLabelText('이전 요청');
  await screen.findByText(/인터뷰 양식/);
  change(screen.getByLabelText('참고할 양식'), form.templateId);
  await screen.findByText('선택한 양식을 확인할 수 없습니다.');
  change(screen.getByLabelText('참고할 대화'), extra.conversationId);
  await screen.findByText('이 콘텐츠의 요청을 확인할 수 없습니다.');
  expect(screen.queryByText(/잘못된 요청/)).toBeNull();
  expect(screen.queryByText(form.body)).toBeNull();
  expect(title().value).toBe('예전 원고');
});

it('다른 소재로 전환하면 참고 선택을 비우고 돌아오면 기존 대본 편집값을 복원한다', async () => {
  const other = { ...base, contentId: wrongContent, topic: { ...base.topic, title: '다른 소재' } };
  fakeApi({
    ['GET ' + channelPath + '/contents']: () => reply(200, { items: [base, other], nextCursor: null }),
    ['GET /api/v1/contents/' + wrongContent]: () => reply(200, other),
    ['GET ' + channelPath + '/conversations?contentId=' + wrongContent]: () => reply(200, { items: [wrong], nextCursor: null }),
    ['GET /api/v1/conversations/' + wrong.conversationId]: () => detailReply([question(1, '다른 소재의 요청'), recent], wrong),
    [forms]: () => reply(200, { items: [form], nextCursor: null }),
    [formDetail]: () => reply(200, form),
  });
  renderApp(<ScriptsPage />);
  await chooseOlder();
  change(title(), '보존할 제목');
  fireEvent.click(screen.getByText('이전 요청과 양식 참고'));
  change(await screen.findByLabelText('이전 요청'), question(5).messageId);
  await screen.findByText(/인터뷰 양식/);
  change(screen.getByLabelText('참고할 양식'), form.templateId);
  await screen.findByText(form.body);
  change(screen.getByLabelText('소재'), wrongContent);
  fireEvent.click(await method());
  await screen.findByRole('option', { name: /다른 소재의 대화/ });
  change(screen.getByLabelText('콘텐츠 대화'), wrong.conversationId);
  fireEvent.click(await screen.findByText('답변 6 검토하기'));
  fireEvent.click(screen.getByText('이전 요청과 양식 참고'));
  await screen.findByText(/다른 소재의 요청/);
  expect(screen.getByLabelText('이전 요청')).toHaveProperty('value', '');
  expect(screen.getByLabelText('참고할 양식')).toHaveProperty('value', '');
  expect(screen.queryByText(form.body)).toBeNull();
  expect(title().value).toBe('구조화한 제목');
  change(screen.getByLabelText('소재'), CONTENT_ID);
  await screen.findByDisplayValue('보존할 제목');
});

it('붙여넣기 검토에서 이전 요청과 양식을 참고해도 원문과 편집값만 유지하고 대화를 연결하지 않는다', async () => {
  const patch = 'PATCH ' + contentPath;
  const api = fakeApi({
    [forms]: () => reply(200, { items: [form], nextCursor: null }),
    [formDetail]: () => reply(200, form),
    [patch]: () => reply(200, latest),
  });
  renderApp(<ScriptsPage />);
  fireEvent.click(await screen.findByText('대본 붙여넣기'));
  const raw = screen.getByLabelText('대본 원문');
  change(raw, recent.text);
  fireEvent.click(screen.getByText('다음 · 장면 검토하기'));
  change(title(), '붙여넣은 초안');
  change(screen.getByLabelText('내레이션'), '바꾼 문장');
  change(screen.getByLabelText('자막'), '바꾼 자막');
  expect(api.callsTo('GET ' + listPath)).toHaveLength(0);
  expect(api.callsTo(forms)).toHaveLength(0);

  const toggle = screen.getByText('이전 요청과 양식 참고');
  fireEvent.click(toggle);
  fireEvent.click(await screen.findByText('참고 대화 더 보기'));
  await screen.findByRole('option', { name: /공동 편집 대화/ });
  expect(screen.queryByRole('option', { name: /다른 소재의 대화/ })).toBeNull();
  expect(api.callsTo('GET ' + detailsPath)).toHaveLength(0);
  change(screen.getByLabelText('참고할 대화'), CONVERSATION_ID);
  fireEvent.click(await screen.findByText('이전 요청 더 보기'));
  await screen.findByRole('option', { name: /요청 1/ });
  change(screen.getByLabelText('이전 요청'), question(1).messageId);
  expect(screen.getByText('질문 1')).toBeTruthy();
  change(screen.getByLabelText('참고할 양식'), form.templateId);
  await screen.findByText(form.body);
  fireEvent.click(toggle);
  expect(screen.queryByText(form.body)).toBeNull();
  expect(raw).toHaveProperty('value', recent.text);
  expect(title().value).toBe('붙여넣은 초안');
  expect(screen.getByLabelText('내레이션')).toHaveProperty('value', '바꾼 문장');
  expect(screen.getByLabelText('자막')).toHaveProperty('value', '바꾼 자막');
  expect(api.callsTo(patch)).toHaveLength(0);
  fireEvent.click(saveButton());
  await screen.findByText('저장한 대본 검수하기');
  expect(JSON.parse(String(api.callsTo(patch)[0].init.body))).toEqual({
    title: '붙여넣은 초안', scenes: [{
      narration: '바꾼 문장', caption: '바꾼 자막', durationMs: 5000, imagePrompt: null, videoPrompt: null,
    }],
  });
  expect(api.callsTo(savePath)).toHaveLength(0);
  expect(api.callsTo('POST ' + channelPath + '/conversations')).toHaveLength(0);
});

it('연결된 대화가 없어도 일반 글의 편집 초안에서 채널 양식을 참고할 수 있다', async () => {
  fakeApi({
    ['GET ' + listPath]: () => reply(200, { items: [], nextCursor: null }),
    [forms]: () => reply(200, { items: [form], nextCursor: null }),
    [formDetail]: () => reply(200, form),
  });
  renderApp(<ScriptsPage />);
  fireEvent.click(await screen.findByText('대본 붙여넣기'));
  change(screen.getByLabelText('대본 원문'), '일반 글 초안');
  fireEvent.click(screen.getByText('다음 · 장면 검토하기'));
  fireEvent.click(screen.getByText('이전 요청과 양식 참고'));
  await screen.findByText('이 콘텐츠에 연결된 대화가 없습니다.');
  await screen.findByRole('option', { name: /인터뷰 양식/ });
  change(screen.getByLabelText('참고할 양식'), form.templateId);
  await screen.findByText(form.body);
  expect(screen.getByLabelText('내레이션')).toHaveProperty('value', '일반 글 초안');
});
