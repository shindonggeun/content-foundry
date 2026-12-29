import { act, fireEvent, screen, waitFor, within } from '@testing-library/react';
import { beforeEach, describe, expect, it, vi } from 'vitest';
import type { Asset, AudioTrack } from '@/api/client';
import { AssetView } from '@/components/asset-view';
import { ChannelList } from '@/components/channel-list';
import { Item } from '@/components/import-list';
import { SoundList } from '@/components/sound-list';
import { SoundRegister } from '@/components/sound-register';
import {
  asset,
  ASSET_ID,
  audioTrack,
  CHANNEL_ID,
  channel,
  failure,
  networkError,
  page,
  renderApp,
  reply,
  rights,
  session,
  stubApi,
  TRACK_ID,
} from './helpers';

let search = '';
const replace = vi.fn();
vi.mock('next/navigation', () => ({
  usePathname: () => '/',
  useSearchParams: () => new URLSearchParams(search),
  useRouter: () => ({ replace }),
}));
beforeEach(() => replace.mockClear());

const SESSION = 'GET /api/v1/auth/session';
const CHANNELS = 'GET /api/v1/channels';
const LIST = `GET /api/v1/channels/${CHANNEL_ID}/audio-tracks`;
const CREATE = `POST /api/v1/channels/${CHANNEL_ID}/audio-tracks`;
const ASSET = `GET /api/v1/assets/${ASSET_ID}`;
// 조회는 응답이 없으면 한 번 자동으로 다시 묻는다
const RETRIED = { timeout: 3000 };

const sounds = (items: AudioTrack[], nextCursor: string | null = null) => reply(200, { items, nextCursor });
const base = () => ({
  [SESSION]: () => reply(200, session()),
  [CHANNELS]: () => reply(200, { items: [{ ...channel('history'), channelId: CHANNEL_ID }], nextCursor: null }),
});

describe('들어오는 길', () => {
  it('채널마다 이름에 slug 가 있는 링크가 있다', async () => {
    stubApi({ ...base(), [CHANNELS]: () => page(['history', 'science']) });
    renderApp(<ChannelList />);
    const link = await screen.findByRole('link', { name: 'science 음악과 효과음' });
    expect(link.getAttribute('href')).toBe('/channels/sounds?id=id-science');
  });

  it.each<[string, Partial<Asset>, boolean, boolean]>([
    ['확정한 음성', { kind: 'AUDIO' }, true, false],
    ['권리를 확인한 음성', { kind: 'AUDIO', rightsStatus: 'CLEARED' }, true, true],
    ['확정하지 않은 음성', { kind: 'AUDIO', status: 'PENDING' }, false, false],
    ['권리를 확인한 이미지', { kind: 'IMAGE', rightsStatus: 'CLEARED' }, false, false],
  ])('파일 화면에서 %s', async (_, values, linked, warned) => {
    search = `id=${ASSET_ID}`;
    stubApi({ ...base(), [ASSET]: () => reply(200, asset(values)), [`${ASSET}/content`]: () => new Response('x', { status: 206 }) });
    renderApp(<AssetView />);
    await screen.findByText('종류');
    const link = screen.queryByRole('link', { name: '음악·효과음으로 등록' });
    expect(link?.getAttribute('href')).toBe(linked ? `/sounds/new?asset=${ASSET_ID}` : undefined);
    expect(screen.queryByText(/기한이 지났는지는 반영되지 않습니다/) !== null).toBe(warned);
  });
});

describe('이번에 가져온 파일', () => {
  it.each<[Asset['kind'], number]>([['AUDIO', 1], ['IMAGE', 0]])('%s 의 등록 링크는 %i개다', async (kind, count) => {
    stubApi(base());
    const item = {
      id: 'item',
      file: new File(['abc'], 'song.wav'),
      channel: { channelId: CHANNEL_ID, slug: 'history' },
      upload: { kind, mediaType: 'audio/wav', sourceNote: '녹음' },
      step: 'done' as const,
      failed: false,
      error: null,
      doneBytes: 3,
      sha256: null,
      asset: asset({ kind }),
      idempotencyKey: 'key',
    };
    renderApp(<Item item={item} onRemoved={() => {}} />);
    await screen.findByRole('link', { name: '열기' });
    const links = screen.queryAllByRole('link', { name: '음악·효과음으로 등록' });
    expect(screen.queryAllByText('가져올 때 기준')).toHaveLength(count);
    expect(links.map((link) => link.getAttribute('href'))).toEqual(Array(count).fill(`/sounds/new?asset=${ASSET_ID}`));
  });
});

