import { screen } from '@testing-library/react';
import { expect, it, vi } from 'vitest';
import { ChannelList } from '@/components/channel-list';
import { useChannelArchiveState } from '@/components/channel-archive';
import { failure, page, renderApp, reply, session, stubApi } from './helpers';

vi.mock('next/navigation', () => ({ usePathname: () => '/', useRouter: () => ({}) }));

const list = 'GET /api/v1/channels';
const archive = '/api/v1/channels/id-history/archive';
const base = { 'GET /api/v1/auth/session': () => reply(200, session()) };
const button = (name: string) => screen.findByRole('button', { name });

it('영향을 확인한 뒤에만 보관하고 같은 화면에서 복원한다', async () => {
  let stored = false;
  const api = stubApi({
    ...base,
    [list]: () => page(stored ? [] : ['history']),
    [`PUT ${archive}`]: () => {
      stored = true;
      return reply(204);
    },
    [`DELETE ${archive}`]: () => {
      stored = false;
      return reply(204);
    },
  });
  const { user } = renderApp(<ChannelList />);
  await user.click(await button('채널 보관'));
  screen.getByText(/예약 소재 수집/);
  await user.click(await button('취소'));
  expect(api.callsTo(`PUT ${archive}`)).toHaveLength(0);
  await user.click(await button('채널 보관'));
  await user.click(await button('보관 확인'));
  await screen.findByText('볼 수 있는 채널이 없습니다');
  expect(api.callsTo(`PUT ${archive}`)[0].init.headers).toEqual({ 'X-CSRF-Token': 'csrf-1' });
  await user.click(await button('채널 복원'));
  await screen.findByText('history');
  expect(api.callsTo(`DELETE ${archive}`)).toHaveLength(1);
});

it('보관 실패 이유와 다음 행동을 보여 주고 보관 목록에는 콘텐츠 조회 링크만 둔다', async () => {
  stubApi({
    ...base,
    [list]: () => page(['history']),
    [`${list}?archived=true`]: () => page(['science']),
    [`PUT ${archive}`]: () => failure(409, 'CONTENT_STATE_CONFLICT'),
  });
  const { user } = renderApp(<ChannelList />);
  await user.click(await button('채널 보관'));
  await user.click(await button('보관 확인'));
  await screen.findByText('CONTENT_STATE_CONFLICT 설명');
  screen.getByText(/끝난 뒤 다시 시도/);
  await user.click(await button('보관한 것 보기'));
  await screen.findByRole('link', { name: 'science 콘텐츠' });
  expect(screen.queryByRole('link', { name: /science 주제 입력/ })).toBeNull();
  expect(screen.queryByRole('button', { name: '채널 이름 바꾸기' })).toBeNull();
  await button('채널 복원');
});

function Check() {
  const state = useChannelArchiveState('id-history');
  return <p>{state.loading ? '조회 중' : state.unknown ? '확인 실패' : state.archived ? state.name : '활성'}</p>;
}

it('사용 중인 채널에 없으면 보관 목록의 다음 쪽까지 확인한다', async () => {
  stubApi({
    ...base,
    [list]: () => page([]),
    [`${list}?archived=true`]: () => page(['science'], 'a+b'),
    [`${list}?archived=true&cursor=a%2Bb`]: () => page(['history']),
  });
  renderApp(<Check />);
  await screen.findByText('history');
});
