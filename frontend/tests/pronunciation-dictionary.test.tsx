import { act, fireEvent, screen, waitFor, within } from '@testing-library/react';
import { beforeEach, describe, expect, it, vi } from 'vitest';
import type { PronunciationDictionary } from '@/api/pronunciation';
import { PronunciationDictionaryView } from '@/components/pronunciation-dictionary';
import { CHANNEL_ID, channel, failure, networkError, renderApp, reply, session, stubApi } from './helpers';

let search = '';
vi.mock('next/navigation', () => ({ usePathname: () => '/', useSearchParams: () => new URLSearchParams(search) }));
beforeEach(() => {
  search = `id=${CHANNEL_ID}`;
});

const PATH = `/api/v1/channels/${CHANNEL_ID}/pronunciation-dictionary`;
const READ = `GET ${PATH}`;
const SAVE = `PUT ${PATH}`;
// 조회는 응답이 없으면 한 번 자동으로 다시 묻는다
const RETRIED = { timeout: 3000 };

type Pair = [written: string, spoken: string];
const API: Pair = ['API', '에이피아이'];
const GB: Pair = ['GB', '기가바이트'];
const dictionary = (version: number, ...pairs: Pair[]): PronunciationDictionary => ({
  channelId: CHANNEL_ID,
  version,
  updatedAt: version === 0 ? null : '2026-10-01T03:04:05.123456Z',
  entries: pairs.map(([written, spoken]) => ({ written, spoken })),
});

const input = (label: string) => screen.getByLabelText<HTMLInputElement>(label);
const type = (label: string, value: string) => fireEvent.change(input(label), { target: { value } });
const button = (name: string) => screen.getByRole<HTMLButtonElement>('button', { name });
const conflict = () => screen.findByRole('region', { name: '저장 충돌' });
const noConflict = () => expect(screen.queryByRole('region', { name: '저장 충돌' })).toBeNull();
const focusWindow = () => act(() => void window.dispatchEvent(new Event('visibilitychange')));
const invalid = () => screen.getAllByRole<HTMLInputElement>('textbox').filter((box) => box.getAttribute('aria-invalid') === 'true');
const reasonOf = (box: HTMLElement) =>
  box.getAttribute('aria-describedby')!.split(' ').map((id) => document.getElementById(id)?.textContent).join('');
const pairs = () => {
  const values = screen.queryAllByRole<HTMLInputElement>('textbox').map(({ value }) => value);
  return Array.from({ length: values.length / 2 }, (_, index) => values.slice(index * 2, index * 2 + 2));
};
const leaveBlocked = () => !window.dispatchEvent(new Event('beforeunload', { cancelable: true }));

async function open(first = dictionary(2, API, GB), save: () => Response | Promise<Response> = networkError) {
  const api = stubApi({
    'GET /api/v1/auth/session': () => reply(200, session()),
    'GET /api/v1/channels': () => reply(200, { items: [{ ...channel('history'), channelId: CHANNEL_ID }], nextCursor: null }),
    [READ]: () => reply(200, first),
    [SAVE]: save,
  });
  const app = renderApp(<PronunciationDictionaryView />);
  await screen.findByRole('button', { name: '저장' });
  const press = (name: string) => app.user.click(button(name));
  const add = async (written: string, spoken: string) => {
    await press('항목 더하기');
    const index = pairs().length;
    type(`${index}번 표기`, written);
    type(`${index}번 읽기`, spoken);
  };
  const sent = () =>
    api.callsTo(SAVE).map(({ init }) => ({
      version: new Headers(init.headers).get('If-Match'),
      entries: (JSON.parse(String(init.body)) as PronunciationDictionary).entries.map(({ written, spoken }) => [written, spoken]),
    }));
  return { ...app, api, press, add, sent };
}

