import { screen, waitFor, within } from '@testing-library/react';
import { expect, it, vi } from 'vitest';
import type { Conversation } from '@/api/conversations';
import { ConversationList } from '@/components/conversation-list';
import { content } from './content-helpers';
import { CONTENT_ID, conversation, CONVERSATION_ID, detailReply } from './conversation-helpers';
import { CHANNEL_ID, failure, page, renderApp, reply, session, stubApi } from './helpers';

vi.mock('next/navigation', () => ({
  usePathname: () => '/',
  useSearchParams: () => new URLSearchParams({ id: CHANNEL_ID }),
  useRouter: () => ({}),
}));

const LIST = `GET /api/v1/channels/${CHANNEL_ID}/conversations`;
const READ = `GET /api/v1/conversations/${CONVERSATION_ID}?limit=1`;
const RENAME = `PATCH /api/v1/conversations/${CONVERSATION_ID}`;
const ARCHIVE = `PUT /api/v1/conversations/${CONVERSATION_ID}/archive`;
const DRAFT = `content-foundry.draft.user-1.${CONVERSATION_ID}`;

const list = (items: Conversation[], nextCursor: string | null = null) => reply(200, { items, nextCursor });
const button = (name: string) => screen.getByRole<HTMLButtonElement>('button', { name });

async function openCatalog(routes: Parameters<typeof stubApi>[0] = {}) {
  const api = stubApi({
    'GET /api/v1/auth/session': () => reply(200, session({ admin: false })),
    'GET /api/v1/channels': () => page([]),
    [`GET /api/v1/channels/${CHANNEL_ID}/contents`]: () => reply(200, { items: [content('거북선')], nextCursor: null }),
    [LIST]: () => list([conversation()]),
    [READ]: () => detailReply([]),
    ...routes,
  });
  const { user } = renderApp(<ConversationList />);
  await screen.findByRole('link', { name: /첫 대화/ });
  return { api, user };
}

it('다른 사람이 만든 대화는 열 수 있으며 관리 버튼은 생성자의 대화에만 표시한다', async () => {
  await openCatalog({
    [LIST]: () => list([
      conversation(),
      conversation({ conversationId: CONTENT_ID, title: '다른 사람의 대화', createdBy: 'user-2' }),
    ]),
  });
  const sharedLink = screen.getByRole('link', { name: /다른 사람의 대화/ });
  expect(sharedLink.getAttribute('href')).toBe(`/conversations/view?id=${CONTENT_ID}`);
  expect(screen.getAllByRole('button', { name: '이름 바꾸기' })).toHaveLength(1);
  expect(screen.getAllByRole('button', { name: '보관' })).toHaveLength(1);
});

it('생성자여도 서버가 편집 권한을 거절하면 안내하고 다시 보관할 수 없게 한다', async () => {
  const { api, user } = await openCatalog({ [ARCHIVE]: () => failure(403, 'CHANNEL_ACCESS_DENIED') });
  await user.click(button('보관'));
  await user.click(button('보관 확인'));
  expect((await screen.findByRole('alert')).textContent).toContain('편집 권한이 없습니다');
  expect(button('보관 확인').disabled).toBe(true);
  expect(api.callsTo(ARCHIVE)).toHaveLength(1);
  screen.getByRole('link', { name: /첫 대화/ });
});

it.each([
  ['채널', { channelId: CONTENT_ID }],
  ['생성자', { createdBy: 'user-2' }],
] as const)('확인한 상세의 %s가 다르면 보관 요청을 보내지 않는다', async (_field, latest) => {
  const { api, user } = await openCatalog({ [READ]: () => detailReply([], latest) });
  await user.click(button('보관'));
  await user.click(button('보관 확인'));
  expect((await screen.findByRole('alert')).textContent).toContain('편집 권한이 없습니다');
  expect(button('보관 확인').disabled).toBe(true);
  expect(api.callsTo(ARCHIVE)).toHaveLength(0);
});

