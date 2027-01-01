import { act, fireEvent, screen, waitFor, within } from '@testing-library/react';
import { useState } from 'react';
import { beforeEach, describe, expect, it, vi } from 'vitest';
import type { Asset, AssetRights, AssetRightsCreate, AssetRightsRecord, Channel } from '@/api/client';
import { AssetRightsView } from '@/components/asset-rights-view';
import { AssetView } from '@/components/asset-view';
import { copyOf } from '@/files/rights';
import { replaceSession } from '@/session/session';
import { expiryOf } from '@/sounds/track';
import {
  asset,
  ASSET_ID,
  CHANNEL_ID,
  channel,
  EVIDENCE_ID,
  failure,
  networkError,
  renderApp,
  reply,
  session,
  stubApi,
} from './helpers';

let search = '';
vi.mock('next/navigation', () => ({ usePathname: () => '/', useSearchParams: () => new URLSearchParams(search) }));

const SESSION = 'GET /api/v1/auth/session';
const CHANNELS = 'GET /api/v1/channels';
const ASSET = `GET /api/v1/assets/${ASSET_ID}`;
const RIGHTS = `${ASSET}/rights`;
const RECORD = `POST /api/v1/assets/${ASSET_ID}/rights`;
const ASSETS = `GET /api/v1/channels/${CHANNEL_ID}/assets`;
const OTHER_ID = '2b3c4d5e-6666-4777-8888-9999aaaabbbb';
const FIRST = '11111111-1111-4111-8111-111111111111';
const SECOND = '22222222-2222-4222-8222-222222222222';
const LATER = '2026-11-01T00:00:00Z';
// 조회는 응답이 없으면 한 번 자동으로 다시 묻는다
const RETRIED = { timeout: 3000 };

/** 역할을 주지 않으면 이전 API 의 응답이다. */
const channels = (myRole?: Channel['myRole']) => () =>
  reply(200, { items: [{ ...channel('history'), channelId: CHANNEL_ID, ...(myRole && { myRole }) }], nextCursor: null });
const video = (values: Partial<Asset> = {}) =>
  asset({ channelId: CHANNEL_ID, kind: 'VIDEO', mediaType: 'video/mp4', durationMs: 8000, sourceNote: '첫 장면', ...values });
const rightsRecord = (values: Partial<AssetRightsRecord> = {}): AssetRightsRecord => ({
  rightsId: FIRST,
  decision: 'CLEARED',
  toolName: '영상 도구',
  licenseName: '유료 요금제 약관',
  source: 'https://tool.example/terms',
  attributionText: null,
  evidenceAssetId: EVIDENCE_ID,
  expiresAt: null,
  note: null,
  confirmedBy: 'user-1',
  confirmedAt: '2026-10-02T03:04:05Z',
  expired: false,
  ...values,
});
const withdrawn = (values: Partial<AssetRightsRecord> = {}) =>
  rightsRecord({
    rightsId: SECOND,
    decision: 'NOT_PUBLISHABLE',
    toolName: null,
    licenseName: null,
    source: null,
    evidenceAssetId: null,
    confirmedAt: LATER,
    ...values,
  });
/** 다른 사람이 그 사이 남긴 확인. */
const byOther = (confirmedAt: string) => rightsRecord({ rightsId: OTHER_ID, confirmedBy: 'user-2', confirmedAt });
const state = (rights: AssetRightsRecord | null, values: Partial<AssetRights> = {}): AssetRights => ({
  assetId: ASSET_ID,
  rightsStatus: rights && !rights.expired ? rights.decision : 'REVIEW_REQUIRED',
  rights,
  ...values,
});
/** 서버가 body 를 기록한 뒤의 권리. */
const recordedAs = (body: AssetRightsCreate, values: Partial<AssetRightsRecord> = {}) => {
  const saved = { ...withdrawn(), ...body, ...values } as AssetRightsRecord & AssetRightsCreate;
  delete saved.lastRightsId;
  return state(saved);
};

const CLEARED: AssetRightsCreate = {
  decision: 'CLEARED',
  toolName: '영상 도구',
  licenseName: '유료 요금제 약관',
  source: 'https://tool.example/terms',
  evidenceAssetId: EVIDENCE_ID,
  lastRightsId: FIRST,
};
const DONE = '기록했습니다';
const WITHDRAW = '사용 불가(앞의 확인 거두기)';
const REOPEN = '권한을 받았으면 다시 열기';
const input = (label: string) => screen.getByLabelText<HTMLInputElement>(label);
const type = (label: string, value: string) => fireEvent.change(input(label), { target: { value } });
const statement = () => screen.getByRole<HTMLInputElement>('checkbox', { name: /직접 읽었고/ });
const noButtons = (...names: string[]) => {
  for (const name of names) expect(screen.queryByRole('button', { name })).toBeNull();
};
/** 숨긴 입력 단계가 아니라 지금 보이는 단계에 있다. */
const shown = (text: RegExp) => screen.queryAllByText(text).some((found) => !found.closest('[hidden]'));
/** jsdom 은 이미지를 불러오지 않는다. */
const showEvidence = () => fireEvent.load(screen.getByAltText('고른 증빙 이미지'));

/** 다른 화면으로 갔다가 돌아온다. 그 사이 search 를 바꾸면 다른 영상이 열린다. */
function Screens() {
  const [open, setOpen] = useState(true);
  return (
    <>
      <button onClick={() => setOpen(!open)}>화면 전환</button>
      {open && <AssetRightsView />}
    </>
  );
}

beforeEach(() => {
  search = `id=${ASSET_ID}`;
});

type Routes = Parameters<typeof stubApi>[0];
const base = (values: Partial<Asset> = {}): Routes => ({
  [SESSION]: () => reply(200, session()),
  [CHANNELS]: channels(),
  [ASSET]: () => reply(200, video(values)),
  [`${ASSET}/content`]: () => new Response('x', { status: 206 }),
});