describe('보기', () => {
  it('저장한 항목과 채널 이름, 쓰이는 곳을 보이고 제작 설정으로 돌아간다', async () => {
    await open();
    await screen.findByRole('heading', { name: '발음 사전 history' });
    expect(pairs()).toEqual([API, GB]);
    screen.getByText(/앱이 만드는 음성에만/);
    screen.getByText(/이미 만든 음성과 접수한 작업은 그대로/);
    screen.getByText(/OWNER 만/);
    expect(screen.getByRole('link', { name: '제작 설정' }).getAttribute('href')).toBe(`/channels/settings?id=${CHANNEL_ID}`);
  });

  it('저장한 적이 없으면 알리고, 처음 저장할 때 버전 0 을 보낸다', async () => {
    const { api, add, press, sent } = await open(dictionary(0), () => reply(200, dictionary(1, API)));
    screen.getByText('저장한 적이 없습니다');
    screen.getByText('항목이 없습니다. 항목을 더하세요');
    await press('저장');
    screen.getByText('바꾼 값이 없어 저장하지 않았습니다');
    await add(...API);
    await press('저장');
    await screen.findByText('저장했습니다');
    expect(sent()).toEqual([{ version: '"0"', entries: [API] }]);
    const headers = new Headers(api.callsTo(SAVE)[0].init.headers);
    expect([headers.get('X-CSRF-Token'), headers.get('Idempotency-Key')]).toEqual(['csrf-1', null]);
    expect(screen.queryByText('저장한 적이 없습니다')).toBeNull();
  });

  it.each(['', 'id=../channels'])('주소의 "%s" 로는 요청하지 않는다', async (query) => {
    search = query;
    // 준비하지 않은 요청은 실패한다
    stubApi({ 'GET /api/v1/auth/session': () => reply(200, session()) });
    renderApp(<PronunciationDictionaryView />);
    await screen.findByText(/채널을 찾을 수 없습니다/);
  });

  it('볼 수 없는 채널은 404 로만 보인다', async () => {
    stubApi({
      'GET /api/v1/auth/session': () => reply(200, session()),
      'GET /api/v1/channels': () => reply(200, { items: [], nextCursor: null }),
      [READ]: () => failure(404, 'RESOURCE_NOT_FOUND'),
    });
    renderApp(<PronunciationDictionaryView />);
    expect((await screen.findByRole('alert')).textContent).toContain('찾을 수 없습니다');
    expect(screen.queryByRole('button', { name: '저장' })).toBeNull();
  });

  it('규칙에 어긋난 사전도 열어 고쳐 저장한다', async () => {
    const { press, sent } = await open(dictionary(2, API, API, ['', ''], ['DB', '']), () => reply(200, dictionary(3, API)));
    expect(pairs()).toHaveLength(4);
    await press('저장');
    expect(document.activeElement).toBe(input('4번 읽기'));
    await press('4번 항목 지우기');
    await press('2번 항목 지우기');
    await press('저장');
    await screen.findByText('저장했습니다');
    expect(sent()).toEqual([{ version: '"2"', entries: [API] }]);
  });
});

