import { fireEvent, screen, waitFor, within } from '@testing-library/react';
import { useState } from 'react';
import { beforeEach, describe, expect, it, vi } from 'vitest';
import type { Asset, AudioTrack, AudioTrackRights, AudioTrackRightsCreate } from '@/api/client';
import { ImportForm } from '@/components/import-form';
import { FileLibrary } from '@/components/file-library';
import { SoundView } from '@/components/sound-view';
import { expiryOf } from '@/sounds/track';
import {
  asset,
  ASSET_ID,
  audioTrack,
  CHANNEL_ID,
  channel,
  EVIDENCE_ID,
  failure,
  loginScreen,
  networkError,
  renderApp,
  reply,
  rights,
  session,
  stubApi,
  TRACK_ID,
} from './helpers';

let search = '';
vi.mock('next/navigation', () => ({ usePathname: () => '/', useSearchParams: () => new URLSearchParams(search) }));

const SESSION = 'GET /api/v1/auth/session';
const CHANNELS = 'GET /api/v1/channels';
const TRACK = `GET /api/v1/audio-tracks/${TRACK_ID}`;
const RECORD = `POST /api/v1/audio-tracks/${TRACK_ID}/rights`;
const UPLOAD = 'POST /api/v1/assets/uploads';
const UPLOADED_ID = '5e6f7a8b-4444-4555-8666-777788889999';

/** 올리기는 바로 끝난다. 진행과 실패는 import.test.tsx 가 본다. */
class InstantUpload {
  upload = {};
  onload?: () => void;
  status = 204;
  open() {}
  setRequestHeader() {}
  send() {
    queueMicrotask(() => this.onload?.());
  }
  abort() {}
}

beforeEach(() => {
  search = `id=${TRACK_ID}`;
  vi.stubGlobal('XMLHttpRequest', InstantUpload);
});

const LATER = '2026-11-01T00:00:00.5Z';
const input = (label: string) => screen.getByLabelText<HTMLInputElement>(label);
const type = (label: string, value: string) => fireEvent.change(input(label), { target: { value } });
/** 서버가 body 를 기록한 뒤의 소리 */
const recordedAs = (body: AudioTrackRightsCreate, values: Partial<AudioTrackRights> = {}) =>
  audioTrack({
    rights: {
      ...rights({ licenseName: null, source: null, evidenceAssetId: null, confirmedAt: LATER }),
      ...body,
      ...values,
    } as AudioTrackRights,
  });

/** 다른 화면으로 갔다가 돌아온다. */
function Screens() {
  const [shown, setShown] = useState(true);
  return (
    <>
      <button onClick={() => setShown(!shown)}>화면 전환</button>
      {shown && <SoundView />}
    </>
  );
}

/** jsdom 은 이미지를 불러오지 않는다. */
const showEvidence = () => {
  const preview = screen.queryByAltText('고른 증빙 이미지');
  if (preview) fireEvent.load(preview);
};

async function open(first: AudioTrack = audioTrack({ rights: rights() })) {
  const api = stubApi({
    [SESSION]: () => reply(200, session()),
    [CHANNELS]: () =>
      reply(200, { items: [{ ...channel('history'), channelId: CHANNEL_ID }, channel('science')], nextCursor: null }),
    [TRACK]: () => reply(200, first),
    [RECORD]: networkError,
  });
  const { user } = renderApp(<Screens />);
  await screen.findByRole('button', { name: '내용 확인' });
  const press = async (name: string) => {
    await user.click(screen.getByRole('button', { name }));
    if (name === '내용 확인') showEvidence();
  };
  const pick = (name: string | RegExp) => user.click(screen.getByRole('radio', { name }));
  const sent = () =>
    api.callsTo(RECORD).map(({ init }) => ({
      key: (init.headers as Record<string, string>)['Idempotency-Key'],
      body: JSON.parse(String(init.body)) as AudioTrackRightsCreate,
    }));
  /** 앞 기록이 채워 둔 값에 증빙만 고르고 확인 단계까지 간다. */
  const confirmCleared = async () => {
    await pick('사용 가능');
    await pick('마지막 기록의 증빙 이미지');
    await press('내용 확인');
    screen.getByRole('heading', { name: '이 내용으로 기록할까요?' });
  };
  /** 다음 조회부터 이 소리를 돌려준다. */
  const serve = (track: AudioTrack) => (api.routes[TRACK] = () => reply(200, track));
  /** 서버가 기록했지만 응답은 오지 않는다. */
  const loseAfter = (track: AudioTrack) => {
    api.routes[RECORD] = () => {
      serve(track);
      return networkError();
    };
  };
  return { api, user, press, pick, sent, confirmCleared, serve, loseAfter };
}