async function open(first: AssetRights = state(rightsRecord()), routes: Routes = {}) {
  const api = stubApi({ ...base(), [RIGHTS]: () => reply(200, first), [RECORD]: networkError, ...routes });
  const { user, client } = renderApp(<Screens />);
  await screen.findByRole('heading', { name: '권리 기록하기' });
  const press = (name: string) => user.click(screen.getByRole('button', { name }));
  const pick = (name: string | RegExp) => user.click(screen.getByRole('radio', { name }));
  const sent = () =>
    api.callsTo(RECORD).map(({ init }) => ({
      key: (init.headers as Record<string, string>)['Idempotency-Key'],
      body: JSON.parse(String(init.body)) as AssetRightsCreate,
    }));
  /** 확인 단계에서 이미지를 보고 직접 확인을 켠다. */
  const agree = async () => {
    await press('내용 확인');
    showEvidence();
    await user.click(statement());
  };
  /** 앞 기록이 채운 칸에 증빙만 고른다. */
  const confirmCleared = async () => {
    await pick('사용 가능');
    await pick('마지막 기록의 증빙 이미지');
    await agree();
  };
  const confirmWithdraw = async () => {
    await pick(WITHDRAW);
    await press('내용 확인');
  };
  const serve = (next: AssetRights) => (api.routes[RIGHTS] = () => reply(200, next));
  /** 서버가 기록했지만 응답은 오지 않는다. */
  const loseAfter = (next: AssetRights) => {
    api.routes[RECORD] = () => {
      serve(next);
      return networkError();
    };
  };
  return { api, user, client, press, pick, sent, agree, confirmCleared, confirmWithdraw, serve, loseAfter };
}

describe('보기', () => {
  it('영상과 마지막 기록을 보이고, 본 곳과 메모는 링크로 만들지 않는다', async () => {
    await open(state(rightsRecord({ note: 'https://memo.example', confirmedBy: 'user-2', expiresAt: '2999-01-31T15:00:00Z' })));
    await screen.findByLabelText('미리보기');
    const section = within(screen.getByRole('heading', { name: '마지막 권리 기록' }).closest('section')!);
    for (const text of ['사용 가능으로 기록됨', '만든 도구', '영상 도구', '이용 조건의 이름', '유료 요금제 약관', '이용 조건을 본 곳', '다른 사용자 user-2']) {
      section.getByText(text);
    }
    for (const text of ['https://tool.example/terms', 'https://memo.example']) expect(section.getByText(text).closest('a')).toBeNull();
    expect(section.getByRole('link', { name: '증빙 이미지 열기' }).getAttribute('href')).toBe(`/files/view?id=${EVIDENCE_ID}`);
    screen.getByText('첫 장면');
    expect(screen.getByRole('link', { name: '파일 열기' }).getAttribute('href')).toBe(`/files/view?id=${ASSET_ID}`);
    screen.getByText(/REVIEWER 이상만/);
    noButtons('장면에 연결하기');
  });

  it('기록 없이 파일의 값만 확인됨이면 사람이 확인한 기록이 없다고 알린다', async () => {
    await open(state(null, { rightsStatus: 'CLEARED' }));
    screen.getByText('권리 기록 없음');
    screen.getByText(/사람이 확인한 기록이 없습니다/);
  });

  it.each<[string, Partial<Asset>, RegExp, string | null]>([
    ['음성', { kind: 'AUDIO', mediaType: 'audio/wav' }, /음악이나 효과음으로 등록한 뒤/, `/channels/sounds?id=${CHANNEL_ID}`],
    ['앱이 만든 영상', { sourceMode: 'LOCAL' }, /직접 가져온 영상을 연결하세요/, `/channels/contents?id=${CHANNEL_ID}`],
    ['모의 영상', { sourceMode: 'MOCK' }, /직접 가져온 영상을 연결하세요/, `/channels/contents?id=${CHANNEL_ID}`],
    ['이미지', { kind: 'IMAGE', mediaType: 'image/png' }, /이 파일의 종류는 이미지입니다/, null],
    ['확정 전 영상', { status: 'PENDING', readyAt: null }, /아직 확정하지 않은 영상입니다/, null],
    ['기한이 지난 영상', { status: 'EXPIRED', readyAt: null }, /가져오기 기한이 지났습니다/, '/files'],
  ])('%s에는 폼 대신 이유를 보이고 권리를 묻지 않는다', async (_, values, text, href) => {
    const api = stubApi(base(values));
    renderApp(<AssetRightsView />);
    await screen.findByText(text);
    if (href) expect(screen.getAllByRole('link').map((link) => link.getAttribute('href'))).toContain(href);
    expect(screen.queryByRole('heading', { name: '권리 기록하기' })).toBeNull();
    expect(api.callsTo(RIGHTS)).toHaveLength(0);
  });

  it('이 경로가 없는 이전 서버면 이유를 알리고 폼을 열지 않는다', async () => {
    stubApi({ ...base(), [RIGHTS]: () => reply(404, { status: 404, error: 'Not Found' }) });
    renderApp(<AssetRightsView />);
    await screen.findByText(/아직 이용 권리 기록을 제공하지 않거나 파일이 지워졌습니다/);
    screen.getByText('첫 장면');
    expect(screen.queryByRole('radio')).toBeNull();
    noButtons('다시 시도');
  });

  it('다른 오류면 다시 시도할 수 있다', async () => {
    const api = stubApi({ ...base(), [RIGHTS]: () => failure(500, 'INTERNAL_ERROR') });
    const { user } = renderApp(<AssetRightsView />);
    const again = await screen.findByRole('button', { name: '다시 시도' }, RETRIED);
    api.routes[RIGHTS] = () => reply(200, state(null));
    await user.click(again);
    await screen.findByText('권리 기록 없음');
  });

  it('읽어 둔 기록이 있으면 다시 읽다 404 를 받아도 입력을 남기고 다시 시도하게 한다', async () => {
    const { api, client, pick, press, serve } = await open();
    await pick('사용 가능');
    type('만든 도구', '적던 것');
    for (const route of [ASSET, RIGHTS]) api.routes[route] = () => failure(404, 'RESOURCE_NOT_FOUND');
    await act(() => client.invalidateQueries());
    expect((await screen.findByRole('alert')).textContent).toContain('앞서 읽은 내용을 보이고 있습니다');
    expect(screen.queryByText(/제공하지 않거나/)).toBeNull();
    expect(input('만든 도구').value).toBe('적던 것');
    serve(state(rightsRecord()));
    await press('다시 시도');
    await waitFor(() => expect(screen.queryByRole('alert')).toBeNull());
    expect(input('만든 도구').value).toBe('적던 것');
  });

  it('주소가 틀리면 요청하지 않는다', async () => {
    search = 'id=../channels';
    const api = stubApi(base());
    renderApp(<AssetRightsView />);
    await screen.findByText(/파일을 찾을 수 없습니다/);
    expect(api.callsTo(ASSET)).toHaveLength(0);
  });
});