it('제목 충돌 뒤 목록을 다시 읽고 입력한 제목과 메시지 초안을 보존한다', async () => {
  let current = conversation();
  const { api, user } = await openCatalog({
    [LIST]: () => list([current]),
    [READ]: () => detailReply([], current),
    [RENAME]: ({ body }) => {
      if (current.title === '첫 대화') {
        current = { ...current, title: '다른 탭 제목' };
        return failure(409, 'VERSION_CONFLICT');
      }
      current = { ...current, title: JSON.parse(String(body)).title };
      return reply(200, current);
    },
  });
  const saved = JSON.stringify({ text: '쓰던 메시지', sent: { text: '앞 메시지', key: 'draft-key' } });
  localStorage.setItem(DRAFT, saved);
  try {
    await user.click(button('이름 바꾸기'));
    const title = screen.getByLabelText<HTMLInputElement>('새 제목');
    await user.clear(title);
    expect(button('제목 변경 확인').disabled).toBe(true);
    await user.type(title, ' 내 새 제목 ');
    expect(api.callsTo(RENAME)).toHaveLength(0);
    await user.click(button('제목 변경 확인'));
    await screen.findByRole('link', { name: /다른 탭 제목/ });
    const alert = await screen.findByRole('alert');
    expect(alert.textContent).toContain('최신 제목을 확인하고 다시 결정하세요');
    within(alert).getByText('다른 탭 제목');
    expect(title.value).toBe(' 내 새 제목 ');
    expect(localStorage.getItem(DRAFT)).toBe(saved);
    expect(api.callsTo(RENAME)).toHaveLength(1);

    await waitFor(() => expect(button('제목 변경 확인').disabled).toBe(false));
    await user.click(button('제목 변경 확인'));
    await screen.findByRole('link', { name: /내 새 제목/ });
    expect(api.callsTo(RENAME)).toHaveLength(2);
    for (const { init } of api.callsTo(RENAME)) {
      expect(JSON.parse(String(init.body))).toEqual({ title: '내 새 제목' });
      expect(new Headers(init.headers).get('X-CSRF-Token')).toBe('csrf-1');
    }
    expect(localStorage.getItem(DRAFT)).toBe(saved);
  } finally {
    localStorage.removeItem(DRAFT);
  }
});

it('보관 효과를 확인한 뒤 요청하고 답변이 진행 중이면 다음 행동을 안내한다', async () => {
  const { api, user } = await openCatalog({ [ARCHIVE]: () => failure(409, 'ANSWER_IN_PROGRESS') });
  await user.click(button('보관'));
  const confirmation = screen.getByRole('region', { name: '대화 변경 확인' });
  within(confirmation).getByText(/기존 메시지와 초안은 남지만/);
  await user.click(button('취소'));
  expect(api.callsTo(READ)).toHaveLength(0);
  expect(api.callsTo(ARCHIVE)).toHaveLength(0);

  await user.click(button('보관'));
  await user.click(button('보관 확인'));
  expect((await screen.findByRole('alert')).textContent).toContain('답변이 끝나거나 대화창에서 중지한 뒤 다시 보관하세요');
  expect(api.callsTo(ARCHIVE)).toHaveLength(1);
  expect(new Headers(api.callsTo(ARCHIVE)[0].init.headers).get('X-CSRF-Token')).toBe('csrf-1');
  screen.getByRole('link', { name: /첫 대화/ });
});

it('보관 여부와 콘텐츠, 제목 검색어를 함께 보내고 다음 쪽에도 유지한다', async () => {
  const selected = `${LIST}?contentId=${CONTENT_ID}`;
  const archived = `${selected}&archived=true`;
  const searched = `${archived}&q=%EC%98%81%EC%83%81%25_%2B`;
  const stored = conversation({ contentId: CONTENT_ID, archivedAt: '2026-10-01T03:04:05Z' });
  const { user } = await openCatalog({
    [selected]: () => list([conversation({ title: '콘텐츠 대화', contentId: CONTENT_ID })]),
    [archived]: () => list([{ ...stored, title: '보관한 메모' }]),
    [searched]: () => list([{ ...stored, title: '영상%_+ 첫째' }], 'page+2'),
    [`${searched}&cursor=page%2B2`]: () => list([
      { ...stored, conversationId: CONTENT_ID, title: '영상%_+ 둘째' },
    ]),
  });
  await user.selectOptions(await screen.findByLabelText('콘텐츠'), CONTENT_ID);
  await screen.findByRole('link', { name: /콘텐츠 대화/ });
  await user.click(button('보관한 대화'));
  await screen.findByRole('link', { name: /보관한 메모/ });
  await user.type(screen.getByRole('searchbox', { name: '대화 제목 검색' }), ' 영상%_+ ');
  await user.click(button('검색'));
  await screen.findByRole('link', { name: /영상%_\+ 첫째/ });
  expect(screen.queryByRole('link', { name: /보관한 메모/ })).toBeNull();
  await user.click(button('더 보기'));
  await screen.findByRole('link', { name: /영상%_\+ 둘째/ });
  screen.getByRole('link', { name: /영상%_\+ 첫째/ });
});