describe('목록', () => {
  beforeEach(() => {
    search = `id=${CHANNEL_ID}`;
  });
  const effect = audioTrack({
    trackId: 'effect',
    kind: 'EFFECT',
    title: '휙',
    mood: null,
    loudnessLufs: null,
    effectPurpose: 'TRANSITION',
    durationMs: 800,
    rights: rights(),
  });
  const item = (title: string) => within(screen.getByText(title).closest('li')!);

  it('종류마다 적은 값과 권리 상태, 상세 링크를 보이고 확인할 소리를 불러온 것에서만 센다', async () => {
    const api = stubApi({ ...base(), [LIST]: () => sounds([audioTrack({ bpm: 90 }), effect], 'a+b') });
    const { user } = renderApp(<SoundList />);
    await screen.findByText('90 BPM');
    for (const text of ['음악', '61.5초', 'calm', '-14 LUFS']) item('잔잔한 피아노').getByText(text);
    for (const text of ['효과음', '0.8초', '전환']) item('휙').getByText(text);
    item('잔잔한 피아노').getByText('권리 기록 없음');
    item('휙').getByText('사용 가능으로 기록됨');
    expect(screen.getByRole('link', { name: '잔잔한 피아노 상세' }).getAttribute('href')).toBe(`/sounds/view?id=${TRACK_ID}`);
    screen.getByText(/불러온 2개 중 권리를 확인할 소리 1개/);
    screen.getByText(/아직 불러오지 않은 소리는 세지 않았습니다/);

    api.routes[`${LIST}?cursor=a%2Bb`] = () => failure(400, 'VALIDATION_FAILED');
    await user.click(screen.getByRole('button', { name: '더 보기' }));
    await screen.findByRole('alert');
    screen.getByText('휙');

    api.routes[`${LIST}?cursor=a%2Bb`] = () => sounds([audioTrack({ trackId: 'third', title: '셋째' })]);
    await user.click(screen.getByRole('button', { name: '더 보기' }));
    await screen.findByText(/불러온 3개 중 권리를 확인할 소리 2개/);
    expect(screen.queryByText(/아직 불러오지 않은/)).toBeNull();
    expect(screen.queryByRole('button', { name: '더 보기' })).toBeNull();
  });

  it('기한이 지난 소리와 곧 만료되는 소리를 구분하고, 켜 둔 사이 기한이 지나면 바꾼다', async () => {
    const now = Date.parse('2026-12-28T00:00:00Z');
    vi.useFakeTimers({ now, toFake: ['Date', 'setInterval', 'clearInterval'] });
    try {
      const until = (ms: number) => rights({ expiresAt: new Date(now + ms).toISOString() });
      const named = (title: string, ms: number) => audioTrack({ trackId: title, title, rights: until(ms) });
      const items = [named('지난 소리', -1000), named('곧 지날 소리', 30_000), named('여유 있는 소리', 90 * 86_400_000)];
      stubApi({ ...base(), [LIST]: () => sounds(items) });
      renderApp(<SoundList />);
      await screen.findByText('지난 소리');
      item('지난 소리').getByText('기한 지남');
      item('곧 지날 소리').getByText('곧 만료(1시간도 남지 않음)');
      item('여유 있는 소리').getByText('사용 가능으로 기록됨');
      screen.getByText(/불러온 3개 중 권리를 확인할 소리 2개/);
      act(() => void vi.advanceTimersByTime(60_000));
      item('곧 지날 소리').getByText('기한 지남');
    } finally {
      vi.useRealTimers();
    }
  });

  it('종류를 고르면 서버에 그 종류만 묻는다', async () => {
    const api = stubApi({ ...base(), [LIST]: () => sounds([audioTrack(), effect]), [`${LIST}?kind=EFFECT`]: () => sounds([]) });
    const { user } = renderApp(<SoundList />);
    await screen.findByText('잔잔한 피아노');
    const all = screen.getByRole('button', { name: '전체' });
    expect(all.getAttribute('aria-pressed')).toBe('true');
    await user.click(screen.getByRole('button', { name: '효과음' }));
    await screen.findByText('등록한 효과음이 없습니다');
    expect(all.getAttribute('aria-pressed')).toBe('false');
    expect(api.callsTo(`${LIST}?kind=EFFECT`)).toHaveLength(1);
  });

  it('비었으면 알리고 채널 이름을 보인다', async () => {
    stubApi({ ...base(), [LIST]: () => sounds([]) });
    renderApp(<SoundList />);
    await screen.findByText('등록한 소리가 없습니다');
    await screen.findByRole('heading', { name: '음악과 효과음 history' });
  });

  it('읽지 못하면 다시 시도하고, 404 면 다시 시도를 권하지 않는다', async () => {
    const api = stubApi({ ...base(), [LIST]: networkError });
    const { user } = renderApp(<SoundList />);
    const retry = await screen.findByRole('button', { name: '다시 시도' }, RETRIED);
    expect(screen.queryByText('등록한 소리가 없습니다')).toBeNull();
    api.routes[LIST] = () => failure(404, 'RESOURCE_NOT_FOUND');
    await user.click(retry);
    await screen.findByText('찾을 수 없습니다');
    expect(screen.queryByRole('button', { name: '다시 시도' })).toBeNull();
  });

  it.each(['', 'id=../channels'])('주소의 "%s" 로는 요청하지 않는다', async (query) => {
    search = query;
    const api = stubApi(base());
    renderApp(<SoundList />);
    await screen.findByText(/채널을 찾을 수 없습니다/);
    expect(api.callsTo(CHANNELS)).toHaveLength(0);
  });
});