describe('기록', () => {
  it('처음이면 lastRightsId 를 null 로 보내고, 직접 확인을 켜기 전에는 보내지 않는다', async () => {
    const images = [asset({ assetId: EVIDENCE_ID, sourceNote: '약관 화면' }), asset({ assetId: 'app', sourceMode: 'OFFICIAL_API', sourceNote: '앱 이미지' })];
    const { api, user, pick, press, sent } = await open(state(null), {
      [`${ASSETS}?kind=IMAGE`]: () => reply(200, { items: images, nextCursor: null }),
    });
    await pick('사용 가능');
    type('만든 도구', ' 영상 도구 ');
    type('이용 조건의 이름', '유료 요금제 약관');
    type('이용 조건을 본 곳', 'https://tool.example/terms');
    type('쓸 수 있는 마지막 날', '2999-01-31');
    type('메모', '확인함');
    await press('이 채널에 가져온 이미지 불러오기');
    await user.click(await screen.findByRole('radio', { name: /약관 화면/ }));
    expect(screen.queryByRole('radio', { name: /앱 이미지/ })).toBeNull();
    await press('내용 확인');

    // 처음 기록에는 끝날 승인이 없다
    expect(shown(/최종 영상 승인/)).toBe(false);
    expect(statement().checked).toBe(false);
    showEvidence();
    await press('기록');
    expect(sent()).toEqual([]);
    await user.click(statement());

    const body = { ...CLEARED, expiresAt: expiryOf('2999-01-31'), note: '확인함', lastRightsId: null };
    api.routes[RECORD] = () => reply(201, recordedAs(body));
    await press('기록');
    await screen.findByText(DONE);
    expect(sent().map((request) => request.body)).toEqual([body]);
    expect(api.callsTo(RECORD)[0].init.headers).toMatchObject({ 'X-CSRF-Token': 'csrf-1' });
    expect(document.activeElement).toBe(screen.getByRole('heading', { name: '마지막 권리 기록' }));
    expect(screen.getByRole('link', { name: '이 채널의 다른 영상 찾기' }).getAttribute('href')).toBe(
      `/channels/files?id=${CHANNEL_ID}&kind=VIDEO&rights=REVIEW_REQUIRED`,
    );
    screen.getByText(/기한을 적어 확인한 영상도 그 목록에는/);
  });

  it('증빙 이미지가 보이기 전에는 직접 확인을 켜도 보내지 않는다', async () => {
    const { api, user, pick, press, sent } = await open();
    await pick('사용 가능');
    await pick('마지막 기록의 증빙 이미지');
    await press('내용 확인');
    await user.click(statement());
    await press('기록');
    expect(api.callsTo(RIGHTS)).toHaveLength(1);
    expect(sent()).toEqual([]);
    screen.getByText(/증빙 이미지가 보인 뒤에/);
  });

  it('다시 확인하면 앞의 승인이 끝난다고 알리고, 고쳤다 오면 직접 확인을 다시 켜게 한다', async () => {
    const { api, press, sent, agree, confirmCleared, serve } = await open();
    await confirmCleared();
    expect(shown(/최종 영상 승인이 모두 끝나고 살아나지 않습니다/)).toBe(true);
    expect(statement().checked).toBe(true);
    await press('고치기');
    await press('내용 확인');
    expect(statement().checked).toBe(false);
    await press('고치기');
    await agree();
    api.routes[RECORD] = () => reply(201, recordedAs(CLEARED));
    await press('기록');
    await screen.findByText(DONE);
    expect(sent().map(({ body }) => body)).toEqual([CLEARED]);

    // 이어서 기록하면 방금 남긴 기록을 본 것이고, 새 키를 쓴다
    serve(recordedAs(CLEARED));
    await confirmCleared();
    await press('기록');
    await waitFor(() => expect(sent()).toHaveLength(2));
    expect(sent()[1].body.lastRightsId).toBe(SECOND);
    expect(sent()[1].key).not.toBe(sent()[0].key);
  });

  it('서버가 짚은 이유를 그 칸에 붙인다', async () => {
    const { api, press, confirmCleared } = await open();
    api.routes[RECORD] = () =>
      failure(422, 'UNPROCESSABLE_REQUEST', [
        { path: '/toolName', reason: '도구 이유' },
        { path: '/expiresAt', reason: '지금보다 뒤여야 합니다' },
      ]);
    await confirmCleared();
    await press('기록');
    await screen.findByRole('alert');
    for (const label of ['만든 도구', '쓸 수 있는 마지막 날']) expect(input(label).getAttribute('aria-invalid')).toBe('true');
    expect(input('이용 조건의 이름').getAttribute('aria-invalid')).toBe('false');
  });

  it('409 APPROVAL_STALE 이면 새 기록을 보이고, 입력을 남긴 채 다시 확인받아 새 기록의 ID 로 보낸다', async () => {
    const { api, press, sent, agree, confirmCleared, serve } = await open();
    await confirmCleared();
    api.routes[RECORD] = () => {
      serve(state(withdrawn({ note: '계약 해지', confirmedBy: 'user-2' })));
      return failure(409, 'APPROVAL_STALE');
    };
    await press('기록');
    const alert = await screen.findByRole('alert');
    expect(alert.textContent).toContain('새 권리 기록이 남아 기록되지 않았습니다');
    within(alert).getByText('계약 해지');
    screen.getByText('사용 불가로 기록됨');
    expect(input('만든 도구').value).toBe('영상 도구');
    // 앞 기록의 증빙을 골랐어도 남는다
    expect(screen.getByRole<HTMLInputElement>('radio', { name: '앞서 고른 증빙 이미지' }).checked).toBe(true);

    await press('내용 확인');
    expect(statement().checked).toBe(false);
    await press('고치기');
    await agree();
    api.routes[RECORD] = () => reply(201, recordedAs(CLEARED, { rightsId: OTHER_ID, confirmedAt: '2026-11-02T00:00:00Z' }));
    await press('기록');
    await screen.findByText(DONE);
    expect(sent().map(({ body }) => body.lastRightsId)).toEqual([FIRST, SECOND]);
  });

  it('보내기 전에 다시 읽어 다른 기록이 있거나 읽지 못하면 사용 가능은 보내지 않는다', async () => {
    const { api, press, sent, agree, confirmCleared, serve } = await open();
    await confirmCleared();
    serve(state(withdrawn()));
    await press('기록');
    await screen.findByText(/새 권리 기록이 남아 보내지 않았습니다/);
    api.routes[RIGHTS] = networkError;
    await agree();
    await press('기록');
    await screen.findByText(/다시 읽지 못해 보내지 않았습니다/);
    expect(sent()).toEqual([]);
  });
});

