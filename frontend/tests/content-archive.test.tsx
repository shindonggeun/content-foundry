import { screen } from '@testing-library/react';
import { expect, it, vi } from 'vitest';
import { ContentList } from '@/components/content-list';
import { ContentView } from '@/components/content-view';
import { ChannelWriteGuard } from '@/components/content-archive';
import { content, CONTENT_ID, withScript, revision } from './content-helpers';
import { channel, CHANNEL_ID, failure, renderApp, reply, session, stubApi } from './helpers';

vi.mock('next/navigation', () => ({
  usePathname: () => '/',
  useSearchParams: () => new URLSearchParams(window.location.search),
}));

const target = '/api/v1/contents/' + CONTENT_ID;
const channels = 'GET /api/v1/channels';
const list = () => reply(200, { items: [{ ...channel('history'), channelId: CHANNEL_ID }], nextCursor: null });
const base = {
  'GET /api/v1/auth/session': () => reply(200, session()),
  [channels]: list,
};
const button = (name: string) => screen.findByRole('button', { name });

it('보관 전 안내와 충돌 이유를 읽고 재시도 후 바로 복원한다', async () => {
  window.history.replaceState(null, '', '/?id=' + CONTENT_ID);
  let attempts = 0;
  const api = stubApi({
    ...base,
    ['GET ' + target]: () => reply(200, content('달')),
    ['PUT ' + target + '/archive']: () => ++attempts === 1 ? failure(409, 'CONTENT_STATE_CONFLICT') : reply(204),
    ['DELETE ' + target + '/archive']: () => reply(204),
  });
  const { user } = renderApp(<ContentView />);
  await user.click(await button('콘텐츠 보관'));
  screen.getByText(/진행 중인 작업은/);
  expect(attempts).toBe(0);
  await user.click(await button('보관 확인'));
  await screen.findByText('CONTENT_STATE_CONFLICT 설명');
  await user.click(await button('보관 확인'));
  const restore = await button('콘텐츠 복원');
  expect(screen.queryByRole('link', { name: '대본 직접 쓰기' })).toBeNull();
  await user.click(restore);
  await screen.findByRole('link', { name: '대본 직접 쓰기' });
  for (const method of ['PUT', 'DELETE']) {
    const { init } = api.callsTo(method + ' ' + target + '/archive')[0];
    expect(init.headers).toEqual({ 'X-CSRF-Token': 'csrf-1' });
    expect(init.body).toBeUndefined();
  }
});

it('채널이 보관되면 저장된 장면만 읽고 편집이나 콘텐츠 보관을 할 수 없다', async () => {
  window.history.replaceState(null, '', '/?id=' + CONTENT_ID);
  stubApi({
    ...base,
    [channels]: () => reply(200, { items: [], nextCursor: null }),
    [channels + '?archived=true']: list,
    ['GET ' + target]: () => reply(200, withScript('달', { state: 'AWAITING_SCRIPT_REVIEW' })),
    ['GET ' + target + '/revisions/3']: () => reply(200, revision()),
  });
  renderApp(<ContentView />);
  await screen.findByText(/채널 목록에서 먼저 복원/);
  await screen.findByText('백성을 위해');
  expect(screen.queryByRole('link', { name: /직접 편집|GPT 작업실|1차 확인/ })).toBeNull();
  expect(screen.queryByRole('button', { name: '콘텐츠 보관' })).toBeNull();
});

it('상태와 보관 필터 및 제목 검색어를 다음 페이지에도 적용한다', async () => {
  window.history.replaceState(null, '', '/?id=' + CHANNEL_ID + '&group=blocked&archived=true&q=+50%25+');
  const path = channels + '/' + CHANNEL_ID + '/contents?state=BLOCKED&archived=true&q=50%25';
  stubApi({
    ...base,
    [path]: () => reply(200, { items: [], nextCursor: 'a+b' }),
    [path + '&cursor=a%2Bb']: () => reply(200, { items: [content('50%')], nextCursor: null }),
  });
  const { user } = renderApp(<ContentList />);
  await user.click(await button('더 보기'));
  await screen.findByRole('link', { name: '50% 열기' });
});

it('편집 중 다른 탭에서 채널을 보관해도 입력은 남기고 저장을 막는다', async () => {
  window.history.replaceState(null, '', '/?id=' + CHANNEL_ID);
  let stored = false;
  stubApi({
    ...base,
    [channels]: () => stored ? reply(200, { items: [], nextCursor: null }) : list(),
    [channels + '?archived=true']: list,
  });
  const { client, user } = renderApp(
    <ChannelWriteGuard><textarea aria-label="대본" /><button>저장</button></ChannelWriteGuard>,
  );
  await user.type(await screen.findByLabelText('대본'), '작성 중');
  stored = true;
  await client.invalidateQueries({ queryKey: ['channels'] });
  await screen.findByText(/보관한 채널입니다/);
  expect(screen.getByDisplayValue('작성 중')).toBeTruthy();
  expect(screen.getByRole('button', { name: '저장' }).matches(':disabled')).toBe(true);
});