describe('등록', () => {
  beforeEach(() => {
    search = `asset=${ASSET_ID}`;
  });
  const type = (label: string, value: string) => fireEvent.change(screen.getByLabelText(label), { target: { value } });

  async function open(create: () => Response | Promise<Response> = networkError, values: Partial<Asset> = {}) {
    const audio = asset({ kind: 'AUDIO', mediaType: 'audio/wav', durationMs: 5000, channelId: CHANNEL_ID, ...values });
    const api = stubApi({ ...base(), [ASSET]: () => reply(200, audio), [LIST]: () => sounds([]), [CREATE]: create });
    const { user } = renderApp(<SoundRegister />);
    await screen.findByRole('button', { name: '내용 확인' });
    const press = (name: string) => user.click(screen.getByRole('button', { name }));
    const fillMusic = async () => {
      await user.click(screen.getByRole('radio', { name: '음악' }));
      type('제목', ` ${'잔잔한 피아노'.normalize('NFD')} `);
      type('분위기', 'calm');
      type('통합 음량(LUFS)', '-14');
    };
    const sent = () =>
      api.callsTo(CREATE).map(({ init }) => ({
        key: (init.headers as Record<string, string>)['Idempotency-Key'],
        body: JSON.parse(String(init.body)) as unknown,
      }));
    return { api, user, press, fillMusic, sent };
  }

  it('음악은 확인한 뒤에만 보내고, 비운 빠르기와 효과음의 값은 보내지 않는다', async () => {
    const { api, press, fillMusic, sent } = await open(() => reply(201, audioTrack()));
    await fillMusic();
    await press('내용 확인');
    const title = screen.getByRole('heading', { name: '이 내용으로 등록할까요?' });
    expect(document.activeElement).toBe(title);
    screen.getByText('잔잔한 피아노'.normalize('NFC'));
    screen.getByText('-14 LUFS');
    screen.getByText('적지 않음');
    screen.getByText(/고칠 수 없습니다. 틀리면/);
    expect(sent()).toEqual([]);

    await press('고치기');
    expect(document.activeElement).toBe(screen.getByRole('heading', { name: '등록할 내용' }));
    type('빠르기(BPM)', '90');
    await press('내용 확인');
    await press('등록');
    await waitFor(() => expect(replace).toHaveBeenCalledWith(`/sounds/view?id=${TRACK_ID}`));
    expect(sent().map(({ body }) => body)).toEqual([
      { assetId: ASSET_ID, kind: 'MUSIC', title: '잔잔한 피아노'.normalize('NFC'), mood: 'calm', loudnessLufs: -14, bpm: 90 },
    ]);
    expect(api.callsTo(CREATE)[0].init.headers).toMatchObject({ 'X-CSRF-Token': 'csrf-1' });
  });

  it('효과음은 쓰는 자리만 보내고, 앞서 적은 음악의 값은 보내지 않는다', async () => {
    const { user, press, fillMusic, sent } = await open(() => reply(201, audioTrack({ kind: 'EFFECT' })));
    await fillMusic();
    await user.click(screen.getByRole('radio', { name: '효과음' }));
    expect(screen.queryByLabelText('분위기')).toBeNull();
    await user.click(screen.getByRole('radio', { name: '강조' }));
    await press('내용 확인');
    await press('등록');
    await waitFor(() => expect(replace).toHaveBeenCalled());
    expect(sent().map(({ body }) => body)).toEqual([
      { assetId: ASSET_ID, kind: 'EFFECT', title: '잔잔한 피아노'.normalize('NFC'), effectPurpose: 'EMPHASIS' },
    ]);
  });

  it('정확히 5초인 파일은 효과음을 고를 수 있다', async () => {
    await open();
    expect(screen.getByRole<HTMLInputElement>('radio', { name: '효과음' }).disabled).toBe(false);
  });

  it('5초를 1ms 라도 넘으면 효과음을 고를 수 없고 이유를 보인다', async () => {
    await open(networkError, { durationMs: 5001 });
    expect(screen.getByRole<HTMLInputElement>('radio', { name: '효과음' }).disabled).toBe(true);
    screen.getByText(/이 파일은 5.001초입니다/);
  });

  it.each<[Partial<Asset>, RegExp]>([
    [{ kind: 'IMAGE' }, /음성 파일만/],
    [{ kind: 'AUDIO', status: 'PENDING' }, /확정한 파일만/],
  ])('등록할 수 없는 파일에는 폼이 없다 %#', async (values, message) => {
    stubApi({ ...base(), [ASSET]: () => reply(200, asset(values)) });
    renderApp(<SoundRegister />);
    await screen.findByText(message);
    expect(screen.queryByRole('button', { name: '내용 확인' })).toBeNull();
  });

  it('제목이 길면 잘라 보내지 않고 그 칸에서 막는다', async () => {
    const { press, fillMusic } = await open();
    await fillMusic();
    type('제목', '가'.repeat(101));
    await press('내용 확인');
    screen.getByText(/지금 101자/);
    expect(document.activeElement).toBe(screen.getByLabelText('제목'));
    expect(screen.queryByRole('button', { name: '등록' })).toBeNull();
  });

  it('연달아 눌러도 한 번만 보낸다', async () => {
    const { press, fillMusic, sent } = await open(() => reply(201, audioTrack()));
    await fillMusic();
    await press('내용 확인');
    const button = screen.getByRole('button', { name: '등록' });
    fireEvent.click(button);
    fireEvent.click(button);
    await waitFor(() => expect(replace).toHaveBeenCalled());
    expect(sent()).toHaveLength(1);
  });

  it('응답을 잃으면 다시 보내지 않고 목록에서 찾아 상세로 갈 수 있게 한다', async () => {
    const { api, press, fillMusic, sent } = await open();
    api.routes[LIST] = () => sounds([audioTrack({ assetId: 'other', trackId: 'other' }), audioTrack()]);
    await fillMusic();
    await press('내용 확인');
    await press('등록');
    const link = await screen.findByRole('link', { name: '잔잔한 피아노 상세' });
    expect(link.getAttribute('href')).toBe(`/sounds/view?id=${TRACK_ID}`);
    screen.getByText(/응답을 받지 못해 목록에서 확인했습니다/);
    expect(sent()).toHaveLength(1);
    expect(screen.queryByRole('button', { name: '등록' })).toBeNull();
  });

  it('목록에 없으면 사람이 같은 키로 다시 누른다', async () => {
    const { api, press, fillMusic, sent } = await open();
    await fillMusic();
    await press('내용 확인');
    await press('등록');
    await screen.findByText(/아직 등록되지 않았습니다/);
    expect(sent()).toHaveLength(1);
    api.routes[CREATE] = () => reply(201, audioTrack());
    await press('등록');
    await waitFor(() => expect(replace).toHaveBeenCalled());
    const [first, second] = sent();
    expect(second).toEqual(first);
  });

  it('목록도 읽지 못하면 다시 확인만 할 수 있다', async () => {
    const { api, press, fillMusic, sent } = await open();
    api.routes[LIST] = networkError;
    await fillMusic();
    await press('내용 확인');
    await press('등록');
    await screen.findByText(/등록됐는지 알 수 없습니다/);
    expect(screen.queryByRole('button', { name: '등록' })).toBeNull();
    expect(screen.queryByRole('button', { name: '고치기' })).toBeNull();
    api.routes[LIST] = () => sounds([]);
    await press('다시 확인');
    await screen.findByText(/아직 등록되지 않았습니다/);
    screen.getByRole('button', { name: '등록' });
    expect(sent()).toHaveLength(1);
  });

  it('같은 키로 앞의 내용이 등록됐으면 고친 내용은 등록되지 않았다고 알린다', async () => {
    const { api, press, fillMusic, sent } = await open();
    await fillMusic();
    await press('내용 확인');
    await press('등록');
    await screen.findByText(/아직 등록되지 않았습니다/);
    await press('고치기');
    type('제목', '고친 제목');
    api.routes[CREATE] = () => failure(409, 'IDEMPOTENCY_CONFLICT');
    api.routes[LIST] = () => sounds([audioTrack()]);
    await press('내용 확인');
    await press('등록');
    await screen.findByText(/고친 내용은 등록되지 않았습니다/);
    screen.getByRole('link', { name: '잔잔한 피아노 상세' });
    const [first, second] = sent();
    expect(second.key).toBe(first.key);
  });

  it('403 이면 필요한 역할을 알리고 입력을 남긴다', async () => {
    const { press, fillMusic } = await open(() => failure(403, 'CHANNEL_ACCESS_DENIED'));
    screen.getByText(/EDITOR 이상만/);
    await fillMusic();
    await press('내용 확인');
    await press('등록');
    const alert = await screen.findByRole('alert');
    expect(alert.textContent).toContain('EDITOR 이상만');
    expect(alert.textContent).toContain('등록되지 않았습니다');
    expect(screen.getByLabelText<HTMLInputElement>('분위기').value).toBe('calm');
    screen.getByRole('button', { name: '내용 확인' });
  });

  it('이미 등록한 파일이면 등록된 소리로 안내한다', async () => {
    const taken = [{ path: '/assetId', reason: '이미 등록한 파일입니다' }];
    const { api, press, fillMusic } = await open(() => failure(422, 'UNPROCESSABLE_REQUEST', taken));
    api.routes[LIST] = () => sounds([audioTrack()]);
    await fillMusic();
    await press('내용 확인');
    await press('등록');
    await screen.findByText(/앞서 등록한 파일입니다/);
    screen.getByRole('link', { name: '잔잔한 피아노 상세' });
  });

  it('서버가 짚은 이유를 그 칸에 붙이고, 고치면 지운다', async () => {
    const { press, fillMusic } = await open(() => failure(400, 'VALIDATION_FAILED', [{ path: '/mood', reason: '형식이 틀림' }]));
    await fillMusic();
    await press('내용 확인');
    await press('등록');
    await screen.findByRole('alert');
    const mood = screen.getByLabelText('분위기');
    expect(mood.getAttribute('aria-invalid')).toBe('true');
    type('분위기', 'bright');
    expect(mood.getAttribute('aria-invalid')).toBe('false');
  });
});