describe('거두기', () => {
  it('승인이 끝난다고 누르기 전에 알리고 메모만 보낸다', async () => {
    const { api, press, sent, confirmWithdraw } = await open();
    await confirmWithdraw();
    expect(shown(/최종 영상 승인이 모두 끝나고.*뒤에 다시 확인해도 앞의 승인은 살아나지 않습니다/)).toBe(true);
    expect(screen.queryByRole('checkbox')).toBeNull();
    api.routes[RECORD] = () => reply(201, state(withdrawn()));
    await press('기록');
    await screen.findByText(DONE);
    screen.getByText('사용 불가로 기록됨');
    expect(sent().map(({ body }) => body)).toEqual([{ decision: 'NOT_PUBLISHABLE' }]);
  });

  it.each([
    ['다시 읽지 못해도', networkError],
    ['그 사이 다른 기록이 생겨도', () => reply(200, state(byOther('2026-10-20T00:00:00Z')))],
  ])('%s 막지 않고 보낸다', async (_, answer) => {
    const { api, press, sent, confirmWithdraw } = await open();
    await confirmWithdraw();
    api.routes[RIGHTS] = answer;
    api.routes[RECORD] = () => reply(201, state(withdrawn()));
    await press('기록');
    await screen.findByText(DONE);
    expect(sent()).toHaveLength(1);
  });

  it('그 사이 생긴 기록을 넘어 보낸 뒤 응답을 잃으면, 그 기록과 견주어 기록되지 않은 것을 안다', async () => {
    const { api, press, sent, confirmWithdraw, serve } = await open();
    await confirmWithdraw();
    serve(state(byOther('2026-10-20T00:00:00Z')));
    await press('기록');
    await screen.findByText(/아직 기록되지 않았습니다/);
    api.routes[RECORD] = () => reply(201, state(withdrawn()));
    await press('기록');
    await screen.findByText(DONE);
    expect(sent()[1]).toEqual(sent()[0]);
  });

  it('다시 읽지 못한 채 같은 키의 옛 응답을 받으면, 마지막 기록을 읽기 전에는 거뒀다고 하지 않는다', async () => {
    const { api, press, confirmWithdraw, serve } = await open();
    await confirmWithdraw();
    await press('기록');
    await screen.findByText(/아직 기록되지 않았습니다/);
    api.routes[RIGHTS] = networkError;
    api.routes[RECORD] = () => reply(201, state(withdrawn()));
    await press('기록');
    await screen.findByText(/기록됐는지 알 수 없습니다/);
    expect(screen.queryByText(DONE)).toBeNull();
    serve(state(byOther('2026-11-02T00:00:00Z')));
    await press('다시 확인');
    await screen.findByText(/앞서 보낸 내용이 기록됐는지는 알 수 없습니다/);
    screen.getByText('사용 가능으로 기록됨');
  });
});

describe('거두기의 응답도 다시 읽기도 잃었을 때', () => {
  const RESEND = '같은 내용으로 다시 보내기';

  async function lost() {
    const app = await open();
    await app.pick(WITHDRAW);
    type('메모', '계약 해지');
    await app.press('내용 확인');
    app.api.routes[RECORD] = () => {
      app.api.routes[RIGHTS] = networkError;
      return networkError();
    };
    await app.press('기록');
    await screen.findByText(/다시 보내도 한 번만 기록됩니다/);
    noButtons('기록', '고치기');
    screen.getByRole('button', { name: '다시 확인' });
    return app;
  }
  const ours = () => state(withdrawn({ note: '계약 해지' }));

  it.each([
    ['그 자리에서', false],
    ['떠났다 돌아와서', true],
  ])('%s 같은 키와 같은 본문으로 다시 보낼 수 있고, 마지막 기록을 읽은 뒤에 기록했다고 한다', async (_, away) => {
    const { api, press, sent, serve } = await lost();
    if (away) {
      await press('화면 전환');
      serve(state(rightsRecord()));
      await press('화면 전환');
      await screen.findByText(/다시 보내도 한 번만 기록됩니다/);
      api.routes[RIGHTS] = networkError;
    }
    // 앞 요청이 이미 기록됐는지 모른 채 답을 받았다
    api.routes[RECORD] = () => reply(201, ours());
    await press(RESEND);
    await waitFor(() => expect(sent()).toHaveLength(2));
    await screen.findByRole('button', { name: RESEND });
    expect(screen.queryByText(DONE)).toBeNull();
    expect(sent()[1]).toEqual(sent()[0]);
    expect(sent()[1].body).toEqual({ decision: 'NOT_PUBLISHABLE', note: '계약 해지' });
    serve(ours());
    await press('다시 확인');
    await screen.findByText(DONE);
    expect(sent()).toHaveLength(2);
  });

  it('다시 보내기 전에 읽어 보니 기록돼 있으면 보내지 않는다', async () => {
    const { press, sent, serve } = await lost();
    serve(ours());
    await press(RESEND);
    await screen.findByText(DONE);
    expect(sent()).toHaveLength(1);
  });

  it('옛 응답이 재생됐는데 그 뒤 다른 사람의 사용 가능이 있으면 거뒀다고 하지 않고, 다음에는 새 키로 보낸다', async () => {
    const { api, press, sent, serve } = await lost();
    serve(state(byOther('2026-11-02T00:00:00Z')));
    api.routes[RECORD] = () => reply(201, ours());
    await press(RESEND);
    await screen.findByText(/그 뒤에 다른 기록이 남았습니다. 이번에는 새로 기록되지 않았습니다/);
    expect(screen.queryByText(DONE)).toBeNull();
    screen.getByText('사용 가능으로 기록됨');
    api.routes[RECORD] = () => reply(201, state(withdrawn({ confirmedAt: '2026-11-03T00:00:00Z' })));
    await press('내용 확인');
    await press('기록');
    await screen.findByText(DONE);
    const keys = sent().map(({ key }) => key);
    expect(keys[1]).toBe(keys[0]);
    expect(keys[2]).not.toBe(keys[0]);
  });

  it('앞에서 본 기록과 견주어, 읽지 못한 채 다시 보냈어도 기록되지 않은 것을 안다', async () => {
    const { api, press, confirmWithdraw, serve } = await open();
    await confirmWithdraw();
    serve(state(byOther('2026-10-20T00:00:00Z')));
    api.routes[RECORD] = () => {
      api.routes[RIGHTS] = networkError;
      return networkError();
    };
    await press('기록');
    await screen.findByRole('button', { name: RESEND });
    await press(RESEND);
    await screen.findByRole('button', { name: RESEND });
    serve(state(byOther('2026-10-20T00:00:00Z')));
    await press('다시 확인');
    await screen.findByText(/아직 기록되지 않았습니다/);
  });

  it('사용 가능은 확인만 할 수 있다', async () => {
    const { api, press, confirmCleared } = await open();
    await confirmCleared();
    api.routes[RECORD] = () => {
      api.routes[RIGHTS] = networkError;
      return networkError();
    };
    await press('기록');
    await screen.findByText(/다시 보내지 말고 확인하세요/);
    noButtons(RESEND);
  });
});