it('확인 직전 제목이 달라졌으면 쓰지 않고 갱신 후 다시 확인받는다', async () => {
  const { api, user } = await openCatalog();
  const changed = conversation({ title: '다른 탭에서 변경' });
  api.routes[READ] = () => detailReply([], changed);
  api.routes[LIST] = () => list([changed]);
  await user.click(button('보관'));
  await user.click(button('보관 확인'));
  await screen.findByRole('link', { name: /다른 탭에서 변경/ });
  expect((await screen.findByRole('alert')).textContent).toContain('최신 제목');
  expect(api.callsTo(ARCHIVE)).toHaveLength(0);
});

it('CSRF 만료 후 입력한 제목을 유지하고 사람이 다시 확인하면 새 토큰을 쓴다', async () => {
  const { api, user } = await openCatalog({ [RENAME]: () => failure(403, 'CSRF_TOKEN_INVALID') });
  api.routes['GET /api/v1/auth/session'] = () => reply(200, { ...session({ admin: false }), csrfToken: 'csrf-2' });
  await user.click(button('이름 바꾸기'));
  const title = screen.getByLabelText<HTMLInputElement>('새 제목');
  await user.type(title, ' 수정');
  await user.click(button('제목 변경 확인'));
  await screen.findByText('세션이 바뀌었습니다. 다시 눌러 주세요');
  expect(api.callsTo(RENAME)).toHaveLength(1);
  expect(title.value).toBe('첫 대화 수정');
  const updated = conversation({ title: title.value });
  api.routes[RENAME] = () => reply(200, updated);
  api.routes[LIST] = () => list([updated]);
  await user.click(button('제목 변경 확인'));
  await screen.findByRole('link', { name: /첫 대화 수정/ });
  expect(new Headers(api.callsTo(RENAME)[1].init.headers).get('X-CSRF-Token')).toBe('csrf-2');
});

it('다른 탭의 제목 변경으로 검색 결과에서 사라져도 쓰던 제목을 다시 확인할 수 있다', async () => {
  const search = LIST + '?q=' + encodeURIComponent('첫');
  const { api, user } = await openCatalog({ [search]: () => list([conversation()]) });
  await user.type(screen.getByLabelText('대화 제목 검색'), '첫');
  await user.click(button('검색'));
  await user.click(await screen.findByRole('button', { name: '이름 바꾸기' }));
  const title = screen.getByLabelText<HTMLInputElement>('새 제목');
  await user.clear(title);
  await user.type(title, '내가 쓰던 제목');
  api.routes[READ] = () => detailReply([], { title: '최신 대화' });
  api.routes[search] = () => list([]);
  api.routes[RENAME] = () => reply(200, conversation({ title: title.value }));
  await user.click(button('제목 변경 확인'));
  await screen.findByText('검색 결과가 없습니다');
  expect(api.callsTo(RENAME)).toHaveLength(0);
  expect(title.value).toBe('내가 쓰던 제목');
  await screen.findByText('최신 대화');
  await user.click(button('제목 변경 확인'));
  await screen.findByText('제목을 바꿨습니다.');
  expect(api.callsTo(RENAME)).toHaveLength(1);
});

it('바로 복원 전에 다른 탭에서 다시 보관했다면 이전 확인으로 복원하지 않는다', async () => {
  const { api, user } = await openCatalog();
  api.routes[ARCHIVE] = () => {
    api.routes[LIST] = () => list([]);
    api.routes[READ] = () => detailReply([], { archivedAt: '2026-10-01T03:04:05Z' });
    return reply(204);
  };
  await user.click(button('보관'));
  await user.click(button('보관 확인'));
  await screen.findByText('대화가 없습니다');
  api.routes[READ] = () => detailReply([], { archivedAt: '2026-10-01T04:04:05Z' });
  await user.click(button('바로 복원'));
  await screen.findByText(/목록에서 상태를 다시 확인하세요/);
  expect(api.callsTo(ARCHIVE.replace('PUT', 'DELETE'))).toHaveLength(0);
  expect(button('바로 복원').disabled).toBe(true);
});

it('보관 뒤 목록을 갱신하는 동안 더 보기로 재조회를 취소하지 않는다', async () => {
  const { api, user } = await openCatalog({ [LIST]: () => list([conversation()], 'next') });
  let finish!: (value: Response) => void;
  const refreshed = new Promise<Response>(resolve => { finish = resolve; });
  api.routes[ARCHIVE] = () => {
    api.routes[LIST] = () => refreshed;
    api.routes[READ] = () => detailReply([], { archivedAt: '2026-10-01T03:04:05Z' });
    return reply(204);
  };
  await user.click(button('보관'));
  await user.click(button('보관 확인'));
  await waitFor(() => expect(api.callsTo(LIST)).toHaveLength(2));
  expect(button('더 보기').disabled).toBe(true);
  finish(list([]));
  await screen.findByText('대화가 없습니다');
  expect(screen.queryByRole('link', { name: /첫 대화/ })).toBeNull();
});