describe('고치기', () => {
  it('더하고 고치고 지운 사전 전체를 NFC 로 보내고, 빈 항목은 빼고 앞뒤 공백은 둔다', async () => {
    const { add, press, sent } = await open(dictionary(2, API, GB), () => reply(200, dictionary(3, GB)));
    type('1번 읽기', '에피'.normalize('NFD'));
    await press('2번 항목 지우기');
    await press('항목 더하기');
    await add('가격'.normalize('NFD'), ' 값 ');
    await press('저장');
    await screen.findByText('저장했습니다');
    expect(sent()).toEqual([{ version: '"2"', entries: [['API', '에피'], ['가격', ' 값 ']] }]);
    expect(pairs()).toEqual([GB]);
  });

  it('더하면 새 표기 칸에, 지우면 남은 항목이나 더하기 버튼에 포커스가 간다', async () => {
    const { press } = await open();
    await press('항목 더하기');
    expect(document.activeElement).toBe(input('3번 표기'));
    await press('1번 항목 지우기');
    const items = () => within(screen.getByRole('list', { name: '발음 항목' })).getAllByRole('listitem');
    expect(document.activeElement).toBe(items()[0]);
    await press('2번 항목 지우기');
    expect(document.activeElement).toBe(items()[0]);
    await press('1번 항목 지우기');
    expect(document.activeElement).toBe(button('항목 더하기'));
  });

  it('한쪽만 비었으면 보내지 않고 그 칸에 알리며, 채우면 지운다', async () => {
    const { add, press, sent } = await open();
    await add('DB', ' ');
    await press('저장');
    expect(invalid()).toEqual([input('3번 읽기')]);
    expect(reasonOf(input('3번 읽기'))).toBe('읽기를 적으세요');
    expect(document.activeElement).toBe(input('3번 읽기'));
    type('3번 읽기', '디비');
    expect(invalid()).toEqual([]);
    expect(screen.queryByRole('alert')).toBeNull();
    expect(sent()).toEqual([]);
  });

  it('저장하지 않은 변경이 있을 때만 창을 닫기 전에 확인받는다', async () => {
    const { press } = await open();
    await press('항목 더하기');
    expect(leaveBlocked()).toBe(false);
    type('3번 표기', 'DB');
    expect(leaveBlocked()).toBe(true);
    type('3번 표기', '');
    expect(leaveBlocked()).toBe(false);
  });

  it('500개면 더하기를 막고 이유를 적는다', async () => {
    const many = Array.from({ length: 499 }, (_, index): Pair => [`T${index}`, '티']);
    await open(dictionary(2, ...many));
    // 500개에서 이름으로 찾으면 느리다
    const add = screen.getByText<HTMLButtonElement>('항목 더하기');
    fireEvent.click(add);
    expect(add.disabled).toBe(true);
    screen.getByText(/500개까지라 더할 수 없습니다/);
  });

  it('본문이 64KiB 를 넘으면 보내지 않고, 줄이면 이유를 지우고 보낸다', async () => {
    const { add, press, sent } = await open(dictionary(2), () => reply(200, dictionary(3, API)));
    // {"entries":[{"written":"DB","spoken":""}]} 는 42바이트다
    await add('DB', `${'가'.repeat(21_831)}ab`);
    await press('저장');
    screen.getByText(/64KiB 까지/);
    expect(sent()).toEqual([]);
    type('1번 읽기', `${'가'.repeat(21_831)}a`);
    expect(screen.queryByText(/64KiB 까지/)).toBeNull();
    await press('저장');
    await screen.findByText('저장했습니다');
  });

  it('칸에서 Enter 로 저장해도 포커스를 잃지 않는다', async () => {
    const { user } = await open(dictionary(2, API), () => reply(200, dictionary(3, ['API', '에피'])));
    type('1번 읽기', '에피');
    await user.type(input('1번 읽기'), '{Enter}');
    await screen.findByText('저장했습니다');
    expect(document.activeElement).toBe(button('저장'));
  });

  it('연달아 제출해도 한 번만 보낸다', async () => {
    const { sent } = await open(dictionary(2, API), () => reply(200, dictionary(3, GB)));
    type('1번 읽기', '에피');
    const form = input('1번 읽기').form!;
    fireEvent.submit(form);
    fireEvent.submit(form);
    await screen.findByText('저장했습니다');
    expect(sent()).toHaveLength(1);
  });
});

describe('거절', () => {
  it('앞에 빈 항목이 있어도 보낸 순서의 항목에 이유를 붙이고 그 칸으로 간다', async () => {
    const reason = '앞의 항목과 표기가 같습니다';
    const { add, press, user } = await open(dictionary(2), () =>
      failure(400, 'VALIDATION_FAILED', [
        { path: '/entries/1/written', reason },
        { path: '/entries/1/spoken', reason: '한 줄로 적으세요' },
        { path: '/entries', reason: '목록이 잘못됐습니다' },
      ]),
    );
    await press('항목 더하기');
    await add(...API);
    await add(...API);
    await press('저장');
    const alert = await screen.findByRole('alert');
    expect(invalid()).toEqual([input('3번 표기'), input('3번 읽기')]);
    expect(reasonOf(input('3번 표기'))).toBe(reason);
    await waitFor(() => expect(document.activeElement).toBe(input('3번 표기')));
    // 칸에 적은 이유를 알림에 또 적지 않는다
    expect(within(alert).getAllByRole('listitem').map(({ textContent }) => textContent)).toEqual(['/entries 목록이 잘못됐습니다']);
    expect(alert.textContent).toContain('고칠 칸 2개');

    // 겹친 앞 항목을 고치면 뒤 항목의 이유도 맞지 않는다
    type('2번 표기', 'DB');
    expect(invalid()).toEqual([input('3번 읽기')]);
    await user.click(button('고칠 칸으로 이동'));
    expect(document.activeElement).toBe(input('3번 읽기'));
    type('3번 읽기', '에피');
    expect(invalid()).toEqual([]);
    expect(pairs()).toEqual([['', ''], ['DB', '에이피아이'], ['API', '에피']]);
  });

  it('403 이면 OWNER 만 저장할 수 있다고 알리고 고친 값을 남긴다', async () => {
    const { press } = await open(dictionary(2, API), () => failure(403, 'CHANNEL_ACCESS_DENIED'));
    type('1번 읽기', '에피');
    await press('저장');
    expect((await screen.findByRole('alert')).textContent).toContain('OWNER 만 저장할 수 있습니다. 고친 값은 저장되지 않았고');
    expect(input('1번 읽기').value).toBe('에피');
  });
});