describe('응답을 잃었을 때', () => {
  it('사용 가능의 응답을 잃은 뒤 거두기로 바꿔 보내면, 앞의 것이 기록됐다고 알리고 새 키로 거두게 한다', async () => {
    const { api, press, confirmCleared, confirmWithdraw, sent, serve } = await open();
    await confirmCleared();
    await press('기록');
    await screen.findByText(/아직 기록되지 않았습니다/);
    await press('고치기');
    await confirmWithdraw();
    api.routes[RECORD] = () => {
      serve(recordedAs(CLEARED));
      return failure(409, 'IDEMPOTENCY_CONFLICT');
    };
    await press('기록');
    await screen.findByText(/고친 내용은 기록되지 않았습니다/);
    screen.getByText('사용 가능으로 기록됨');
    api.routes[RECORD] = () => reply(201, state(withdrawn({ rightsId: OTHER_ID, confirmedAt: '2026-11-02T00:00:00Z' })));
    await press('내용 확인');
    await press('기록');
    await screen.findByText(DONE);
    screen.getByText('사용 불가로 기록됨');
    const requests = sent();
    expect(requests.map(({ body }) => body.decision)).toEqual(['CLEARED', 'NOT_PUBLISHABLE', 'NOT_PUBLISHABLE']);
    expect(requests[1].key).toBe(requests[0].key);
    expect(requests[2].key).not.toBe(requests[0].key);
  });

  it('기록돼 있으면 다시 보내지 않는다', async () => {
    const { press, confirmCleared, sent, loseAfter } = await open();
    loseAfter(recordedAs(CLEARED));
    await confirmCleared();
    await press('기록');
    await screen.findByText(DONE);
    expect(sent()).toHaveLength(1);
  });

  it('도구만 다른 내 기록은 보낸 것이 아니다', async () => {
    const { press, confirmCleared, loseAfter } = await open();
    loseAfter(recordedAs({ ...CLEARED, toolName: '다른 도구' }));
    await confirmCleared();
    await press('기록');
    await screen.findByText(/기록됐는지는 알 수 없습니다/);
  });

  it('기록되지 않았으면 사람이 같은 내용을 같은 키로 다시 보낸다', async () => {
    const { api, press, confirmCleared, sent } = await open();
    await confirmCleared();
    await press('기록');
    await screen.findByText(/아직 기록되지 않았습니다/);
    api.routes[RECORD] = () => reply(201, recordedAs(CLEARED));
    await press('기록');
    await screen.findByText(DONE);
    expect(sent()).toHaveLength(2);
    expect(sent()[1]).toEqual(sent()[0]);
  });

  it('다시 읽지도 못하면 확인만 할 수 있고, 화면을 떠났다 와도 확인부터 한다', async () => {
    const { api, press, confirmCleared, sent, serve } = await open();
    api.routes[RECORD] = () => {
      api.routes[RIGHTS] = networkError;
      return networkError();
    };
    await confirmCleared();
    await press('기록');
    await screen.findByText(/기록됐는지 알 수 없습니다/);
    noButtons('기록', '고치기', '내용 확인');
    await press('화면 전환');
    serve(state(rightsRecord()));
    await press('화면 전환');
    await screen.findByText(/결과를 확인하지 못했습니다/);
    serve(recordedAs(CLEARED));
    await press('다시 확인');
    await screen.findByText(DONE);
    expect(sent()).toHaveLength(1);
  });
});

describe('403 을 받으면', () => {
  // 목록을 읽은 뒤에 역할이 바뀌었을 수 있다
  it.each<[string, Channel['myRole']]>([
    ['역할을 모를 때', undefined],
    ['목록에는 REVIEWER 일 때', 'REVIEWER'],
  ])('%s 폼을 닫고, 화면을 옮겨도 닫혀 있으며, 다시 열면 입력이 남아 있다', async (_, myRole) => {
    const { api, press, agree, confirmCleared } = await open(undefined, { [CHANNELS]: channels(myRole) });
    api.routes[RECORD] = () => failure(403, 'CHANNEL_ACCESS_DENIED');
    await confirmCleared();
    await press('기록');
    await screen.findByText(/채널 관리자에게 권한을 요청하세요/);
    expect(screen.getByRole('alert').textContent).toContain('기록되지 않았습니다');
    noButtons('기록', '내용 확인');
    expect(screen.queryByRole('radio')).toBeNull();

    const reads = api.callsTo(CHANNELS).length;
    await press(REOPEN);
    await waitFor(() => expect(api.callsTo(CHANNELS)).toHaveLength(reads + 1));
    expect(input('만든 도구').value).toBe('영상 도구');
    expect(screen.queryByRole('alert')).toBeNull();

    await agree();
    await press('기록');
    await screen.findByRole('button', { name: REOPEN });
    await press('화면 전환');
    await press('화면 전환');
    await screen.findByRole('button', { name: REOPEN });
    noButtons('내용 확인');
    screen.getByText('사용 가능으로 기록됨');
  });

  it('결과를 모르는 앞 요청이 있으면 닫기 전에 그것부터 확인하게 한다', async () => {
    const { api, press, confirmCleared, serve } = await open();
    await confirmCleared();
    await press('기록');
    await screen.findByText(/아직 기록되지 않았습니다/);
    api.routes[RECORD] = () => failure(403, 'CHANNEL_ACCESS_DENIED');
    await press('기록');
    await screen.findByText(/앞서 보낸 권리 기록의 결과를 확인하지 못했습니다/);
    screen.getByText(/채널 관리자에게/);
    noButtons(REOPEN, '기록', '고치기');
    serve(recordedAs(CLEARED));
    await press('다시 확인');
    await screen.findByText(DONE);
    screen.getByRole('button', { name: REOPEN });
  });

  it('고친 증빙이 아니라 확인할 앞 요청의 증빙을 보인다', async () => {
    const { api, user, press, confirmCleared } = await open(undefined, {
      [`${ASSETS}?kind=IMAGE`]: () => reply(200, { items: [asset({ assetId: OTHER_ID, sourceNote: '새 약관' })], nextCursor: null }),
    });
    await confirmCleared();
    await press('기록');
    await screen.findByText(/아직 기록되지 않았습니다/);
    await press('고치기');
    await press('이 채널에 가져온 이미지 불러오기');
    await user.click(await screen.findByRole('radio', { name: /새 약관/ }));
    await press('내용 확인');
    const evidence = () => screen.getAllByText('증빙').map((name) => name.nextElementSibling?.textContent).at(-1);
    expect(evidence()).toMatch(/새 약관/);
    showEvidence();
    await user.click(statement());
    api.routes[RECORD] = () => failure(403, 'CHANNEL_ACCESS_DENIED');
    await press('기록');
    await screen.findByText(/앞서 보낸 권리 기록의 결과를 확인하지 못했습니다/);
    expect(evidence()).toBe('마지막 기록의 증빙 이미지');
    expect(screen.getByAltText('고른 증빙 이미지').getAttribute('src')).toContain(EVIDENCE_ID);
  });

  it('확인해 보니 기록되지 않았으면 다시 누르라고 하지 않고 닫는다', async () => {
    const { api, press, confirmCleared } = await open();
    await confirmCleared();
    await press('기록');
    await screen.findByText(/아직 기록되지 않았습니다/);
    api.routes[RECORD] = () => failure(403, 'CHANNEL_ACCESS_DENIED');
    await press('기록');
    await press('다시 확인');
    await screen.findByRole('button', { name: REOPEN });
    expect(screen.queryByText(/그대로 다시 누르면/)).toBeNull();
    noButtons('기록');
  });
});

