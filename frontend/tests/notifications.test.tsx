import { act, fireEvent, screen, waitFor, within } from '@testing-library/react';
import { describe, expect, it, vi } from 'vitest';
import type { Notification, NotificationSettings, QuietHours } from '@/api/notifications';
import { NotificationSettingsScreen } from '@/components/notification-settings';
import { NotificationView } from '@/components/notification-view';
import { failure, networkError, renderApp, reply, session, stubApi } from './helpers';

let pathname: string;
vi.mock('next/navigation', () => ({ usePathname: () => pathname }));

const SESSION = 'GET /api/v1/auth/session';
const SETTINGS = 'GET /api/v1/notification-settings';
const mute = (kind: string) => `PUT /api/v1/notification-settings/muted-kinds/${kind}`;
const unmute = (kind: string) => `DELETE /api/v1/notification-settings/muted-kinds/${kind}`;
const SAVE_QUIET = 'PUT /api/v1/notification-settings/quiet-hours';
const CLEAR_QUIET = 'DELETE /api/v1/notification-settings/quiet-hours';
const NIGHT: QuietHours = { start: '23:00', end: '07:00', zoneId: 'Asia/Seoul' };

const settings = (values: Partial<NotificationSettings> = {}) => () => reply(200, { mutedKinds: [], quietHours: null, ...values });
const returnToTab = () => fireEvent(window, new Event('visibilitychange'));
const settle = () => act(() => new Promise((done) => setTimeout(done, 30)));

async function openSettings(first: Partial<NotificationSettings>, routes: Parameters<typeof stubApi>[0] = {}) {
  const api = stubApi({
    [SESSION]: () => reply(200, session()),
    [SETTINGS]: settings(first),
    'GET /api/v1/push-subscriptions': () => reply(200, { applicationServerKey: null, items: [] }),
    ...routes,
  });
  const app = renderApp(<NotificationSettingsScreen />);
  await screen.findByRole('heading', { name: '조용한 시간' });
  return { api, ...app };
}
const checkbox = (name: string) => screen.getByRole<HTMLInputElement>('checkbox', { name });

describe('종류별 끄기', () => {
  it('체크는 푸시를 받는다는 뜻이고, 바꾸면 바로 보낸다', async () => {
    const { api } = await openSettings({ mutedKinds: ['PUBLISHED'] }, { [unmute('PUBLISHED')]: () => reply(204) });
    expect(screen.getAllByRole('checkbox')).toHaveLength(6);
    const published = checkbox('공개 완료');
    expect([published.checked, checkbox('제작 중단').checked]).toEqual([false, true]);
    published.focus();
    api.routes[SETTINGS] = settings();
    fireEvent.click(published);
    expect(checkbox('공개 완료').checked).toBe(true);
    await screen.findByText('저장했습니다');
    expect(api.callsTo(unmute('PUBLISHED'))[0].init.headers).toEqual({ 'X-CSRF-Token': 'csrf-1' });
    expect(api.callsTo(SETTINGS)).toHaveLength(2);
    expect(document.activeElement).toBe(published);
  });

  it('연달아 누르면 순서대로 하나씩 보내고, 마지막에 한 번 다시 읽는다', async () => {
    let respond: (response: Response) => void = () => {};
    const { api } = await openSettings(
      {},
      {
        [mute('PUBLISHED')]: () => new Promise((resolve) => (respond = resolve)),
        [unmute('PUBLISHED')]: () => reply(204),
        [mute('QUOTA_OR_CREDIT')]: () => reply(204),
      },
    );
    fireEvent.click(checkbox('공개 완료'));
    fireEvent.click(checkbox('공개 완료'));
    fireEvent.click(checkbox('한도나 크레딧 확인'));
    await settle();
    expect([checkbox('공개 완료').checked, checkbox('한도나 크레딧 확인').checked]).toEqual([true, false]);
    expect(api.callsTo(unmute('PUBLISHED'))).toHaveLength(0);
    api.routes[SETTINGS] = settings({ mutedKinds: ['QUOTA_OR_CREDIT'] });
    respond(reply(204));
    await screen.findByText('저장했습니다');
    expect(api.callsTo(unmute('PUBLISHED'))).toHaveLength(1);
    expect(api.callsTo(mute('QUOTA_OR_CREDIT'))).toHaveLength(1);
    expect(api.callsTo(SETTINGS)).toHaveLength(2);
    expect([checkbox('공개 완료').checked, checkbox('한도나 크레딧 확인').checked]).toEqual([true, false]);
  });

  it('실패하면 서버 값으로 되돌리고, 뒤의 성공이 그 이유를 가리지 않는다', async () => {
    await openSettings({}, { [mute('PUBLISHED')]: () => failure(500, 'INTERNAL_ERROR'), [mute('QUOTA_OR_CREDIT')]: () => reply(204) });
    fireEvent.click(checkbox('공개 완료'));
    fireEvent.click(checkbox('한도나 크레딧 확인'));
    expect((await screen.findByRole('alert')).textContent).toContain('INTERNAL_ERROR');
    await waitFor(() => expect(checkbox('공개 완료').checked).toBe(true));
    await settle();
    screen.getByRole('alert');
    expect(screen.queryByText('저장했습니다')).toBeNull();
  });
});