const CLEARED: AudioTrackRightsCreate = {
  decision: 'CLEARED',
  licenseName: 'CC BY 4.0',
  source: 'https://music.example/piano',
  evidenceAssetId: EVIDENCE_ID,
};
const DONE = '기록했습니다';
const blocked = rights({ decision: 'NOT_PUBLISHABLE', licenseName: null, source: null, evidenceAssetId: null, note: '계약 해지', confirmedBy: 'user-2', confirmedAt: LATER });

describe('상세', () => {
  it('마지막 기록을 보이고, 출처는 링크로 만들지 않으며 앞 기록은 볼 수 없다고 알린다', async () => {
    await open(audioTrack({ rights: rights({ attributionText: '음악: A', confirmedBy: 'user-2', note: '메모' }) }));
    screen.getByText('사용 가능으로 기록됨');
    screen.getByText('다른 사용자 user-2');
    expect(screen.getByText('https://music.example/piano').closest('a')).toBeNull();
    expect(screen.getByRole('link', { name: '증빙 이미지 열기' }).getAttribute('href')).toBe(`/files/view?id=${EVIDENCE_ID}`);
    expect(screen.getByRole('link', { name: '파일 열기' }).getAttribute('href')).toBe(`/files/view?id=${ASSET_ID}`);
    screen.getByText(/아직 이 화면에서 볼 수 없습니다/);
    screen.getByText(/진위나 라이선스의 해석을 확인하지 않습니다/);
    screen.getByText(/REVIEWER 이상만/);
  });

  it('기록이 없으면 없다고 하고 빈 폼을 연다', async () => {
    const { pick } = await open(audioTrack());
    screen.getByText('권리 기록 없음');
    expect(screen.queryByText(/볼 수 없습니다/)).toBeNull();
    await pick('사용 가능');
    expect(input('라이선스 이름').value).toBe('');
    screen.getByText(/고를 수 있는 이미지가 없습니다/);
  });

  it('없거나 볼 수 없는 소리는 404 로만 보인다', async () => {
    stubApi({ [SESSION]: () => reply(200, session()), [TRACK]: () => failure(404, 'RESOURCE_NOT_FOUND') });
    renderApp(<SoundView />);
    expect((await screen.findByRole('alert')).textContent).toContain('찾을 수 없습니다');
    expect(screen.queryByRole('button', { name: '내용 확인' })).toBeNull();
  });

  it('주소가 틀리면 요청하지 않는다', async () => {
    search = 'id=1';
    const api = stubApi({ [SESSION]: () => reply(200, session()) });
    renderApp(<SoundView />);
    await screen.findByText(/소리를 찾을 수 없습니다/);
    expect(api.callsTo(TRACK)).toHaveLength(0);
  });
});