describe('내 역할', () => {
  const LOW = ['VIEWER', 'EDITOR'] as const;

  it.each(LOW)('%s 면 처음부터 폼을 감추고, 지금 기록과 권한을 받는 길을 보인다', async (myRole) => {
    const { api } = await open(undefined, { [CHANNELS]: channels(myRole) });
    await screen.findByText(/REVIEWER 이상만 기록할 수 있습니다. 채널 관리자에게/);
    noButtons('내용 확인');
    expect(screen.queryByRole('radio')).toBeNull();
    screen.getByText('사용 가능으로 기록됨');
    screen.getByText('영상 도구');
    expect(api.callsTo(RECORD)).toHaveLength(0);
  });

  it.each<[string, Routes[string]]>([
    ['REVIEWER', channels('REVIEWER')],
    ['OWNER', channels('OWNER')],
    ['값 없음', channels()],
    ['목록을 읽는 중', () => new Promise(() => {})],
    ['목록을 읽지 못함', () => failure(403, 'MFA_REQUIRED')],
  ])('%s 이면 폼을 보인다', async (_, answer) => {
    const { api } = await open(undefined, { [CHANNELS]: answer });
    await waitFor(() => expect(api.callsTo(CHANNELS)).toHaveLength(1));
    screen.getByRole('button', { name: '내용 확인' });
    noButtons(REOPEN);
  });

  it.each([
    ['폼 안에 있으면 제목으로 옮긴다', true],
    ['폼 밖에 있으면 그대로 둔다', false],
  ])('역할이 늦게 와 폼이 닫힐 때 초점이 %s', async (_, inside) => {
    let answer: (response: Response) => void = () => {};
    const { pick } = await open(undefined, { [CHANNELS]: () => new Promise((resolve) => (answer = resolve)) });
    // 늘 있던 자리에 글이 들어가야 읽힌다
    const status = screen.getAllByRole('status').find((found) => found.closest('section') && found.textContent === '')!;
    await pick('사용 가능');
    const outside = screen.getByRole('link', { name: '파일 열기' });
    act(() => (inside ? input('만든 도구') : outside).focus());
    await act(async () => answer(await channels('VIEWER')()));
    await waitFor(() => expect(status.textContent).toContain('REVIEWER 이상만 기록할 수 있습니다'));
    expect(document.activeElement).toBe(inside ? screen.getByRole('heading', { name: '권리 기록하기' }) : outside);
  });

  it('다시 열기를 누르면 목록을 다시 읽어, 권한을 받았을 때만 연다', async () => {
    const { api, press } = await open(undefined, { [CHANNELS]: channels('EDITOR') });
    await screen.findByRole('button', { name: REOPEN });
    await press(REOPEN);
    await screen.findByText('다시 확인했지만 아직 권한이 없습니다');
    noButtons('내용 확인');
    api.routes[CHANNELS] = channels('REVIEWER');
    await press(REOPEN);
    await screen.findByRole('button', { name: '내용 확인' });
  });

  it('다시 읽다 실패하면 앞의 역할로 막지 않고 서버의 답을 따른다', async () => {
    const { api, press } = await open(undefined, { [CHANNELS]: channels('VIEWER') });
    await screen.findByRole('button', { name: REOPEN });
    api.routes[CHANNELS] = () => failure(404, 'RESOURCE_NOT_FOUND');
    await press(REOPEN);
    await screen.findByRole('button', { name: '내용 확인' });
  });

  it('결과를 모르는 요청이 남아 있으면 역할과 상관없이 그것부터 확인하게 한다', async () => {
    const { api, client, press, confirmCleared, sent, serve } = await open(undefined, { [CHANNELS]: channels('REVIEWER') });
    api.routes[RECORD] = () => {
      api.routes[RIGHTS] = networkError;
      return networkError();
    };
    await confirmCleared();
    await press('기록');
    await screen.findByText(/기록됐는지 알 수 없습니다/);
    api.routes[CHANNELS] = channels('VIEWER');
    await client.invalidateQueries({ queryKey: ['channels'] });
    await screen.findByText(/채널 관리자에게/);
    serve(recordedAs(CLEARED));
    await press('다시 확인');
    await screen.findByText(DONE);
    noButtons('내용 확인');
    expect(sent()).toHaveLength(1);
  });
});