describe('저장한 뒤', () => {
  it('다시 읽지 못해도 저장한 값을 보인다', async () => {
    const { api } = await openSettings({}, { [mute('PUBLISHED')]: () => reply(204) });
    api.routes[SETTINGS] = () => failure(500, 'INTERNAL_ERROR');
    fireEvent.click(checkbox('공개 완료'));
    await screen.findByText(/설정을 다시 읽지 못했습니다/, {}, { timeout: 5000 });
    await settle();
    expect(checkbox('공개 완료').checked).toBe(false);
  }, 10_000);

  it('저장하기 전에 보낸 조회가 늦게 와도 저장한 값을 덮지 않는다', async () => {
    const { api } = await openSettings({}, { [SAVE_QUIET]: () => reply(200, NIGHT) });
    let late: (response: Response) => void = () => {};
    api.routes[SETTINGS] = () => new Promise((resolve) => (late = resolve));
    returnToTab();
    await waitFor(() => expect(api.callsTo(SETTINGS)).toHaveLength(2));
    const answerLate = late;
    fireEvent.change(screen.getByLabelText('시작'), { target: { value: NIGHT.start } });
    fireEvent.change(screen.getByLabelText('끝'), { target: { value: NIGHT.end } });
    fireEvent.click(screen.getByRole('button', { name: '조용한 시간 저장' }));
    await screen.findByText('23:00부터 07:00까지 (Asia/Seoul)');
    answerLate(settings()());
    await settle();
    screen.getByText('23:00부터 07:00까지 (Asia/Seoul)');
  });
});

