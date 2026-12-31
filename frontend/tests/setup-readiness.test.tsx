import { act, screen, within } from '@testing-library/react';
import { expect, it } from 'vitest';
import { ConnectionScreen } from '@/components/connection-screen';
import { channel, failure, page, renderApp, reply, session, stubApi } from './helpers';

const account = 'GET /api/v1/provider-connections/chatgpt';
const list = 'GET /api/v1/channels';
const read = (slug: string) => `${list}/id-${slug}/production-settings`;
const connected = { status: 'CONNECTED', connectedAt: '2026-10-01T00:00:00Z', scheduledUseConsentedAt: null,
  lastRefreshedAt: null, remoteRevocation: null };

function open(admin = true) {
  const api = stubApi({
    'GET /api/v1/auth/session': () => reply(200, session({ admin })),
    [account]: () => reply(200, connected),
    [list]: () => reply(200, { items: [channel('first')], nextCursor: 'more' }),
    [list + '?cursor=more']: () => page(['second']),
    [read('first')]: () => reply(200, { usingDefaults: true, voiceSourceChosen: false, settings: { voiceId: null, voiceSource: 'SCENE_VIDEO', discoveryTime: null } }),
    [read('second')]: () => reply(200, { usingDefaults: false, voiceSourceChosen: false, settings: { voiceId: 'voice', voiceSource: 'APP_SPEECH', discoveryTime: '07:30' }, zoneId: 'Asia/Seoul' }),
  });
  return { ...renderApp(<ConnectionScreen />), ...api };
}

it('관리자가 아니면 준비 상태나 채널을 조회하지 않는다', async () => {
  const app = open(false);
  await screen.findByText('관리자만 계정 연결을 볼 수 있습니다');
  expect(app.callsTo(account)).toHaveLength(0);
  expect(app.callsTo(list)).toHaveLength(0);
});

it('선택한 채널만 읽고 예약 시각과 구독 사용 동의를 구분한다', async () => {
  const app = open();
  const panel = within(await screen.findByRole('region', { name: '첫 설정 확인' }));
  await panel.findByText('기본값 사용 중');
  await app.user.click(panel.getByText('채널 더 보기'));
  await panel.findByRole('option', { name: 'second' });
  expect(app.callsTo(read('second'))).toHaveLength(0);
  await app.user.selectOptions(panel.getByRole('combobox'), 'id-second');
  await panel.findByText(/소재 수집 07:30/);
  panel.getByText('미동의');
  expect(panel.getByText('제작 설정 열기').getAttribute('href')).toBe('/channels/settings?id=id-second');
  expect(panel.queryByText('기본값 사용 중')).toBeNull();
});

it.each([
  [true, 'SCENE_VIDEO', null, '저장한 값 사용 중', '장면 영상에 든 목소리 · 예약'],
  [true, 'APP_SPEECH', null, '음색 선택 필요', '앱이 만드는 음성 · 대본 승인 전 음색 ID 필요 · 예약'],
  [false, 'SCENE_VIDEO', null, '저장한 값 사용 중', '음성 방식 고르지 않음 · 지금은 장면 영상에 든 목소리 · 예약'],
  [false, 'APP_SPEECH', 'fake-ko', '저장한 값 사용 중', '음성 방식 고르지 않음 · 지금은 앱이 만드는 음성 · 음색 지정 · 예약'],
])('음성 방식을 골랐는지(%s)와 %s, 음색 %s 을 구분한다', async (voiceSourceChosen, voiceSource, voiceId, state, detail) => {
  const app = open();
  app.routes[read('first')] = () => reply(200, {
    usingDefaults: false, voiceSourceChosen, settings: { voiceId, voiceSource, discoveryTime: null },
  });
  await screen.findByText(state);
  expect(screen.getByText(/수집 시각 미설정/).textContent).toMatch(new RegExp(`^${detail}`));
});

it('재조회 오류가 나면 이전 연결이나 설정을 준비된 것으로 안내하지 않는다', async () => {
  const app = open();
  await screen.findByText('연결 완료');
  await screen.findByText('기본값 사용 중');
  app.routes[account] = app.routes[read('first')] = () => failure(403, 'CHANNEL_ACCESS_DENIED');
  await act(async () => { await app.client.invalidateQueries(); });
  await screen.findByText('설정 다시 읽기');
  expect(screen.queryByText('연결 완료')).toBeNull();
  expect(screen.queryByText('기본값 사용 중')).toBeNull();
  expect(screen.queryByRole('button', { name: 'ChatGPT 연결 해제' })).toBeNull();
});

it('재로그인이 필요하면 남은 동의가 있어도 자동화가 준비됐다고 하지 않는다', async () => {
  const app = open();
  app.routes[account] = () => reply(200, { ...connected, status: 'RELOGIN_REQUIRED', scheduledUseConsentedAt: connected.connectedAt });
  app.routes[list] = () => page([]);
  await screen.findByText('재로그인 필요');
  await screen.findByText('채널 목록 열기');
  expect(screen.queryByText('동의 완료')).toBeNull();
  expect(screen.getByText('로그인하기').getAttribute('href')).toBe('#chatgpt');
});

it('해제 뒤 재조회가 실패해도 원격 해지 미확인 안내를 유지한다', async () => {
  const app = open();
  const disconnected = { ...connected, status: 'DISCONNECTED' };
  app.routes['DELETE /api/v1/provider-connections/chatgpt'] = () =>
    reply(200, { ...disconnected, remoteRevocation: 'UNCONFIRMED' });
  const label = 'ChatGPT 연결 해제';
  await app.user.click(await screen.findByRole('button', { name: label }));
  await app.user.click(within(screen.getByRole('group', { name: label + ' 확인' })).getByRole('button', { name: label }));
  const warning = /ChatGPT 설정에서 이 앱의 연결을 직접 끊으세요/;
  await screen.findByText(warning);
  app.routes[account] = () => failure(403, 'CHANNEL_ACCESS_DENIED');
  await act(async () => { await app.client.invalidateQueries({ queryKey: ['chatgpt'] }); });
  const retry = await screen.findByRole('button', { name: '다시 시도' });
  screen.getByText(warning);
  app.routes[account] = () => reply(200, disconnected);
  await app.user.click(retry);
  await screen.findByText('연결을 해제했습니다');
  screen.getByText(warning);
});