describe('다른 영상의 기록 불러오기', () => {
  const OTHER = `GET /api/v1/assets/${OTHER_ID}`;
  const LIST = `${ASSETS}?kind=VIDEO`;
  const FILL = '고른 영상의 기록으로 채우기';
  const OPEN = '다른 영상의 기록 불러오기';

  async function copy(other: AssetRightsRecord | null) {
    const app = await open(state(null), {
      [LIST]: () =>
        reply(200, { items: [video(), video({ assetId: 'app', sourceMode: 'LOCAL', sourceNote: '앱 영상' })], nextCursor: 'next' }),
      [`${LIST}&cursor=next`]: () =>
        reply(200, { items: [video({ assetId: OTHER_ID, sourceNote: '둘째 장면' })], nextCursor: null }),
      [`${OTHER}/rights`]: () => reply(200, state(other, { assetId: OTHER_ID })),
    });
    await app.pick('사용 가능');
    type('만든 도구', '적던 것');
    await app.press(OPEN);
    screen.getByText(/이미 적은 칸은 불러온 내용으로 바뀝니다/);
    await app.user.click(await screen.findByRole('button', { name: '영상 더 보기' }));
    await app.user.click(await screen.findByRole('radio', { name: /둘째 장면/ }));
    // 지금 영상과 앱이 만든 영상은 고를 수 없다
    expect(screen.queryByRole('radio', { name: /첫 장면|앱 영상/ })).toBeNull();
    await app.press(FILL);
    return app;
  }

  it('칸과 증빙만 채우고, 직접 확인은 사람이 켜게 한다', async () => {
    const { api, press, sent } = await copy(
      rightsRecord({ rightsId: OTHER_ID, attributionText: '도구 표시', note: '그 영상의 메모', expiresAt: expiryOf('2999-01-31') }),
    );
    await screen.findByText(/칸을 채웠습니다/);
    expect(input('만든 도구').value).toBe('영상 도구');
    expect(input('설명란 표시 문구').value).toBe('도구 표시');
    expect(input('쓸 수 있는 마지막 날').value).toBe('2999-01-31');
    expect(input('메모').value).toBe('');
    expect(screen.getByRole<HTMLInputElement>('radio', { name: '불러온 기록의 증빙 이미지' }).checked).toBe(true);
    await press('내용 확인');
    expect(statement().checked).toBe(false);
    showEvidence();
    await press('기록');
    expect(sent()).toEqual([]);
    fireEvent.click(statement());
    const body = { ...CLEARED, attributionText: '도구 표시', expiresAt: expiryOf('2999-01-31'), lastRightsId: null };
    api.routes[RECORD] = () => reply(201, recordedAs(body));
    await press('기록');
    await screen.findByText(DONE);
    expect(sent().map((request) => request.body)).toEqual([body]);
  });

  it('기한이 지난 기록이면 마지막 날을 비우고 다시 적으라고 알린다', async () => {
    await copy(rightsRecord({ expiresAt: '2026-01-01T00:00:00Z', expired: true }));
    await screen.findByText(/기한이 지났거나 오늘 끝나 마지막 날을 비웠습니다/);
    expect(input('쓸 수 있는 마지막 날').value).toBe('');
    expect(input('만든 도구').value).toBe('영상 도구');
  });

  it.each([
    ['기록이 없는', null, /권리 기록이 없어 채울 것이 없습니다/],
    ['거둔', withdrawn(), /사용 불가로 기록한 영상이라 채울 것이 없습니다/],
  ])('%s 영상이면 채울 것이 없다고 알리고 적던 것을 남긴다', async (_, other, text) => {
    await copy(other);
    await screen.findByText(text);
    expect(input('만든 도구').value).toBe('적던 것');
  });

  it('방금 사용 가능으로 기록한 영상을 먼저 골라 두지만 판정은 고르지 않는다', async () => {
    const { api, press, pick, confirmCleared, serve } = await open(undefined, {
      [LIST]: () => reply(200, { items: [], nextCursor: null }),
      [OTHER]: () => reply(200, video({ assetId: OTHER_ID, sourceNote: '둘째 장면' })),
      [`${OTHER}/content`]: () => new Response('x', { status: 206 }),
      [`${OTHER}/rights`]: () => reply(200, state(null, { assetId: OTHER_ID })),
    });
    api.routes[RECORD] = () => {
      serve(recordedAs(CLEARED));
      return reply(201, recordedAs(CLEARED));
    };
    await confirmCleared();
    await press('기록');
    await screen.findByText(DONE);
    await press('화면 전환');
    search = `id=${OTHER_ID}`;
    await press('화면 전환');
    await screen.findByText('권리 기록 없음');
    expect(screen.getByRole<HTMLInputElement>('radio', { name: '사용 가능' }).checked).toBe(false);
    await pick('사용 가능');
    await press(OPEN);
    expect(screen.getByRole<HTMLInputElement>('radio', { name: /첫 장면/ }).checked).toBe(true);
    await press(FILL);
    await screen.findByText(/칸을 채웠습니다/);
    expect(input('만든 도구').value).toBe('영상 도구');
  });

  it('확인 단계로 간 뒤에 온 응답은 확인한 내용도 입력도 바꾸지 않는다', async () => {
    let answer: (response: Response) => void = () => {};
    const { press, pick } = await open(undefined, {
      [LIST]: () => reply(200, { items: [video({ assetId: OTHER_ID, sourceNote: '둘째 장면' })], nextCursor: null }),
      [`${OTHER}/rights`]: () => new Promise((resolve) => (answer = resolve)),
    });
    await pick('사용 가능');
    await pick('마지막 기록의 증빙 이미지');
    await press(OPEN);
    fireEvent.click(await screen.findByRole('radio', { name: /둘째 장면/ }));
    await press(FILL);
    await press('내용 확인');
    await act(async () => answer(reply(200, state(rightsRecord({ toolName: '늦은 도구' }), { assetId: OTHER_ID }))));
    await press('고치기');
    expect(input('만든 도구').value).toBe('영상 도구');
    expect(screen.queryByText(/칸을 채웠습니다/)).toBeNull();
  });

  it('거뒀던 영상을 다시 사용 가능으로 기록했으면 앞의 판정을 붙이지 않는다', async () => {
    const { api, press, pick, agree, serve } = await open(state(withdrawn()), {
      [ASSET]: () => reply(200, video({ rightsStatus: 'NOT_PUBLISHABLE' })),
      [`${ASSETS}?kind=IMAGE`]: () => reply(200, { items: [asset({ assetId: EVIDENCE_ID, sourceNote: '약관 화면' })], nextCursor: null }),
      [LIST]: () => reply(200, { items: [], nextCursor: null }),
      [OTHER]: () => reply(200, video({ assetId: OTHER_ID, sourceNote: '둘째 장면' })),
      [`${OTHER}/content`]: () => new Response('x', { status: 206 }),
      [`${OTHER}/rights`]: () => reply(200, state(null, { assetId: OTHER_ID })),
    });
    await pick('사용 가능');
    for (const label of ['만든 도구', '이용 조건의 이름', '이용 조건을 본 곳']) type(label, '값');
    await press('이 채널에 가져온 이미지 불러오기');
    fireEvent.click(await screen.findByRole('radio', { name: /약관 화면/ }));
    await agree();
    const saved = recordedAs(CLEARED, { rightsId: FIRST, confirmedAt: '2026-11-02T00:00:00Z' });
    api.routes[RECORD] = () => {
      serve(saved);
      return reply(201, saved);
    };
    await press('기록');
    await screen.findByText(DONE);
    await press('화면 전환');
    search = `id=${OTHER_ID}`;
    await press('화면 전환');
    await screen.findByText('권리 기록 없음');
    await pick('사용 가능');
    await press(OPEN);
    const recent = screen.getByRole('radio', { name: /첫 장면/ });
    expect(recent.closest('label')!.textContent).not.toContain('공개할 수 없음');
  });

  it('만료 시각이 하루의 중간이면 앞의 기한보다 길어지지 않게 전날로 줄인다', () => {
    const now = new Date(2026, 5, 1, 12).getTime();
    const lastDay = (expiry: Date) => copyOf(rightsRecord({ expiresAt: expiry.toISOString() }), now).lastDay;
    expect(lastDay(new Date(2026, 6, 10, 15))).toBe('2026-07-09');
    expect(lastDay(new Date(2026, 6, 10))).toBe('2026-07-09');
    expect(lastDay(new Date(2026, 5, 1, 15))).toBe('');
    expect(copyOf(rightsRecord(), now).lastDay).toBe('');
  });
});