describe('조용한 시간', () => {
  it('종류의 변경이 실패한 뒤 이어 보내고, 두 구역 모두 서버 값을 보인다', async () => {
    let respond: (response: Response) => void = () => {};
    const { api } = await openSettings({ quietHours: NIGHT }, { [mute('PUBLISHED')]: () => new Promise((resolve) => (respond = resolve)), [CLEAR_QUIET]: () => reply(204) });
    fireEvent.click(checkbox('공개 완료'));
    fireEvent.click(section().getByRole('button', { name: '조용한 시간 없애기' }));
    await settle();
    expect(api.callsTo(CLEAR_QUIET)).toHaveLength(0);
    respond(failure(500, 'INTERNAL_ERROR'));
    await waitFor(() => expect(api.callsTo(CLEAR_QUIET)).toHaveLength(1));
    api.routes[SETTINGS] = settings();
    await section().findByText('조용한 시간을 없앴습니다');
    expect(checkbox('공개 완료').checked).toBe(true);
  });

  const section = () => within(screen.getByRole('region', { name: '조용한 시간' }));
  const type = (label: string, value: string) => fireEvent.change(section().getByLabelText(label), { target: { value } });
  const save = () => fireEvent.click(section().getByRole('button', { name: '조용한 시간 저장' }));

  it('브라우저 시간대로 시작하고, 저장하고, 없앤다', async () => {
    const { api } = await openSettings({}, { [SAVE_QUIET]: ({ body }) => reply(200, JSON.parse(String(body))), [CLEAR_QUIET]: () => reply(204) });
    const zone = section().getByLabelText<HTMLInputElement>('시간대');
    expect(zone.value).toBe(Intl.DateTimeFormat().resolvedOptions().timeZone);
    type('시작', NIGHT.start);
    type('끝', NIGHT.end);
    type('시간대', NIGHT.zoneId);
    api.routes[SETTINGS] = settings({ quietHours: NIGHT });
    save();
    await section().findByText('23:00부터 07:00까지 (Asia/Seoul)');
    expect(JSON.parse(String(api.callsTo(SAVE_QUIET)[0].init.body))).toEqual(NIGHT);
    await section().findByText('저장했습니다');

    api.routes[SETTINGS] = settings();
    fireEvent.click(section().getByRole('button', { name: '조용한 시간 없애기' }));
    await section().findByText('조용한 시간을 없앴습니다');
    section().getByText('정하지 않았습니다');
    expect(document.activeElement).toBe(section().getByRole('heading'));
  });

  it('422 의 이유를 그 칸에 붙이고, 고치면 지운다', async () => {
    await openSettings(
      {},
      { [SAVE_QUIET]: () => failure(422, 'UNPROCESSABLE_REQUEST', [{ path: '/end', reason: '시작과 달라야 합니다' }, { path: '/zoneId', reason: '없는 시간대입니다' }]) },
    );
    type('시작', '07:00');
    type('끝', '07:00');
    type('시간대', 'Asia/Nowhere');
    section().getByLabelText('시간대').focus();
    save();
    await section().findByRole('alert');
    const invalid = (label: string) => section().getByLabelText(label).getAttribute('aria-invalid');
    expect(['시작', '끝', '시간대'].map(invalid)).toEqual(['false', 'true', 'true']);
    expect(document.activeElement).toBe(section().getByLabelText('시간대'));
    type('끝', '08:00');
    expect(['시작', '끝', '시간대'].map(invalid)).toEqual(['false', 'false', 'true']);
    expect(section().getByLabelText<HTMLInputElement>('시간대').value).toBe('Asia/Nowhere');
  });

  it('쓰는 중에 다시 읽어도 입력을 덮지 않는다', async () => {
    const { api } = await openSettings({ quietHours: NIGHT });
    type('시작', '22:30');
    api.routes[SETTINGS] = settings({ quietHours: { ...NIGHT, start: '21:00', end: '06:00' } });
    returnToTab();
    await section().findByText('21:00부터 06:00까지 (Asia/Seoul)');
    expect(['시작', '끝'].map((label) => section().getByLabelText<HTMLInputElement>(label).value)).toEqual(['22:30', '07:00']);
  });
});

