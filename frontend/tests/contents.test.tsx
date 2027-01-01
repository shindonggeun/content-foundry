import { fireEvent, screen, waitFor, within } from '@testing-library/react';
import { useSyncExternalStore } from 'react';
import { beforeEach, describe, expect, it, vi } from 'vitest';
import type { ContentState } from '@/api/contents';
import type { Content } from '@/api/conversations';
import { ChannelList } from '@/components/channel-list';
import { ContentList } from '@/components/content-list';
import { ContentView } from '@/components/content-view';
import { content, CONTENT_ID, revision, withScript } from './content-helpers';
import { CHANNEL_ID, channel, failure, networkError, page, renderApp, reply, session, stubApi } from './helpers';

// 화면이 주소를 바꾸면 Next 처럼 다시 그린다
const listeners = new Set<() => void>();
const replaceState = window.history.replaceState.bind(window.history);
vi.spyOn(window.history, 'replaceState').mockImplementation((...state) => {
  replaceState(...state);
  listeners.forEach((listener) => listener());
});
const visit = (search: string) => replaceState(null, '', `/?${search}`);
const subscribe = (listener: () => void) => {
  listeners.add(listener);
  return () => void listeners.delete(listener);
};
vi.mock('next/navigation', () => ({
  usePathname: () => '/',
  useSearchParams: () => new URLSearchParams(useSyncExternalStore(subscribe, () => window.location.search)),
}));
beforeEach(() => visit(`id=${CHANNEL_ID}`));

const LIST = `GET /api/v1/channels/${CHANNEL_ID}/contents`;
const VIEW = `GET /api/v1/contents/${CONTENT_ID}`;
const REVISION = `${VIEW}/revisions/3`;
// 조회는 응답이 없으면 한 번 자동으로 다시 묻는다
const RETRIED = { timeout: 3000 };

const REVIEW: ContentState[] = ['PUBLISH_APPROVAL_REQUIRED', 'REVIEW_REQUIRED', 'AWAITING_SCRIPT_REVIEW'];
const ACTIVE: ContentState[] = [
  'PRIVATE_UPLOADED',
  'UPLOAD_PRIVATE_PENDING',
  'APPROVED',
  'RENDERING',
  'RENDER_READY',
  'ASSETS_PENDING',
  'SCRIPT_READY',
  'CLAIMS_VERIFIED',
  'RESEARCH_READY',
  'DRAFT',
];

type Routes = Parameters<typeof stubApi>[0];
const contents = (items: Content[], nextCursor: string | null = null) => reply(200, { items, nextCursor });
const base = (): Routes => ({
  'GET /api/v1/auth/session': () => reply(200, session()),
  'GET /api/v1/channels': () => reply(200, { items: [{ ...channel('history'), channelId: CHANNEL_ID }], nextCursor: null }),
});
/** 적지 않은 상태는 비어 있다. */
const empty = (states: ContentState[]): Routes => Object.fromEntries(states.map((state) => [`${LIST}?state=${state}`, () => contents([])]));
function open(routes: Routes = {}, children = <ContentList />) {
  const requests: string[] = [];
  const api = stubApi({ ...base(), ...routes });
  const send = globalThis.fetch;
  vi.stubGlobal('fetch', (path: string, init: RequestInit) => {
    if (path.includes('/contents')) requests.push(path.split('/contents')[1]);
    return send(path, init);
  });
  return { api, requests, ...renderApp(children) };
}
const choose = (name: string) => screen.getByRole('button', { name });
const pressed = () => screen.getAllByRole('button', { pressed: true }).map(({ textContent }) => textContent);
const titles = () => screen.queryAllByRole('listitem').map((item) => item.querySelector('a')?.textContent);
const headings = () => screen.queryAllByRole('heading', { level: 2 }).map(({ textContent }) => textContent);

it('채널 목록의 첫 링크가 콘텐츠다', async () => {
  stubApi({ ...base(), 'GET /api/v1/channels': () => page(['science']) });
  renderApp(<ChannelList />);
  const [first] = within(await screen.findByRole('listitem')).getAllByRole('link');
  expect([first.getAttribute('aria-label'), first.getAttribute('href')]).toEqual(['science 콘텐츠', '/channels/contents?id=id-science']);
});