describe('다른 곳에서 먼저 저장함', () => {
  const theirs = dictionary(3, ['API', '에이피'], GB, ['OS', '오에스']);

  async function openConflict() {
    const app = await open(dictionary(2, API, GB), () => failure(409, 'VERSION_CONFLICT'));
    type('1번 읽기', '에피');
    await app.add('DB', '디비');
    app.api.routes[READ] = () => reply(200, theirs);
    await app.press('저장');
    const region = await conflict();
    expect(within(region).getAllByRole('listitem').map(({ textContent }) => textContent)).toEqual(['API최신 값: 에이피내 값: 에피']);
    expect(pairs()).toEqual([['API', '에피'], GB, ['DB', '디비']]);
    return app;
  }

  it('409 면 입력을 남기고, 합친 뒤 다시 눌러야 새 버전으로 보낸다', async () => {
    const { api, press, sent } = await openConflict();
    await press('저장');
    expect(sent()).toHaveLength(1);
    await press('내가 고친 것만 최신 사전에 합치기');
    noConflict();
    expect(screen.queryByRole('alert')).toBeNull();
    const merged = [['API', '에피'], GB, ['OS', '오에스'], ['DB', '디비']];
    expect(pairs()).toEqual(merged);
    expect(document.activeElement).toBe(button('저장'));
    expect(sent()).toHaveLength(1);
    api.routes[SAVE] = () => reply(200, dictionary(4, ...(merged as Pair[])));
    await press('저장');
    await screen.findByText('저장했습니다');
    expect(sent()[1]).toEqual({ version: '"3"', entries: merged });
  });

  it('최신 값으로 바꾸면 내 수정을 버리고 보내지 않는다', async () => {
    const { press, sent } = await openConflict();
    await press('최신 값으로 바꾸기');
    expect(pairs()).toEqual([['API', '에이피'], GB, ['OS', '오에스']]);
    noConflict();
    await press('저장');
    screen.getByText('바꾼 값이 없어 저장하지 않았습니다');
    expect(sent()).toHaveLength(1);
  });

  it('내가 지운 항목을 다른 곳에서 고쳤으면 고르기 전에 보인다', async () => {
    const { api, press } = await open();
    await press('1번 항목 지우기');
    api.routes[READ] = () => reply(200, theirs);
    focusWindow();
    expect((await conflict()).textContent).toContain('API최신 값: 에이피내 값: 지움');
    expect(pairs()).toEqual([GB]);
  });

  it('고친 것이 없으면 최신 사전으로 바뀌고, 더해 둔 빈 항목은 남는다', async () => {
    const { api, press } = await open();
    await press('항목 더하기');
    api.routes[READ] = () => reply(200, theirs);
    focusWindow();
    await waitFor(() => expect(pairs()).toEqual([['API', '에이피'], GB, ['OS', '오에스'], ['', '']]));
    noConflict();
  });

  it('있는 표기로 바꾼 항목은 합쳐도 원래 항목과 함께 남아 서버가 겹침을 알린다', async () => {
    const { api, press, sent } = await open();
    type('1번 표기', 'GB');
    api.routes[READ] = () => reply(200, dictionary(3, API, GB, ['OS', '오에스']));
    focusWindow();
    expect((await conflict()).textContent).toContain('합치면 양쪽의 변경이 모두 남습니다');
    await press('내가 고친 것만 최신 사전에 합치기');
    const merged = [GB, ['GB', '에이피아이'], ['OS', '오에스']];
    expect(pairs()).toEqual(merged);
    api.routes[SAVE] = () => failure(400, 'VALIDATION_FAILED', [{ path: '/entries/1/written', reason: '앞의 항목과 표기가 같습니다' }]);
    await press('저장');
    await waitFor(() => expect(invalid()).toEqual([input('2번 표기')]));
    expect(sent()).toEqual([{ version: '"3"', entries: merged }]);
  });

  it('고치지 않은 항목의 이유는 최신 사전으로 바뀌면 지운다', async () => {
    const { api, press } = await open(dictionary(2, ['DB', '']));
    await press('저장');
    screen.getByText(/고칠 칸 1개/);
    api.routes[READ] = () => reply(200, dictionary(3, ['DB', '디비']));
    focusWindow();
    await waitFor(() => expect(pairs()).toEqual([['DB', '디비']]));
    expect(screen.queryByRole('alert')).toBeNull();
  });

  it('409 뒤 최신 사전을 읽지 못하면 입력을 남기고, 다시 읽으면 충돌을 보인다', async () => {
    const { api, press } = await open(dictionary(2, API), () => failure(409, 'VERSION_CONFLICT'));
    type('1번 읽기', '에피');
    api.routes[READ] = () => failure(404, 'RESOURCE_NOT_FOUND');
    await press('저장');
    await screen.findByText('최신 사전을 읽지 못했습니다.');
    expect(input('1번 읽기').value).toBe('에피');
    api.routes[READ] = () => reply(200, theirs);
    await press('최신 사전 다시 읽기');
    await conflict();
  });
});