describe('기록', () => {
  it('사용 가능은 확인한 값 그대로 보내고, 만료는 마지막 날의 다음 날 0시다', async () => {
    const { api, pick, press, sent } = await open();
    await pick('사용 가능');
    expect(input('쓸 수 있는 마지막 날').value).toBe('');
    type('설명란 표시 문구', ` ${'음악: 피아노'.normalize('NFD')} `);
    type('쓸 수 있는 마지막 날', '2999-01-31');
    type('메모', '한 줄\n두 줄');
    await pick('마지막 기록의 증빙 이미지');
    await press('내용 확인');

    const expiresAt = expiryOf('2999-01-31');
    screen.getByText('음악: 피아노'.normalize('NFC'));
    screen.getByText(/2999. 2. 1. .*부터 만료로 봅니다 \(.+\)/);
    screen.getByText(/고치거나 지울 수 없습니다/);
    expect(screen.getByAltText('고른 증빙 이미지').getAttribute('src')).toBe(`/api/v1/assets/${EVIDENCE_ID}/content`);
    expect(sent()).toEqual([]);

    const body = { ...CLEARED, attributionText: '음악: 피아노'.normalize('NFC'), expiresAt, note: '한 줄\n두 줄' };
    api.routes[RECORD] = () => reply(201, recordedAs(body));
    await press('기록');
    await screen.findByText(DONE);
    expect(sent().map((request) => request.body)).toEqual([body]);
    expect(api.callsTo(RECORD)[0].init.headers).toMatchObject({ 'X-CSRF-Token': 'csrf-1' });
    expect(document.activeElement).toBe(screen.getByRole('heading', { name: '마지막 권리 기록' }));
    // 새 폼은 새 기록에서 다시 시작하고, 이어서 기록하면 새 키를 쓴다
    await pick('사용 가능');
    expect([input('설명란 표시 문구').value, input('쓸 수 있는 마지막 날').value]).toEqual([body.attributionText, '']);
    api.routes[TRACK] = () => reply(200, recordedAs(body));
    api.routes[RECORD] = () => reply(201, recordedAs({ decision: 'NOT_PUBLISHABLE' }, { confirmedAt: '2026-11-02T00:00:00Z' }));
    await pick('사용 불가');
    await press('내용 확인');
    await press('기록');
    await screen.findByText('사용 불가로 기록됨');
    expect(sent()[1].key).not.toBe(sent()[0].key);
  });

  it('사용 불가는 메모만 보내고, 영상도 공개할 수 없게 된다고 알린다', async () => {
    const { api, pick, press, sent } = await open();
    await pick('사용 불가');
    screen.getByText(/이 소리를 쓴 영상도 공개할 수 없게 됩니다/);
    expect(screen.queryByLabelText('라이선스 이름')).toBeNull();
    type('메모', ' 계약 해지 ');
    await press('내용 확인');
    const body: AudioTrackRightsCreate = { decision: 'NOT_PUBLISHABLE', note: '계약 해지' };
    api.routes[RECORD] = () => reply(201, recordedAs(body));
    await press('기록');
    await screen.findByText('사용 불가로 기록됨');
    expect(sent().map((request) => request.body)).toEqual([body]);
  });

  it('기록하면 파일 보관함이 앞 판정을 다시 보이지 않는다', async () => {
    search = `id=${CHANNEL_ID}`;
    const list = `GET /api/v1/channels/${CHANNEL_ID}/assets`;
    const api = stubApi({
      [SESSION]: () => reply(200, session()),
      [CHANNELS]: () => reply(200, { items: [], nextCursor: null }),
      [`GET /api/v1/channels/${CHANNEL_ID}/storage-usage`]: networkError,
      [list]: () => reply(200, { items: [asset({ kind: 'AUDIO', rightsStatus: 'CLEARED' })], nextCursor: null }),
      [TRACK]: () => reply(200, audioTrack({ rights: rights() })),
      [RECORD]: () => reply(201, recordedAs({ decision: 'NOT_PUBLISHABLE' })),
    });
    const Pages = () => {
      const [library, setLibrary] = useState(true);
      return (
        <>
          <button onClick={() => setLibrary(!library)}>화면 전환</button>
          {library ? <FileLibrary /> : <SoundView />}
        </>
      );
    };
    const { user } = renderApp(<Pages />);
    await screen.findByText('직접 그림');
    search = `id=${TRACK_ID}`;
    await user.click(screen.getByRole('button', { name: '화면 전환' }));
    await user.click(await screen.findByRole('radio', { name: /사용 불가/ }));
    await user.click(screen.getByRole('button', { name: '내용 확인' }));
    await user.click(screen.getByRole('button', { name: '기록' }));
    await waitFor(() => expect(screen.queryByRole('button', { name: '기록' })).toBeNull());

    api.routes[list] = () => new Promise(() => {});
    search = `id=${CHANNEL_ID}`;
    await user.click(screen.getByRole('button', { name: '화면 전환' }));
    await screen.findByText('파일을 불러오는 중입니다');
    expect(screen.queryByText('직접 그림')).toBeNull();
  });

  it('증빙을 고르지 않으면 확인 단계로 가지 않는다', async () => {
    const { pick, press } = await open();
    await pick('사용 가능');
    expect(screen.getByRole<HTMLInputElement>('radio', { name: '마지막 기록의 증빙 이미지' }).checked).toBe(false);
    await press('내용 확인');
    screen.getByText('증빙 이미지를 고르세요');
    expect(document.activeElement).toBe(screen.getByRole('radio', { name: '마지막 기록의 증빙 이미지' }));
    expect(screen.queryByRole('button', { name: '기록' })).toBeNull();
  });

  it('오늘보다 앞선 날은 막는다', async () => {
    const { pick } = await open();
    await pick('사용 가능');
    type('쓸 수 있는 마지막 날', '2000-01-01');
    expect(input('쓸 수 있는 마지막 날').checkValidity()).toBe(false);
  });

  it('고치기로 돌아가면 입력이 남아 있고 초점이 제목에 있다', async () => {
    const { press, pick, confirmCleared, sent } = await open();
    await pick('사용 가능');
    type('라이선스 이름', '구매한 라이선스');
    await confirmCleared();
    expect(document.activeElement).toBe(screen.getByRole('heading', { name: '이 내용으로 기록할까요?' }));
    await press('고치기');
    expect(document.activeElement).toBe(screen.getByRole('heading', { name: '권리 기록하기' }));
    expect(input('라이선스 이름').value).toBe('구매한 라이선스');
    expect(screen.getByRole<HTMLInputElement>('radio', { name: '마지막 기록의 증빙 이미지' }).checked).toBe(true);
    expect(sent()).toEqual([]);
  });

  it('연달아 눌러도 한 번만 보낸다', async () => {
    const { api, confirmCleared, sent } = await open();
    api.routes[RECORD] = () => reply(201, recordedAs(CLEARED));
    await confirmCleared();
    const button = screen.getByRole('button', { name: '기록' });
    fireEvent.click(button);
    fireEvent.click(button);
    await screen.findByText(DONE);
    expect(sent()).toHaveLength(1);
  });

  it('403 이면 필요한 역할과 기록되지 않았음을 알리고 입력을 남긴다', async () => {
    const { api, press, confirmCleared } = await open();
    api.routes[RECORD] = () => failure(403, 'CHANNEL_ACCESS_DENIED');
    await confirmCleared();
    await press('기록');
    const alert = await screen.findByRole('alert');
    expect(alert.textContent).toContain('REVIEWER 이상만');
    expect(alert.textContent).toContain('기록되지 않았습니다');
    expect(input('라이선스 이름').value).toBe('CC BY 4.0');
    screen.getByRole('button', { name: '내용 확인' });
  });

  it('서버가 짚은 만료의 이유를 날짜 칸에 붙인다', async () => {
    const { api, press, confirmCleared } = await open();
    api.routes[RECORD] = () => failure(422, 'UNPROCESSABLE_REQUEST', [{ path: '/expiresAt', reason: '지금보다 뒤여야 합니다' }]);
    await confirmCleared();
    await press('기록');
    await screen.findByRole('alert');
    expect(input('쓸 수 있는 마지막 날').getAttribute('aria-invalid')).toBe('true');
  });

  it('CSRF 토큰이 바뀌었으면 그대로 다시 눌러 새 토큰으로 보낸다', async () => {
    const { api, press, confirmCleared, sent } = await open();
    api.routes[SESSION] = () => reply(200, { ...session(), csrfToken: 'csrf-2' });
    api.routes[RECORD] = () => failure(403, 'CSRF_TOKEN_INVALID');
    await confirmCleared();
    await press('기록');
    await screen.findByText(/세션이 바뀌었습니다/);
    await waitFor(() => expect(api.callsTo(SESSION)).toHaveLength(2));
    api.routes[RECORD] = () => reply(201, recordedAs(CLEARED));
    await press('기록');
    await screen.findByText(DONE);
    expect(api.callsTo(RECORD)[1].init.headers).toMatchObject({ 'X-CSRF-Token': 'csrf-2' });
    expect(sent()[1].key).toBe(sent()[0].key);
  });

  it('401 이면 로그인 화면을 보인다', async () => {
    const { api, press, confirmCleared } = await open();
    api.routes[SESSION] = () => failure(401, 'AUTHENTICATION_REQUIRED');
    api.routes[RECORD] = () => failure(401, 'AUTHENTICATION_REQUIRED');
    await confirmCleared();
    await press('기록');
    await loginScreen();
  });
});