describe('목록', () => {
  it('전체는 요청 하나로 받아 항목마다 상태와 버전을 보인다', async () => {
    const { requests } = open({
      [LIST]: () =>
        contents([
          withScript('대본 있음', { contentId: 'a', state: 'AWAITING_SCRIPT_REVIEW', updatedAt: '2026-10-05T03:04:05Z' }),
          content('방금 만듦', { contentId: 'b' }),
        ]),
    });
    const status = await screen.findByText('불러온 콘텐츠 2개');
    expect(status.getAttribute('role')).toBe('status');
    expect(titles()).toEqual(['대본 있음', '방금 만듦']);
    const [script, draft] = screen.getAllByRole('listitem').map((item) => within(item));
    for (const text of ['1차 확인 대기', '버전 3', '장면 2개']) script.getByText(text);
    for (const text of ['초안', '대본 없음']) draft.getByText(text);
    expect(script.getByRole('link', { name: '대본 있음 열기' }).getAttribute('href')).toBe('/contents/view?id=a');
    expect([...document.querySelectorAll('li:first-child time')].map((time) => time.getAttribute('datetime'))).toEqual([
      '2026-10-01T03:04:05.123456Z',
      '2026-10-05T03:04:05Z',
    ]);
    expect(headings()).toEqual([]);
    expect(requests).toEqual(['']);
    expect(screen.getByRole('link', { name: '콘텐츠 만들기' }).getAttribute('href')).toBe(`/contents/new?channel=${CHANNEL_ID}`);
  });

  it.each<[string, string, ContentState[]]>([
    ['확인할 것', 'review', REVIEW],
    ['진행 중', 'active', ACTIVE],
    ['멈춤', 'blocked', ['BLOCKED']],
    ['예약됨', 'scheduled', ['SCHEDULED']],
    ['공개됨', 'published', ['PUBLISHED']],
  ])('%s 을 누르면 주소에 담고 그 상태만 요청한다', async (name, group, states) => {
    const { requests, user } = open({ [LIST]: () => contents([]), ...empty(states) });
    await screen.findByText('콘텐츠가 없습니다');
    await user.click(choose(name));
    await screen.findByText('이 구분의 콘텐츠가 없습니다');
    expect(window.location.search).toBe(`?id=${CHANNEL_ID}&group=${group}`);
    expect(requests).toEqual(['', ...states.map((state) => `?state=${state}`)]);
    expect(pressed()).toEqual([name]);
    await user.click(choose('전체'));
    await screen.findByText('콘텐츠가 없습니다');
    expect(window.location.search).toBe(`?id=${CHANNEL_ID}`);
  });

  it('끝에 가까운 상태부터 묶고, 더 보기는 다음 쪽이 남은 상태만 받는다', async () => {
    visit(`id=${CHANNEL_ID}&group=active`);
    const at = (state: ContentState, title: string) => content(title, { contentId: title, state });
    const { api, requests, user } = open({
      ...empty(ACTIVE),
      [`${LIST}?state=DRAFT`]: () => contents([at('DRAFT', '초안 1')], 'd+1='),
      [`${LIST}?state=RENDERING`]: () => contents([at('RENDERING', '렌더 1')], 'r1'),
      [`${LIST}?state=SCRIPT_READY`]: () => contents([at('SCRIPT_READY', '대본 1')]),
    });
    const status = await screen.findByText('불러온 콘텐츠 3개, 더 있습니다');
    expect(headings()).toEqual(['렌더 중', '대본 준비됨', '초안']);
    expect(titles()).toEqual(['렌더 1', '대본 1', '초안 1']);

    requests.length = 0;
    api.routes[`${LIST}?state=DRAFT&cursor=d%2B1%3D`] = () => contents([at('DRAFT', '초안 2')], 'd2');
    api.routes[`${LIST}?state=RENDERING&cursor=r1`] = () => contents([at('RENDERING', '렌더 2')]);
    await user.click(choose('더 보기'));
    await screen.findByText('초안 2');
    expect(titles()).toEqual(['렌더 1', '렌더 2', '대본 1', '초안 1', '초안 2']);
    expect(requests).toEqual(['?state=RENDERING&cursor=r1', '?state=DRAFT&cursor=d%2B1%3D']);
    expect(status.textContent).toBe('불러온 콘텐츠 5개, 더 있습니다');

    requests.length = 0;
    api.routes[`${LIST}?state=DRAFT&cursor=d2`] = () => failure(400, 'VALIDATION_FAILED');
    await user.click(choose('더 보기'));
    await screen.findByRole('alert');
    expect(titles()).toHaveLength(5);
    api.routes[`${LIST}?state=DRAFT&cursor=d2`] = () => contents([]);
    await user.click(choose('더 보기'));
    await waitFor(() => expect(status.textContent).toBe('불러온 콘텐츠 5개'));
    expect(requests).toEqual(['?state=DRAFT&cursor=d2', '?state=DRAFT&cursor=d2']);
    expect(screen.queryByRole('button', { name: '더 보기' })).toBeNull();
  });

  it('상태가 하나인 구분은 소제목 없이 보이지 않는 것을 알린다', async () => {
    visit(`id=${CHANNEL_ID}&group=blocked`);
    open({ [`${LIST}?state=BLOCKED`]: () => contents([content('막힘', { state: 'BLOCKED' })]) });
    await screen.findByText('막힘');
    expect(headings()).toEqual([]);
    screen.getByText(/작업이 실패해 멈춘 것은 콘텐츠 상태에 나타나지 않아/);
  });

  it.each(['&group=REVIEW', '&group=constructor', '&group='])('모르는 구분 %s 은 전체다', async (address) => {
    visit(`id=${CHANNEL_ID}${address}`);
    const { requests } = open({ [LIST]: () => contents([]) });
    await screen.findByText('콘텐츠가 없습니다');
    expect(requests).toEqual(['']);
    expect(pressed()).toEqual(['전체']);
  });

  it('취소됨과 정정 필요는 전체에서만 보이고 어느 구분에서도 요청하지 않는다', async () => {
    const all: ContentState[] = [...REVIEW, ...ACTIVE, 'BLOCKED', 'SCHEDULED', 'PUBLISHED'];
    const { requests, user } = open({
      ...empty(all),
      [LIST]: () => contents([content('가', { contentId: 'a', state: 'CANCELLED' }), content('나', { contentId: 'b', state: 'CORRECTION_REQUIRED' })]),
    });
    await screen.findByText('취소됨', { selector: 'li *' });
    screen.getByText('정정 필요', { selector: 'li *' });
    expect(screen.getAllByText('대본 없음')).toHaveLength(2);
    for (const name of ['확인할 것', '진행 중', '멈춤', '예약됨', '공개됨']) {
      await user.click(choose(name));
      await screen.findByText('이 구분의 콘텐츠가 없습니다');
    }
    expect([...requests].sort()).toEqual(['', ...all.map((state) => `?state=${state}`)].sort());
  });

  it('볼 수 없는 채널이면 비었다고 하지 않고 다시 시도를 두지 않는다', async () => {
    open({ [LIST]: () => failure(404, 'RESOURCE_NOT_FOUND') });
    await screen.findByText('찾을 수 없습니다');
    expect(screen.queryByRole('button', { name: '다시 시도' })).toBeNull();
    expect(screen.queryByText('콘텐츠가 없습니다')).toBeNull();
  });

  it('보던 사이 볼 수 없게 되면 목록을 지운다', async () => {
    const { api } = open({ [LIST]: () => contents([content('한글')], 'next') });
    await screen.findByText('한글');
    api.routes[LIST] = () => failure(404, 'RESOURCE_NOT_FOUND');
    fireEvent(window, new Event('visibilitychange'));
    await screen.findByText('찾을 수 없습니다');
    expect(screen.queryByText('한글')).toBeNull();
    expect(screen.queryByText('콘텐츠가 없습니다')).toBeNull();
    expect(screen.queryByRole('button', { name: '더 보기' })).toBeNull();
  });

  it('채널 ID 가 아니면 요청하지 않는다', async () => {
    visit('id=history');
    const { requests } = open();
    await screen.findByText('채널을 찾을 수 없습니다. 주소를 확인하세요');
    expect(requests).toEqual([]);
  });

  it('상태 하나라도 읽지 못하면 없다고 하지 않고 다시 시도하게 한다', async () => {
    visit(`id=${CHANNEL_ID}&group=review`);
    const { api, user } = open({ ...empty(REVIEW), [`${LIST}?state=REVIEW_REQUIRED`]: networkError });
    await screen.findByRole('alert', undefined, RETRIED);
    expect(screen.queryByText('이 구분의 콘텐츠가 없습니다')).toBeNull();
    api.routes[`${LIST}?state=REVIEW_REQUIRED`] = () => contents([content('검수할 영상', { state: 'REVIEW_REQUIRED' })]);
    await user.click(choose('다시 시도'));
    await screen.findByText('검수할 영상');
    expect(headings()).toEqual(['2차 확인 대기']);
  });
});