describe('저장 응답을 잃음', () => {
  async function lose(after: () => Response | Promise<Response>) {
    const app = await open(dictionary(2, API));
    type('1번 읽기', '에피');
    app.api.routes[READ] = after;
    await app.press('저장');
    return app;
  }

  it.each<[string, Pair[]]>([
    ['보낸 것과 같으면', [['API', '에피']]],
    ['내 저장 위에 다른 곳에서 더했어도', [['API', '에피'], GB]],
  ])('다시 읽은 사전이 %s 저장된 것으로 알린다', async (_, stored) => {
    const { sent } = await lose(() => reply(200, dictionary(3, ...stored)));
    await screen.findByText(/보낸 변경이 이미 저장돼 있습니다/);
    expect(screen.queryByRole('alert')).toBeNull();
    expect(pairs()).toEqual(stored);
    expect(sent()).toHaveLength(1);
  });

  it('버전이 그대로면 저장되지 않았다고 알리고 자동으로 다시 보내지 않는다', async () => {
    const { sent } = await lose(() => reply(200, dictionary(2, API)));
    await screen.findByText(/다시 읽어 보니 저장되지 않았습니다/);
    expect(input('1번 읽기').value).toBe('에피');
    expect(sent()).toHaveLength(1);
  });

  it('저장되지 않았다고 알린 뒤 늦게 저장된 것을 읽으면 저장된 것으로 고쳐 알린다', async () => {
    const { api } = await lose(() => reply(200, dictionary(2, API)));
    await screen.findByText(/다시 읽어 보니 저장되지 않았습니다/);
    api.routes[READ] = () => reply(200, dictionary(3, ['API', '에피']));
    focusWindow();
    await screen.findByText(/보낸 변경이 이미 저장돼 있습니다/);
    expect(screen.queryByRole('alert')).toBeNull();
    expect(leaveBlocked()).toBe(false);
  });

  it('보내는 동안 창으로 돌아와 내 값을 먼저 읽어도 저장된 것으로 끝난다', async () => {
    let answer: (response: Response) => void = () => {};
    const { api, press } = await open(dictionary(2, API), () => new Promise((resolve) => { answer = resolve; }));
    type('1번 읽기', '에피');
    await press('저장');
    api.routes[READ] = () => reply(200, dictionary(3, ['API', '에피'], GB));
    focusWindow();
    await waitFor(() => expect(pairs()).toHaveLength(2));
    await act(async () => answer(reply(200, dictionary(3, ['API', '에피'], GB))));
    await screen.findByText('저장했습니다');
    noConflict();
  });

  it('다른 값으로 바뀌었으면 충돌을 보인다', async () => {
    await lose(() => reply(200, dictionary(3, ['API', '에이피'])));
    expect((await conflict()).textContent).toContain('최신 값: 에이피내 값: 에피');
  });

  it('다시 읽지도 못하면 모른다고 알리고, 확인할 때까지 고치거나 다시 보내지 못한다', async () => {
    const { api, press, sent } = await lose(networkError);
    await screen.findByText(/저장됐는지 알 수 없습니다/, {}, RETRIED);
    expect(input('1번 읽기').matches(':disabled')).toBe(true);
    await press('저장');
    expect(sent()).toHaveLength(1);
    api.routes[READ] = () => reply(200, dictionary(3, ['API', '에피']));
    await press('최신 사전 다시 읽기');
    await screen.findByText(/보낸 변경이 이미 저장돼 있습니다/);
    expect(input('1번 읽기').matches(':disabled')).toBe(false);
  });
});