describe('보내기 직전에 다시 읽기', () => {
  it('다른 사람이 남긴 사용 불가를 모르고 덮지 않는다', async () => {
    const { api, press, confirmCleared, sent, serve } = await open();
    await confirmCleared();
    serve(audioTrack({ rights: blocked }));
    await press('기록');
    const alert = await screen.findByRole('alert');
    expect(alert.textContent).toContain('새 권리 기록이 남아 보내지 않았습니다');
    within(alert).getByText('계약 해지');
    within(alert).getByText('다른 사용자 user-2');
    expect(sent()).toEqual([]);
    expect(input('라이선스 이름').value).toBe('CC BY 4.0');

    // 새 기록에는 증빙이 없어 앞의 증빙은 더 고를 수 없다. 판정을 바꿔 다시 확인받는다
    await screen.findByText(/고를 수 있는 이미지가 없습니다/);
    await userPick('사용 불가');
    await press('내용 확인');
    api.routes[RECORD] = () => reply(201, recordedAs({ decision: 'NOT_PUBLISHABLE' }, { confirmedAt: '2026-11-02T00:00:00Z' }));
    await press('기록');
    await screen.findByText(DONE);
    expect(sent()).toHaveLength(1);

    async function userPick(name: string) {
      fireEvent.click(screen.getByRole('radio', { name }));
    }
  });

  it('없던 기록이 생겨도 알아챈다', async () => {
    const { pick, press, sent, serve } = await open(audioTrack());
    await pick('사용 불가');
    await press('내용 확인');
    serve(audioTrack({ rights: rights() }));
    await press('기록');
    await screen.findByText(/새 권리 기록이 남아/);
    expect(sent()).toEqual([]);
  });

  it('다시 읽지 못하면 보내지 않고, 다시 누르면 다시 읽는다', async () => {
    const { api, press, confirmCleared, sent, serve } = await open();
    await confirmCleared();
    api.routes[TRACK] = networkError;
    await press('기록');
    await screen.findByText(/다시 읽지 못해 보내지 않았습니다/);
    expect(sent()).toEqual([]);
    serve(audioTrack({ rights: rights() }));
    api.routes[RECORD] = () => reply(201, recordedAs(CLEARED));
    await press('기록');
    await screen.findByText(DONE);
  });
});