describe('보기', () => {
  const openView = (routes: Routes) => {
    visit(`id=${CONTENT_ID}`);
    return open(routes, <ContentView />);
  };
  const facts = () => screen.getAllByRole('term').map((term) => `${term.textContent}: ${term.nextElementSibling?.textContent}`);

  it('대본이 없으면 없다고 하고 버전을 요청하지 않는다', async () => {
    const { requests } = openView({ [VIEW]: () => reply(200, content('한글')) });
    await screen.findByRole('heading', { level: 1, name: '한글' });
    screen.getByText('아직 대본이 없습니다');
    await waitFor(() => expect(facts().slice(0, 3)).toEqual(['채널: history', '상태: 초안', '구분: 진행 중']));
    expect(screen.getByRole('link', { name: '이 채널의 콘텐츠' }).getAttribute('href')).toBe(`/channels/contents?id=${CHANNEL_ID}`);
    expect(screen.getByRole('link', { name: 'GPT 작업실' }).getAttribute('href')).toBe(`/channels/conversations?id=${CHANNEL_ID}`);
    expect(requests).toEqual([`/${CONTENT_ID}`]);
  });

  it('현재 버전의 장면을 받은 글자 그대로 보인다', async () => {
    openView({ [VIEW]: () => reply(200, withScript('한글', { state: 'CORRECTION_REQUIRED' })), [REVISION]: () => reply(200, revision()) });
    await screen.findByText('한글의 탄생');
    const [first, second] = screen.getAllByRole('listitem').map((item) => within(item));
    first.getByRole('heading', { name: '장면 1 목표 4.5초' });
    // 띠의 칸은 장면 길이에 비례하고 그 장면으로 이어진다
    const strip = within(screen.getByRole('navigation', { name: '장면 구성' })).getAllByRole('link');
    expect(strip.map((link) => link.getAttribute('href'))).toEqual(['#scene-1', '#scene-2']);
    expect(strip.map((link) => link.style.flexGrow)).toEqual(['4500', '6000']);
    for (const link of strip) expect(document.querySelector(link.getAttribute('href')!)).not.toBeNull();
    const texts = (scene: typeof first) => scene.getAllByRole('definition').map(({ textContent }) => textContent);
    expect(texts(first)).toEqual(['첫 줄\n둘째 줄', '<b>1443년</b>', '궁궐']);
    expect(first.getAllByRole('definition')[0].className).toContain('whitespace-pre-wrap');
    expect(document.querySelector('b')).toBeNull();
    expect(texts(second)).toEqual(['백성을 위해', '세종']);
    expect(second.getAllByRole('term').map(({ textContent }) => textContent)).toEqual(['내레이션', '자막']);
    // 어느 구분도 아니다
    expect(facts().some((fact) => fact.startsWith('구분'))).toBe(false);
  });

  it.each<[ContentState, boolean]>([
    ['SCRIPT_READY', false], ['AWAITING_SCRIPT_REVIEW', true], ['ASSETS_PENDING', true], ['RENDER_READY', true], ['RENDERING', true],
    ['REVIEW_REQUIRED', true], ['APPROVED', false], ['BLOCKED', false],
  ])('%s 상태에서 1차 확인으로 가는 링크를 두는지: %s', async (state, linked) => {
    openView({ [VIEW]: () => reply(200, withScript('한글', { state })), [REVISION]: () => reply(200, revision()) });
    await screen.findByText('백성을 위해');
    // 채널이 보관됐는지 안 뒤에 연다
    await waitFor(() => expect(screen.queryByText(/채널 상태를 확인하고 있습니다/)).toBeNull());
    if (linked) expect((await screen.findByRole('link', { name: '1차 확인 열기' })).getAttribute('href')).toBe(`/contents/first-review?id=${CONTENT_ID}`);
    else expect(screen.queryByRole('link', { name: '1차 확인 열기' })).toBeNull();
  });

  it.each<[ContentState, string | null, string | null]>([
    ['RENDERING', null, null], ['REVIEW_REQUIRED', null, '2차 확인 열기'], ['APPROVED', null, '2차 확인 열기'], ['PUBLISHED', null, '2차 확인 열기'], ['BLOCKED', null, null],
    // 반려해서 돌아온 것인지는 모른다
    ['ASSETS_PENDING', null, '앞의 완성본과 결정 보기'],
    // 보관해도 완성본은 볼 수 있다
    ['REVIEW_REQUIRED', '2026-10-05T00:00:00Z', '2차 확인 열기'],
  ])('%s 상태(보관 %s)에서 2차 확인으로 가는 링크: %s', async (state, archivedAt, name) => {
    openView({ [VIEW]: () => reply(200, withScript('한글', { state, archivedAt })), [REVISION]: () => reply(200, revision()) });
    await screen.findByText('백성을 위해');
    await waitFor(() => expect(screen.queryByText(/채널 상태를 확인하고 있습니다/)).toBeNull());
    const links = screen.getAllByRole('link').filter((link) => link.getAttribute('href') === `/contents/final-review?id=${CONTENT_ID}`);
    // 제작 안내의 버튼은 따로 본다
    const outside = links.filter((link) => !link.closest('[aria-label="영상 제작 안내"]'));
    expect(outside.map((link) => link.textContent)).toEqual(name ? [name] : []);
  });

  it('대본만 읽지 못하면 콘텐츠는 보이고 대본만 다시 읽는다', async () => {
    const { api, user } = openView({ [VIEW]: () => reply(200, withScript('한글')), [REVISION]: networkError });
    const again = await screen.findByRole('button', { name: '대본 다시 시도' }, RETRIED);
    screen.getByRole('heading', { level: 1, name: '한글' });
    api.routes[REVISION] = () => reply(200, revision());
    await user.click(again);
    await screen.findByText('한글의 탄생');
    expect(api.callsTo(VIEW)).toHaveLength(1);
  });

  it('보던 사이 볼 수 없게 되면 지운다', async () => {
    const { api } = openView({ [VIEW]: () => reply(200, content('한글')) });
    await screen.findByRole('heading', { name: '한글' });
    api.routes[VIEW] = () => failure(404, 'RESOURCE_NOT_FOUND');
    fireEvent(window, new Event('visibilitychange'));
    await screen.findByText('찾을 수 없습니다');
    expect(screen.queryByText('한글')).toBeNull();
    expect(screen.queryByRole('button', { name: '다시 시도' })).toBeNull();
  });

  it('콘텐츠 ID 가 아니면 요청하지 않는다', async () => {
    visit('id=1');
    const { requests } = open({}, <ContentView />);
    await screen.findByText('콘텐츠를 찾을 수 없습니다. 주소를 확인하세요');
    expect(requests).toEqual([]);
  });
});