describe('알림 하나', () => {
  const ID = '00000000-0000-4000-8000-000000000041';
  const READ = `PUT /api/v1/notifications/${ID}/read`;
  const SUBJECT = '7d3c1a52-9b1e-4c6a-8f10-2b3c4d5e6f70';
  const notification = (values: Partial<Notification> = {}): Notification => ({
    notificationId: ID,
    kind: 'FIRST_REVIEW_READY',
    channelId: 'id-history',
    subjectType: 'CONTENT',
    subjectId: SUBJECT,
    text: '1차 확인을 기다리는 콘텐츠가 있습니다',
    occurredAt: '2026-10-01T03:04:05Z',
    readAt: '2026-10-01T03:05:05Z',
    ...values,
  });
  const openView = (routes: Parameters<typeof stubApi>[0], admin = true, path = `/notifications/${ID}`) => {
    pathname = path;
    const api = stubApi({ [SESSION]: () => reply(200, session({ admin })), ...routes });
    return { api, ...renderApp(<NotificationView />) };
  };

  it('읽음을 한 번 보내고 내용과 대상 ID 를 보인다', async () => {
    const { api } = openView({ [READ]: () => reply(200, notification({ kind: 'PRODUCTION_STOPPED', text: '제작이 멈춘 콘텐츠가 있습니다' })) });
    await screen.findByText('제작이 멈춘 콘텐츠가 있습니다');
    screen.getByText('제작 중단');
    screen.getByText(/처음 읽은 시각/);
    screen.getByText(/확인 화면은 아직 없습니다/);
    screen.getByText(SUBJECT);
    expect(screen.getByRole('link', { name: '알림 설정' }).getAttribute('href')).toBe('/notifications/settings');
    returnToTab();
    await settle();
    expect(api.callsTo(READ).map(({ init }) => init.headers)).toEqual([{ 'X-CSRF-Token': 'csrf-1' }]);
  });

  it.each([['FIRST', '1차', 'first-review'], ['SECOND', '2차', 'final-review']] as const)('%s 확인 알림은 그 콘텐츠의 확인 화면으로 잇는다', async (kind, name, path) => {
    openView({ [READ]: () => reply(200, notification({ kind: `${kind}_REVIEW_READY` })) });
    expect((await screen.findByRole('link', { name: `${name} 확인 열기` })).getAttribute('href')).toBe(`/contents/${path}?id=${SUBJECT}`);
    screen.getByText(`${name} 확인 대기`);
    expect(screen.queryByText(/확인 화면은 아직 없습니다/)).toBeNull();
  });

  it.each([[true, 1], [false, 0]])('재로그인 알림의 연결 링크는 관리자에게만 있다: %s', async (admin, count) => {
    openView({ [READ]: () => reply(200, notification({ kind: 'RELOGIN_REQUIRED', subjectType: 'NONE', subjectId: null, text: '다시 로그인' })) }, admin);
    await screen.findByText('다시 로그인');
    expect(screen.queryAllByRole('link', { name: '계정 연결 확인' })).toHaveLength(count);
    expect(screen.queryByText(/확인 화면은 아직 없습니다/)).toBeNull();
  });

  it('404 는 없거나 볼 수 없는 알림이다', async () => {
    openView({ [READ]: () => failure(404, 'RESOURCE_NOT_FOUND') });
    await screen.findByText(/없거나 지금 볼 수 없는 알림입니다/);
    expect(screen.queryByRole('button', { name: '다시 시도' })).toBeNull();
  });

  it.each(['/notifications/view', `/notifications/${ID.replace('41', 'zz')}`])('%s 는 요청하지 않는다', async (path) => {
    openView({}, true, path);
    await screen.findByText('알림을 찾을 수 없습니다. 주소를 확인하세요');
  });

  it('다른 탭에서 다시 로그인해 토큰이 바뀌었으면 새 토큰으로 다시 시도한다', async () => {
    const { api } = openView({ [READ]: () => failure(403, 'CSRF_TOKEN_INVALID') });
    const retry = await screen.findByRole('button', { name: '다시 시도' });
    api.routes[SESSION] = () => reply(200, { ...session(), csrfToken: 'csrf-2' });
    api.routes[READ] = () => reply(200, notification());
    fireEvent.click(retry);
    await screen.findByRole('link', { name: '1차 확인 열기' });
    expect(api.callsTo(READ).at(-1)!.init.headers).toEqual({ 'X-CSRF-Token': 'csrf-2' });
  });

  it('응답이 없으면 다시 시도할 수 있다', async () => {
    const { api } = openView({ [READ]: networkError });
    const retry = await screen.findByRole('button', { name: '다시 시도' }, { timeout: 3000 });
    api.routes[READ] = () => reply(200, notification());
    fireEvent.click(retry);
    await screen.findByRole('link', { name: '1차 확인 열기' });
  });
});