describe('응답을 잃었을 때', () => {
  it('보낸 값과 같은 내 기록이 있으면 기록된 것이다', async () => {
    const { pick, press, confirmCleared, sent, loseAfter } = await open();
    await pick('사용 가능');
    type('쓸 수 있는 마지막 날', '2999-01-31');
    // 서버는 시각의 소수 자리를 떼고 돌려준다
    loseAfter(recordedAs({ ...CLEARED, expiresAt: expiryOf('2999-01-31').replace('.000Z', 'Z') }));
    await confirmCleared();
    await press('기록');
    await screen.findByText(DONE);
    expect(sent()).toHaveLength(1);
  });

  it('마지막 기록이 그대로면 사람이 같은 내용을 같은 키로 다시 보낸다', async () => {
    const { api, press, confirmCleared, sent } = await open();
    await confirmCleared();
    await press('기록');
    await screen.findByText(/아직 기록되지 않았습니다/);
    expect(sent()).toHaveLength(1);
    api.routes[RECORD] = () => reply(201, recordedAs(CLEARED));
    await press('기록');
    await screen.findByText(DONE);
    expect(sent()[1]).toEqual(sent()[0]);
  });

  it('그 뒤 늦게 기록됐으면 다시 보내지 않고 기록된 것으로 본다', async () => {
    const { press, confirmCleared, sent, serve } = await open();
    await confirmCleared();
    await press('기록');
    await screen.findByText(/아직 기록되지 않았습니다/);
    serve(recordedAs(CLEARED));
    await press('기록');
    await screen.findByText(DONE);
    expect(sent()).toHaveLength(1);
  });

  it.each([
    ['다른 내용', blocked],
    ['같은 내용이지만 다른 사람', { ...rights(), confirmedBy: 'user-2', confirmedAt: LATER }],
  ])('%s의 새 기록이면 알 수 없다고 하고 새 기록을 보인다', async (_, record) => {
    const { press, confirmCleared, sent, loseAfter } = await open();
    loseAfter(audioTrack({ rights: record }));
    await confirmCleared();
    await press('기록');
    const alert = await screen.findByRole('alert');
    expect(alert.textContent).toContain('기록됐는지는 알 수 없습니다');
    within(alert).getByText('다른 사용자 user-2');
    screen.getByRole('button', { name: '내용 확인' });
    expect(sent()).toHaveLength(1);
  });

  it('다시 읽지도 못하면 다시 확인만 할 수 있다', async () => {
    const { api, press, confirmCleared, sent, serve } = await open();
    api.routes[RECORD] = () => {
      api.routes[TRACK] = networkError;
      return failure(500, 'INTERNAL_ERROR');
    };
    await confirmCleared();
    await press('기록');
    await screen.findByText(/기록됐는지 알 수 없습니다/);
    for (const name of ['기록', '고치기', '내용 확인']) expect(screen.queryByRole('button', { name })).toBeNull();
    await press('다시 확인');
    await screen.findByText(/기록됐는지 알 수 없습니다/);
    serve(recordedAs(CLEARED));
    await press('다시 확인');
    await screen.findByText(DONE);
    expect(sent()).toHaveLength(1);
  });

  it('앞 요청이 이미 기록돼 옛 응답이 다시 오면 새로 기록된 것으로 알리지 않는다', async () => {
    const { api, press, pick, confirmCleared, sent, loseAfter } = await open();
    // 보낸 것이 기록된 직후 다른 사람이 사용 불가를 남겼다. 증빙은 이번에 올린 것이 아니라 고를 수 없다
    await pick('사용 가능');
    loseAfter(audioTrack({ rights: { ...blocked, evidenceAssetId: EVIDENCE_ID } }));
    await confirmCleared();
    await press('기록');
    await screen.findByText(/기록됐는지는 알 수 없습니다/);

    api.routes[RECORD] = () => reply(201, recordedAs(CLEARED, { confirmedAt: '2026-10-31T00:00:00Z' }));
    await press('내용 확인');
    await press('기록');
    await screen.findByText(/이번에는 새로 기록되지 않았습니다/);
    screen.getByText('사용 불가로 기록됨');
    expect(screen.queryByText(DONE)).toBeNull();

    api.routes[RECORD] = () => reply(201, recordedAs(CLEARED, { confirmedAt: '2026-11-02T00:00:00Z' }));
    await press('내용 확인');
    await press('기록');
    await screen.findByText(DONE);
    const [first, second, third] = sent().map(({ key }) => key);
    expect(second).toBe(first);
    expect(third).not.toBe(first);
  });

  it.each([
    ['앞서 늦게 기록된 것과 같은 응답', LATER, LATER],
    ['서버 시계가 뒤로 간 새 기록', LATER, '2026-10-31T00:00:00Z'],
  ])('%s이 마지막 기록이면 기록된 것이다', async (_, seen, confirmedAt) => {
    const { api, press, confirmCleared, sent, serve } = await open(audioTrack({ rights: rights({ confirmedAt: seen }) }));
    api.routes[RECORD] = () => {
      serve(recordedAs(CLEARED, { confirmedAt }));
      return reply(201, recordedAs(CLEARED, { confirmedAt }));
    };
    await confirmCleared();
    await press('기록');
    await screen.findByText(DONE);
    expect(sent()).toHaveLength(1);
  });

  it('고친 내용을 같은 키로 보내 409 를 받으면 앞 내용이 기록됐다고 알리고 새 키를 쓴다', async () => {
    const { api, press, confirmCleared, sent, serve } = await open();
    await confirmCleared();
    await press('기록');
    await screen.findByText(/아직 기록되지 않았습니다/);
    await press('고치기');
    type('메모', '고친 메모');
    api.routes[RECORD] = () => {
      serve(recordedAs(CLEARED));
      return failure(409, 'IDEMPOTENCY_CONFLICT');
    };
    await press('내용 확인');
    await press('기록');
    await screen.findByText(/고친 내용은 기록되지 않았습니다/);
    expect(input('메모').value).toBe('고친 메모');

    api.routes[RECORD] = () => reply(201, recordedAs(CLEARED, { note: '고친 메모', confirmedAt: '2026-11-02T00:00:00Z' }));
    await press('내용 확인');
    await press('기록');
    await screen.findByText(DONE);
    const [first, second, third] = sent().map(({ key }) => key);
    expect(second).toBe(first);
    expect(third).not.toBe(first);
  });
});