it('다른 사용자로 로그인하면 결과를 모르는 요청, 권한 거절, 방금 기록한 영상이 넘어오지 않는다', async () => {
  const other = `GET /api/v1/assets/${OTHER_ID}`;
  const { api, client, press, pick, confirmCleared, serve } = await open(undefined, {
    [`${ASSETS}?kind=VIDEO`]: () => reply(200, { items: [], nextCursor: null }),
    [other]: () => reply(200, video({ assetId: OTHER_ID, sourceNote: '둘째 장면' })),
    [`${other}/content`]: () => new Response('x', { status: 206 }),
    [`${other}/rights`]: () => reply(200, state(null, { assetId: OTHER_ID })),
  });
  api.routes[RECORD] = () => {
    serve(recordedAs(CLEARED));
    return reply(201, recordedAs(CLEARED));
  };
  await confirmCleared();
  await press('기록');
  await screen.findByText(DONE);
  api.routes[RECORD] = networkError;
  await confirmCleared();
  await press('기록');
  await screen.findByText(/아직 기록되지 않았습니다/);
  api.routes[RECORD] = () => failure(403, 'CHANNEL_ACCESS_DENIED');
  await press('기록');
  await screen.findByText(/앞서 보낸 권리 기록의 결과를 확인하지 못했습니다/);

  const next = session({ userId: 'user-2' });
  api.routes[SESSION] = () => reply(200, next);
  act(() => replaceSession(client, next));
  await screen.findByRole('button', { name: '내용 확인' });
  noButtons('다시 확인', REOPEN);
  expect(screen.queryByText(/결과를 확인하지 못했습니다/)).toBeNull();
  await press('화면 전환');
  search = `id=${OTHER_ID}`;
  await press('화면 전환');
  await screen.findByText('권리 기록 없음');
  await pick('사용 가능');
  await press('다른 영상의 기록 불러오기');
  await screen.findByText('가져온 영상이 없습니다');
  expect(screen.queryByRole('radio', { name: /첫 장면/ })).toBeNull();
});

describe('파일 화면', () => {
  const openFile = (values: Partial<Asset>, routes: Routes = {}) => {
    const api = stubApi({ ...base(values), ...routes });
    renderApp(<AssetView />);
    return api;
  };
  const entry = (name: string) => screen.findByRole('link', { name }, RETRIED);

  it.each<[string, AssetRights, string, string]>([
    ['기록 없음', state(null), '이용 권리 확인 안 됨', '이용 권리 확인하기'],
    ['기한이 있는 확인', state(rightsRecord({ expiresAt: '2999-01-31T15:00:00Z' })), '이용 권리 확인됨', '이용 권리 보기'],
    ['만료', state(rightsRecord({ expiresAt: LATER, expired: true })), '이용 권리 확인 안 됨', '이용 권리 다시 확인하기'],
    ['거둠', state(withdrawn()), '공개할 수 없음', '이용 권리 보기'],
  ])('%s이면 권리 조회의 값과 맞는 이름을 보인다', async (_, rights, label, action) => {
    openFile({}, { [RIGHTS]: () => reply(200, rights) });
    expect((await entry(action)).getAttribute('href')).toBe(`/files/rights?id=${ASSET_ID}`);
    screen.getByText(label);
  });

  it.each<[Channel['myRole'], string]>([
    ['VIEWER', '이용 권리 보기'],
    ['EDITOR', '이용 권리 보기'],
    ['REVIEWER', '이용 권리 확인하기'],
    ['OWNER', '이용 권리 확인하기'],
  ])('%s 에게 확인되지 않은 영상의 링크는 "%s"다', async (myRole, action) => {
    const api = openFile({}, { [RIGHTS]: () => reply(200, state(null)), [CHANNELS]: channels(myRole) });
    await waitFor(() => expect(api.callsTo(CHANNELS)).toHaveLength(1));
    await entry(action);
  });

  it.each([
    ['이전 서버', () => failure(404, 'RESOURCE_NOT_FOUND')],
    ['서버 오류', () => failure(500, 'INTERNAL_ERROR')],
  ])('권리를 읽지 못하면(%s) 파일의 값을 보이고 화면은 그대로다', async (_, answer) => {
    openFile({ rightsStatus: 'CLEARED' }, { [RIGHTS]: answer });
    await entry('이용 권리 확인하기');
    screen.getByText('이용 권리 확인됨');
    screen.getByText('첫 장면');
    screen.getByRole('button', { name: '파일 지우기' });
  });

  it.each<Partial<Asset>>([{ sourceMode: 'LOCAL' }, { status: 'PENDING', readyAt: null }, { kind: 'IMAGE' }])(
    '%j 에는 버튼이 없고 권리를 묻지 않는다',
    async (values) => {
      const api = openFile(values);
      await screen.findByText('첫 장면');
      expect(screen.queryByRole('link', { name: /이용 권리/ })).toBeNull();
      expect(api.callsTo(RIGHTS)).toHaveLength(0);
    },
  );

  it('지울 수 없는 이유로 권리 기록과 증빙을 알리고 링크는 만들지 않는다', async () => {
    openFile({}, {
      [RIGHTS]: () => reply(200, state(rightsRecord())),
      [`DELETE /api/v1/assets/${ASSET_ID}`]: () =>
        failure(409, 'ASSET_STATE_CONFLICT', [
          { path: '/references/ASSET_RIGHTS', reason: FIRST },
          { path: '/references/ASSET_RIGHTS_EVIDENCE', reason: SECOND },
          { path: '/references/ASSET_RIGHTS_EVIDENCE', reason: OTHER_ID },
        ]),
    });
    await entry('이용 권리 보기');
    fireEvent.click(screen.getByRole('button', { name: '파일 지우기' }));
    fireEvent.click(await screen.findByRole('button', { name: '파일 지우기' }));
    const items = within(await screen.findByRole('list', { name: '쓰이는 곳' })).getAllByRole('listitem');
    expect(items.map((item) => item.textContent)).toEqual([
      expect.stringMatching(/^이 영상의 이용 권리 기록 1건.*권리를 거둬도 같습니다/),
      expect.stringMatching(/^가져온 영상의 권리 증빙 2건/),
    ]);
    for (const item of items) expect(within(item).queryByRole('link')).toBeNull();
  });
});