describe('화면을 떠났다 돌아왔을 때', () => {
  it('결과를 모르는 기록이 있으면 새로 보내지 않고 확인부터 하게 한다', async () => {
    const { api, press, confirmCleared, sent, serve } = await open();
    api.routes[RECORD] = () => {
      api.routes[TRACK] = networkError;
      return networkError();
    };
    await confirmCleared();
    await press('기록');
    await screen.findByText(/기록됐는지 알 수 없습니다/);
    await press('화면 전환');
    serve(audioTrack({ rights: rights() }));
    await press('화면 전환');
    await screen.findByText(/결과를 확인하지 못했습니다/);
    for (const name of ['기록', '고치기', '내용 확인']) expect(screen.queryByRole('button', { name })).toBeNull();

    // 아직 기록되지 않았으면 같은 내용을 같은 키로 다시 보낸다
    await press('다시 확인');
    await screen.findByText(/아직 기록되지 않았습니다/);
    showEvidence();
    api.routes[RECORD] = () => reply(201, recordedAs(CLEARED));
    await press('기록');
    await screen.findByText(DONE);
    expect(sent()[1]).toEqual(sent()[0]);
  });

  it('보내는 사이 떠났어도 늦게 온 응답으로 정리해 다시 묻지 않는다', async () => {
    const { api, press, confirmCleared, sent } = await open();
    let answer: (response: Response) => void = () => {};
    api.routes[RECORD] = () => new Promise<Response>((resolve) => (answer = resolve));
    await confirmCleared();
    await press('기록');
    await waitFor(() => expect(sent()).toHaveLength(1));
    await press('화면 전환');
    api.routes[TRACK] = () => reply(200, recordedAs(CLEARED));
    answer(reply(201, recordedAs(CLEARED)));
    await waitFor(() => new Promise((resolve) => setTimeout(resolve, 20)));
    await press('화면 전환');
    screen.getByRole('heading', { name: '권리 기록하기' });
    expect(screen.queryByText(/결과를 확인하지 못했습니다/)).toBeNull();
  });

  it('결과를 모르는 동안에만 새로고침을 막는다', async () => {
    const { api, press, confirmCleared, serve } = await open();
    const leave = () => !window.dispatchEvent(new Event('beforeunload', { cancelable: true }));
    await confirmCleared();
    expect(leave()).toBe(false);
    api.routes[RECORD] = () => {
      api.routes[TRACK] = networkError;
      return networkError();
    };
    await press('기록');
    await screen.findByText(/기록됐는지 알 수 없습니다/);
    expect(leave()).toBe(true);
    serve(recordedAs(CLEARED));
    await press('다시 확인');
    await screen.findByText(DONE);
    expect(leave()).toBe(false);
  });
});

it('기록한 뒤 다른 사람의 새 기록이 보이면 내가 기록했다고 하지 않는다', async () => {
  const { api, press, confirmCleared, serve } = await open();
  api.routes[RECORD] = () => reply(201, recordedAs(CLEARED));
  await confirmCleared();
  await press('기록');
  await screen.findByText(DONE);
  serve(audioTrack({ rights: { ...blocked, confirmedAt: '2026-11-02T00:00:00Z' } }));
  fireEvent(window, new Event('visibilitychange'));
  await screen.findByText('사용 불가로 기록됨');
  expect(screen.queryByText(DONE)).toBeNull();
});

describe('증빙 확인', () => {
  it('증빙 이미지가 보이기 전에는 보내지 않고, 불러오지 못하면 다시 불러온다', async () => {
    const { api, user, press, pick, sent } = await open();
    api.routes[RECORD] = () => reply(201, recordedAs(CLEARED));
    await pick('사용 가능');
    await pick('마지막 기록의 증빙 이미지');
    await user.click(screen.getByRole('button', { name: '내용 확인' }));
    fireEvent.error(screen.getByAltText('고른 증빙 이미지'));
    screen.getByText(/불러오지 못했습니다/);
    await press('기록');
    expect(sent()).toEqual([]);
    await press('다시 불러오기');
    showEvidence();
    await press('기록');
    await screen.findByText(DONE);
    expect(sent()).toHaveLength(1);
  });

  it('골라 놓고 올리지 않은 이미지가 있으면 확인 단계에서 알린다', async () => {
    const { user, press, pick } = await open();
    await pick('사용 가능');
    await pick('마지막 기록의 증빙 이미지');
    await user.upload(input('올릴 이미지'), new File(['abc'], 'new.png'));
    await press('내용 확인');
    screen.getByText(/올리지 않았거나 올리는 중인 이미지가 있습니다/);
  });

  it('올리기에서 막힌 파일이 있어도 틀린 칸으로 간다', async () => {
    const { user, press, pick } = await open();
    await pick('사용 가능');
    await user.upload(input('올릴 이미지'), new File(['abc'], 'license.pdf'));
    await press('이미지 올리기');
    expect(input('올릴 이미지').getAttribute('aria-invalid')).toBe('true');
    await pick('마지막 기록의 증빙 이미지');
    type('메모', '가'.repeat(501));
    await press('내용 확인');
    expect(document.activeElement).toBe(input('메모'));
  });
});

describe('증빙 올리기', () => {
  const uploaded = (values: Partial<Asset> = {}) => asset({ assetId: UPLOADED_ID, channelId: CHANNEL_ID, ...values });
  const image = (name = 'license.png') => new File(['abc'], name);

  it('입력을 남긴 채 이 채널에 올리고, 고른 뒤에만 쓴다', async () => {
    const { api, user, pick, press } = await open(audioTrack());
    api.routes[UPLOAD] = () => reply(201, uploaded());
    await pick('사용 가능');
    type('라이선스 이름', '구매한 라이선스');
    await user.upload(input('올릴 이미지'), image());
    await press('이미지 올리기');
    const option = await screen.findByRole<HTMLInputElement>('radio', { name: 'license.png (3B) · 잔잔한 피아노 이용 조건' });
    expect(option.checked).toBe(false);
    expect(input('라이선스 이름').value).toBe('구매한 라이선스');
    expect(JSON.parse(String(api.callsTo(UPLOAD)[0].init.body))).toMatchObject({
      channelId: CHANNEL_ID,
      kind: 'IMAGE',
      mediaType: 'image/png',
      sourceNote: '잔잔한 피아노 이용 조건',
    });

    type('출처', '직접 구매');
    await user.click(option);
    await press('내용 확인');
    expect(screen.getByAltText('고른 증빙 이미지').getAttribute('src')).toBe(`/api/v1/assets/${UPLOADED_ID}/content`);
  });

  it('실패하면 이유와 다시 시도를 그대로 보인다', async () => {
    const { api, user, pick, press } = await open(audioTrack());
    api.routes[UPLOAD] = () => failure(503, 'STORAGE_UNAVAILABLE');
    await pick('사용 가능');
    await user.upload(input('올릴 이미지'), image());
    await press('이미지 올리기');
    await screen.findByText(/저장소 설정을 확인하세요/);
    api.routes[UPLOAD] = () => reply(201, uploaded());
    await press('다시 시도');
    await screen.findByRole('radio', { name: 'license.png (3B) · 잔잔한 피아노 이용 조건' });
    expect(document.activeElement).toBe(screen.getByText('고를 수 있는 이미지 1개'));
  });

  it.each([
    ['song.mp3', '증빙은 png, jpg, webp 이미지만 받습니다'],
    ['page.pdf', '증빙은 png, jpg, webp 이미지만 받습니다'],
  ])('%s 는 올리지 않는다', async (name, message) => {
    const { api, user, pick, press } = await open(audioTrack());
    await pick('사용 가능');
    await user.upload(input('올릴 이미지'), image(name));
    await press('이미지 올리기');
    screen.getByText(message);
    expect(api.callsTo(UPLOAD)).toHaveLength(0);
  });

  it('다른 채널에 가져온 이미지는 고를 수 없다', async () => {
    const api = stubApi({
      [SESSION]: () => reply(200, session()),
      [CHANNELS]: () =>
        reply(200, { items: [{ ...channel('history'), channelId: CHANNEL_ID }, channel('science')], nextCursor: null }),
      [TRACK]: () => reply(200, audioTrack()),
      [UPLOAD]: (init) => {
        const { channelId } = JSON.parse(String(init.body)) as { channelId: string };
        return reply(201, uploaded(channelId === CHANNEL_ID ? {} : { assetId: 'other', channelId }));
      },
    });
    const { user } = renderApp(
      <>
        <ImportForm />
        <SoundView />
      </>,
    );
    await user.click(await screen.findByRole('radio', { name: '사용 가능' }));
    await screen.findByRole('option', { name: 'science' });
    for (const [slug, name] of [['science', 'other.png'], ['history', 'mine.png']]) {
      await user.selectOptions(input('채널'), slug);
      await user.type(input('출처 메모'), '화면');
      await user.upload(input('파일'), image(name));
      await user.click(await screen.findByRole('button', { name: '가져오기' }));
    }
    await screen.findByRole('radio', { name: 'mine.png (3B) · 화면' });
    expect(api.callsTo(UPLOAD)).toHaveLength(2);
    expect(screen.queryByRole('radio', { name: /other.png/ })).toBeNull();
  });
});
