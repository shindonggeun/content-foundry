import { act, screen, waitFor, within } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import type { Asset } from '@/api/client';
import { ImportForm } from '@/components/import-form';
import { ImportList } from '@/components/import-list';
import { findFormat, rejectionOf } from '@/files/formats';
import { sha256Hex } from '@/files/hash';
import { sessionQuery } from '@/session/session';
import {
  asset,
  ASSET_ID,
  channel,
  failure,
  loginScreen,
  networkError,
  page,
  renderApp,
  reply,
  session,
  stubApi,
  TRACE_ID,
} from './helpers';

const SESSION = 'GET /api/v1/auth/session';
const CREATE = 'POST /api/v1/assets/uploads';
const STATUS = `GET /api/v1/assets/${ASSET_ID}`;
const COMPLETE = `POST /api/v1/assets/${ASSET_ID}/complete`;
const ABC_SHA256 = 'ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad';

/** 서버까지 간 올리기. 테스트가 진행률과 응답을 정한다. */
class FakeUpload {
  static sent: FakeUpload[] = [];
  upload: { onprogress?: (event: { loaded: number }) => void } = {};
  onload?: () => void;
  onerror?: () => void;
  onabort?: () => void;
  status = 0;
  responseText = '';
  aborted = false;
  request = '';
  headers: Record<string, string> = {};
  body: unknown;
  open(method: string, path: string) {
    this.request = `${method} ${path}`;
  }
  setRequestHeader(name: string, value: string) {
    this.headers[name] = value;
  }
  send(body: unknown) {
    this.body = body;
    FakeUpload.sent.push(this);
  }
  abort() {
    this.aborted = true;
    this.onabort?.();
  }
  progress = (loaded: number) => act(() => this.upload.onprogress?.({ loaded }));
  drop = () => act(async () => this.onerror?.());
  respond = (status: number, body?: unknown) =>
    act(async () => {
      this.status = status;
      this.responseText = body === undefined ? '' : JSON.stringify(body);
      this.onload?.();
    });
}

/** 영상과 음성의 metadata 를 읽은 결과. null 이면 읽지 못한다. */
let mediaSeconds: number | null;

beforeEach(() => {
  FakeUpload.sent = [];
  vi.stubGlobal('XMLHttpRequest', FakeUpload);
  mediaSeconds = 1.2341;
  URL.createObjectURL = vi.fn(() => 'blob:test');
  URL.revokeObjectURL = vi.fn();
  vi.spyOn(HTMLMediaElement.prototype, 'duration', 'get').mockImplementation(() => mediaSeconds ?? NaN);
  vi.spyOn(HTMLMediaElement.prototype, 'src', 'set').mockImplementation(function (this: HTMLMediaElement) {
    queueMicrotask(() => this.dispatchEvent(new Event(mediaSeconds === null ? 'error' : 'loadedmetadata')));
  });
});
afterEach(() => {
  vi.restoreAllMocks();
  vi.useRealTimers();
});

const pending = (values: Partial<Asset> = {}) =>
  asset({ status: 'PENDING', uploaded: false, readyAt: null, contentUrl: null, ...values });
const png = (name = 'scene.png', content = 'abc') => new File([content], name);

async function open(routes: Parameters<typeof stubApi>[0] = {}) {
  const api = stubApi({
    [SESSION]: () => reply(200, session()),
    'GET /api/v1/channels': () => page(['history', 'science']),
    [CREATE]: () => reply(201, pending()),
    [COMPLETE]: () => reply(200, asset()),
    ...routes,
  });
  const app = renderApp(
    <>
      <ImportForm />
      <ImportList />
    </>,
  );
  const { user } = app;
  await screen.findByRole('option', { name: 'history' });
  const pick = (...files: File[]) => user.upload(screen.getByLabelText('파일'), files);
  const submit = async () => {
    const button = await screen.findByRole<HTMLButtonElement>('button', { name: /가져오기$/ });
    await waitFor(() => expect(button.disabled).toBe(false));
    await user.click(button);
  };
  const importFiles = async (...files: File[]) => {
    await user.selectOptions(screen.getByLabelText('채널'), 'history');
    await user.type(screen.getByLabelText('출처 메모'), '직접 그림');
    await pick(...files);
    await submit();
  };
  const press = (name: string) => user.click(screen.getByRole('button', { name }));
  const keys = () => api.callsTo(CREATE).map(({ init }) => (init.headers as Record<string, string>)['Idempotency-Key']);
  return { ...app, api, pick, submit, importFiles, press, keys };
}

const uploads = async (count: number) => {
  await waitFor(() => expect(FakeUpload.sent).toHaveLength(count));
  return FakeUpload.sent[count - 1];
};
const DONE = '가져왔습니다';
/** 창을 닫을 때 묻지 않으면 true 다. */
const leave = () => window.dispatchEvent(new Event('beforeunload', { cancelable: true }));

describe('고르기', () => {
  it.each([
    ['a.png', 'IMAGE', 'image/png', 20],
    ['a.JPG', 'IMAGE', 'image/jpeg', 20],
    ['a.b.jpeg', 'IMAGE', 'image/jpeg', 20],
    ['a.webp', 'IMAGE', 'image/webp', 20],
    ['a.mp4', 'VIDEO', 'video/mp4', 512],
    ['a.wav', 'AUDIO', 'audio/wav', 64],
    ['a.mp3', 'AUDIO', 'audio/mpeg', 64],
    ['a.m4a', 'AUDIO', 'audio/mp4', 64],
    ['a.json', 'CAPTION', 'application/json', 1],
    ['a.srt', 'CAPTION', 'application/x-subrip', 1],
    ['a.vtt', 'CAPTION', 'text/vtt', 1],
  ])('%s 은 %s %s 이고 %iMiB 까지다', (name, kind, mediaType, mib) => {
    const sized = (size: number) => ({ name, size, type: 'text/plain' }) as File;
    const format = findFormat(sized(1));
    expect(format).toEqual({ kind, mediaType });
    expect(rejectionOf(sized(mib * 1024 * 1024), format)).toBeNull();
    expect(rejectionOf(sized(mib * 1024 * 1024 + 1), format)).toContain(`${mib}MiB`);
    expect(rejectionOf(sized(0), format)).toBe('빈 파일입니다');
  });

  it.each(['a.mov', 'a.svg', 'png', 'a.', 'a.constructor'])('%s 은 받지 않는다', (name) => {
    expect(findFormat(png(name))).toBeNull();
  });

  it('받지 않는 파일은 이유를 보이고 나머지만 보낸다', async () => {
    const { api, importFiles } = await open();
    await importFiles(png('clip.mov'), png());
    await (await uploads(1)).respond(204);
    await screen.findByText(DONE);
    expect(api.callsTo(CREATE)).toHaveLength(1);
  });

  it('받을 파일이 없으면 보낼 수 없다', async () => {
    const { pick } = await open();
    await pick(png('drawing.svg'), png('empty.png', ''));
    await screen.findByText(/받지 않는 형식입니다/);
    screen.getByText(/빈 파일입니다/);
    expect(screen.getByRole<HTMLButtonElement>('button', { name: '가져오기' }).disabled).toBe(true);
  });

  it('영상의 길이는 ms 로 올려 보내고, 이미지에는 적지 않는다', async () => {
    const { api, importFiles } = await open();
    await importFiles(png('clip.mp4'), png());
    await (await uploads(1)).respond(204);
    await uploads(2);
    const sent = api.callsTo(CREATE).map(({ init }) => JSON.parse(String(init.body)));
    const common = { channelId: 'id-history', sizeBytes: 3, sha256: ABC_SHA256, sourceNote: '직접 그림' };
    expect(sent).toEqual([
      { ...common, kind: 'VIDEO', mediaType: 'video/mp4', durationMs: 1235 },
      { ...common, kind: 'IMAGE', mediaType: 'image/png' },
    ]);
    expect(URL.revokeObjectURL).toHaveBeenCalledWith('blob:test');
  });

  it.each([
    ['읽지 못하면', null],
    ['끝을 모르면', Infinity],
  ])('길이를 %s 직접 적은 값을 보낸다', async (_, seconds) => {
    mediaSeconds = seconds;
    const { api, user, pick, submit } = await open();
    await user.selectOptions(screen.getByLabelText('채널'), 'history');
    await user.type(screen.getByLabelText('출처 메모'), '녹음');
    await pick(png('voice.wav'));
    await user.type(await screen.findByLabelText('voice.wav 길이(초)'), '2.5');
    await submit();
    await uploads(1);
    expect(JSON.parse(String(api.callsTo(CREATE)[0].init.body)).durationMs).toBe(2500);
  });
});

describe('해시', () => {
  it('알려진 값과 같다', async () => {
    expect(await sha256Hex(png(), () => {}, new AbortController().signal)).toBe(ABC_SHA256);
  });

  it('조각을 나눠도 한 번에 계산한 값과 같고, 끝까지 읽은 양을 알린다', async () => {
    const bytes = new Uint8Array(2.5 * 1024 * 1024).map((_, index) => index % 251);
    const expected = Buffer.from(await crypto.subtle.digest('SHA-256', bytes)).toString('hex');
    const progress: number[] = [];
    const file = new File([bytes], 'a.mp4');
    expect(await sha256Hex(file, (read) => progress.push(read), new AbortController().signal)).toBe(expected);
    expect(progress).toEqual([1024 * 1024, 2 * 1024 * 1024, bytes.length]);
  });
});

describe('올리기', () => {
  it('파일을 그대로 올리고, 서버가 READY 를 돌려준 뒤에만 완료로 보인다', async () => {
    let finish: (response: Response) => void = () => {};
    const { api, importFiles } = await open({ [COMPLETE]: () => new Promise((resolve) => (finish = resolve)) });
    const file = png('scene.png', 'abcd');
    await importFiles(file);
    const upload = await uploads(1);
    expect(upload.request).toBe(`PUT /api/v1/assets/${ASSET_ID}/content`);
    expect(upload.headers).toEqual({ 'Content-Type': 'application/octet-stream', 'X-CSRF-Token': 'csrf-1' });
    expect(upload.body).toBe(file);

    upload.progress(1);
    screen.getByText('25%');
    expect(screen.getByRole<HTMLProgressElement>('progressbar').value).toBe(25);
    upload.progress(4);
    screen.getByText('다 보냈습니다. 서버가 저장하는 중');
    expect(screen.queryByRole('progressbar')).toBeNull();

    await upload.respond(204);
    await screen.findByText('서버가 확정하는 중');
    expect(screen.queryByText(DONE)).toBeNull();
    expect(api.callsTo(COMPLETE)[0].init.headers).toMatchObject({ 'X-CSRF-Token': 'csrf-1' });
    finish(reply(200, asset()));
    await screen.findByText(DONE);
    screen.getByText('이용 권리 확인 안 됨');
    expect(screen.getByRole('link', { name: '열기' }).getAttribute('href')).toBe(`/files/view?id=${ASSET_ID}`);
  });

  it('올리는 사이 2단계 인증으로 토큰이 바뀌어도 새 토큰으로 이어서 확정한다', async () => {
    const { api, client, importFiles } = await open();
    await importFiles(png());
    const upload = await uploads(1);
    act(() => client.setQueryData(sessionQuery.queryKey, { ...session(), csrfToken: 'csrf-2' }));
    await upload.respond(204);
    await screen.findByText(DONE);
    expect(api.callsTo(COMPLETE).map(({ init }) => (init.headers as Record<string, string>)['X-CSRF-Token'])).toEqual(['csrf-2']);
  });

  it('끊긴 올리기는 완료로 보이지 않고, 다시 시도하면 상태를 먼저 확인한다', async () => {
    const { api, importFiles, press } = await open();
    await importFiles(png());
    await (await uploads(1)).drop();
    expect((await screen.findByRole('alert')).textContent).toContain('API 에 연결하지 못했습니다');
    screen.getByText('가져오지 못했습니다 (올리는 중 멈춤)');
    expect(screen.queryByText(DONE)).toBeNull();
    // 자동으로 다시 보내지 않는다
    expect(api.callsTo(STATUS)).toHaveLength(0);
    expect(FakeUpload.sent).toHaveLength(1);

    let answer: (response: Response) => void = () => {};
    api.routes[STATUS] = () => new Promise((resolve) => (answer = resolve));
    await press('다시 시도');
    await waitFor(() => expect(api.callsTo(STATUS)).toHaveLength(1));
    expect(FakeUpload.sent).toHaveLength(1);
    answer(reply(200, pending()));
    await (await uploads(2)).respond(204);
    await screen.findByText(DONE);
    expect(api.callsTo(CREATE)).toHaveLength(1);
  });

  it.each<[string, Partial<Asset>, number]>([
    ['이미 확정했으면 아무것도 보내지 않고 끝낸다', {}, 0],
    ['이미 올렸으면 확정만 한다', { status: 'PENDING' }, 1],
  ])('다시 시도할 때 %s', async (_, found, completes) => {
    const { api, importFiles, press } = await open({ [STATUS]: () => reply(200, asset(found)) });
    await importFiles(png());
    await (await uploads(1)).drop();
    await press('다시 시도');
    await screen.findByText(DONE);
    expect(api.callsTo(COMPLETE)).toHaveLength(completes);
    expect(FakeUpload.sent).toHaveLength(1);
  });

  it('접수 응답을 잃었으면 같은 키로 다시 접수한다', async () => {
    const { api, importFiles, press, keys } = await open({ [CREATE]: networkError });
    await importFiles(png());
    await screen.findByRole('alert');
    api.routes[CREATE] = () => reply(201, pending());
    await press('다시 시도');
    await (await uploads(1)).respond(204);
    await screen.findByText(DONE);
    expect(keys()).toHaveLength(2);
    expect(keys()[1]).toBe(keys()[0]);
  });

  it('기한이 지났으면 새 키로 접수하고, 그 응답을 잃어도 새 키를 이어 쓴다', async () => {
    const { api, importFiles, press, keys } = await open({ [STATUS]: () => reply(200, asset({ status: 'EXPIRED' })) });
    await importFiles(png());
    await (await uploads(1)).drop();
    api.routes[CREATE] = networkError;
    await press('다시 시도');
    await screen.findByText('가져오지 못했습니다 (서버에 접수하는 중 멈춤)');
    api.routes[CREATE] = () => reply(201, pending());
    await press('다시 시도');
    await uploads(2);
    expect(keys()).toHaveLength(3);
    expect(keys()[1]).not.toBe(keys()[0]);
    expect(keys()[2]).toBe(keys()[1]);
  });

  it('확정이 409 로 거절된 자리는 버리고 새로 접수한다', async () => {
    const { api, importFiles, press, keys } = await open({
      [COMPLETE]: () => failure(409, 'ASSET_STATE_CONFLICT'),
      [STATUS]: () => reply(200, pending({ uploaded: true })),
    });
    await importFiles(png());
    await (await uploads(1)).respond(204);
    await screen.findByText(/ASSET_STATE_CONFLICT 설명/);
    api.routes[COMPLETE] = () => reply(200, asset());
    await press('다시 시도');
    await (await uploads(2)).respond(204);
    await screen.findByText(DONE);
    expect(new Set(keys()).size).toBe(2);
  });

  it('내용이 접수한 값과 다르면 이유를 보이고 다시 시도를 권하지 않는다', async () => {
    const { importFiles } = await open();
    await importFiles(png());
    const details = [{ path: '/mediaType', reason: '내용이 image/png 이 아닙니다' }];
    const body = { code: 'UNPROCESSABLE_REQUEST', message: '처리할 수 없습니다', traceId: TRACE_ID, details };
    await (await uploads(1)).respond(422, body);
    const text = (await screen.findByRole('alert')).textContent;
    expect(text).toContain('/mediaType 내용이 image/png 이 아닙니다');
    expect(text).toContain('다시 올려도 결과가 같습니다');
    expect(screen.queryByRole('button', { name: '다시 시도' })).toBeNull();
  });

  it('파일을 읽지 못하면 접수하지 않는다', async () => {
    const { api, importFiles } = await open();
    const file = png();
    file.slice = () => {
      throw new DOMException('', 'NotReadableError');
    };
    await importFiles(file);
    await screen.findByText(/파일을 읽지 못했습니다/);
    expect(api.callsTo(CREATE)).toHaveLength(0);
  });
});

describe('확정 응답을 잃음', () => {
  const proxyTimeout = () => new Response('Internal Server Error', { status: 500 });

  it('상태가 READY 가 되면 완료로 보인다', async () => {
    const { api, importFiles } = await open({ [COMPLETE]: proxyTimeout, [STATUS]: () => reply(200, asset()) });
    await importFiles(png());
    await (await uploads(1)).respond(204);
    await screen.findByText(DONE);
    expect(api.callsTo(COMPLETE)).toHaveLength(1);
  });

  it('계속 확정되지 않으면 정해진 횟수만 확인하고 실패로 둔다', async () => {
    const { api, importFiles } = await open({
      [COMPLETE]: proxyTimeout,
      [STATUS]: () => reply(200, pending({ uploaded: true })),
    });
    await importFiles(png());
    const upload = await uploads(1);
    vi.useFakeTimers();
    await upload.respond(204);
    await act(() => vi.advanceTimersByTimeAsync(10 * 60_000));
    vi.useRealTimers();
    expect(screen.getByRole('alert').textContent).toContain('서버에는 처리됐을 수 있습니다');
    expect(screen.queryByText(DONE)).toBeNull();
    expect(api.callsTo(STATUS)).toHaveLength(40);
    expect(api.callsTo(COMPLETE)).toHaveLength(1);
  });

  it('답이 오지 않으면 API 의 확정 한도까지만 기다린 뒤 상태를 본다', async () => {
    const noAnswer = ({ signal }: RequestInit) =>
      new Promise<Response>((_, reject) => signal!.addEventListener('abort', () => reject(signal!.reason as Error)));
    const { api, importFiles } = await open({ [COMPLETE]: noAnswer, [STATUS]: () => reply(200, asset()) });
    await importFiles(png());
    const upload = await uploads(1);
    vi.useFakeTimers();
    await upload.respond(204);
    await act(() => vi.advanceTimersByTimeAsync(10 * 60_000));
    expect(api.callsTo(STATUS)).toHaveLength(0);
    await act(() => vi.advanceTimersByTimeAsync(2 * 60_000));
    vi.useRealTimers();
    await screen.findByText(DONE);
    expect(api.callsTo(COMPLETE)).toHaveLength(1);
  });

  it('지켜보는 동안 조회가 실패해도 이어서 확인한다', async () => {
    const answers = [networkError, proxyTimeout, () => reply(200, asset())];
    const { api, importFiles } = await open({ [COMPLETE]: networkError, [STATUS]: () => answers.shift()!() });
    await importFiles(png());
    const upload = await uploads(1);
    vi.useFakeTimers();
    await upload.respond(204);
    await act(() => vi.advanceTimersByTimeAsync(10_000));
    vi.useRealTimers();
    await screen.findByText(DONE);
    expect(api.callsTo(STATUS)).toHaveLength(3);
  });

  it.each([
    ['기한이 지났으면', () => reply(200, pending({ status: 'EXPIRED' }))],
    ['조회를 거절하면', () => failure(404, 'RESOURCE_NOT_FOUND')],
  ])('%s 더 확인하지 않고 실패로 둔다', async (_, status) => {
    const { api, importFiles } = await open({ [COMPLETE]: proxyTimeout, [STATUS]: status });
    await importFiles(png());
    await (await uploads(1)).respond(204);
    await screen.findByRole('alert');
    expect(api.callsTo(STATUS)).toHaveLength(1);
  });
});

describe('여러 파일', () => {
  const itemOf = (name: string) => within(screen.getByText(name, { selector: 'li > p' }).closest('li')!);

  it('한 번에 하나씩 올리고, 앞 파일이 실패해도 다음 파일로 넘어간다', async () => {
    const { importFiles } = await open();
    await importFiles(png('one.png'), png('two.png'));
    const first = await uploads(1);
    itemOf('two.png').getByText('차례를 기다리는 중');
    await first.drop();
    await (await uploads(2)).respond(204);
    await itemOf('two.png').findByText(DONE);
    itemOf('one.png').getByRole('button', { name: '다시 시도' });
  });

  it('저장소가 503 이면 안내하고 다음 파일을 시작하지 않으며, 빼면 이어진다', async () => {
    const { api, importFiles, user } = await open({ [CREATE]: () => failure(503, 'STORAGE_UNAVAILABLE') });
    await importFiles(png('one.png'), png('two.png'));
    const text = (await screen.findByRole('alert')).textContent;
    expect(text).toContain('STORAGE_UNAVAILABLE 설명');
    expect(text).toContain('저장소 설정을 확인하세요');
    itemOf('two.png').getByText('멈춘 파일을 다시 시도하거나 빼면 이어집니다');
    expect(api.callsTo(CREATE)).toHaveLength(1);
    // 기다리는 목록이 사라지므로 묻는다
    expect(leave()).toBe(false);

    api.routes[CREATE] = () => reply(201, pending());
    await user.click(itemOf('one.png').getByRole('button', { name: '목록에서 빼기' }));
    expect(document.activeElement).toBe(screen.getByRole('heading', { name: '이번에 가져온 파일' }));
    await (await uploads(1)).respond(204);
    await itemOf('two.png').findByText(DONE);
  });

  it('올리는 파일을 취소하면 요청을 끊고 다음 파일로 넘어간다', async () => {
    const { importFiles, user } = await open();
    await importFiles(png('one.png'), png('two.png'));
    const first = await uploads(1);
    await user.click(itemOf('one.png').getByRole('button', { name: '취소' }));
    expect(first.aborted).toBe(true);
    await uploads(2);
    expect(screen.queryByText('one.png')).toBeNull();
    expect(screen.queryByRole('alert')).toBeNull();
  });
});

describe('세션', () => {
  it('올리는 동안에만 창을 닫을 때 묻는다', async () => {
    const { importFiles } = await open();
    expect(leave()).toBe(true);
    await importFiles(png());
    const upload = await uploads(1);
    expect(leave()).toBe(false);
    await upload.respond(204);
    await screen.findByText(DONE);
    expect(leave()).toBe(true);
  });

  it('로그아웃하면 올리기를 끊고, 다시 로그인해도 앞의 목록이 없다', async () => {
    const { api, importFiles, press, user } = await open({ 'POST /api/v1/auth/logout': () => reply(204) });
    await importFiles(png());
    const upload = await uploads(1);
    await press('로그아웃');
    await loginScreen();
    expect(upload.aborted).toBe(true);

    api.routes['POST /api/v1/auth/login'] = () => reply(200, session());
    await user.type(screen.getByLabelText('로그인 ID'), 'operator');
    await user.type(screen.getByLabelText('비밀번호'), 'secret');
    await press('로그인');
    await screen.findByText('아직 없습니다');
  });

  it('CSRF 토큰이 바뀌었으면 멈추고, 다시 시도할 때 새 토큰을 쓴다', async () => {
    const { api, importFiles, press } = await open({ [STATUS]: () => reply(200, pending()) });
    await importFiles(png());
    const upload = await uploads(1);
    api.routes[SESSION] = () => reply(200, { ...session(), csrfToken: 'csrf-2' });
    const body = { code: 'CSRF_TOKEN_INVALID', message: '토큰이 다릅니다', traceId: TRACE_ID, details: [] };
    await upload.respond(403, body);
    await waitFor(() => expect(api.callsTo(SESSION)).toHaveLength(2));
    expect(FakeUpload.sent).toHaveLength(1);
    expect(screen.getByRole('button', { name: '다시 시도', description: 'scene.png' })).toBeDefined();
    await press('다시 시도');
    expect(document.activeElement?.textContent).toBe('scene.png');
    expect((await uploads(2)).headers['X-CSRF-Token']).toBe('csrf-2');
  });

  it('거절한 이유를 잃어도 세션을 다시 읽어 새 토큰으로 이어서 한다', async () => {
    const { api, importFiles, press } = await open({ [STATUS]: () => reply(200, pending()) });
    await importFiles(png());
    const upload = await uploads(1);
    api.routes[SESSION] = () => reply(200, { ...session(), csrfToken: 'csrf-2' });
    await upload.respond(502);
    await waitFor(() => expect(api.callsTo(SESSION)).toHaveLength(2));
    await press('다시 시도');
    expect((await uploads(2)).headers['X-CSRF-Token']).toBe('csrf-2');
  });

  it('401 이면 세션을 다시 읽고, 끝났으면 로그인 화면을 보인다', async () => {
    const { api, importFiles } = await open();
    await importFiles(png());
    const upload = await uploads(1);
    api.routes[SESSION] = () => failure(401, 'AUTHENTICATION_REQUIRED');
    await upload.respond(401);
    await loginScreen();
  });
});

it('채널이 많으면 더 불러와 고른다', async () => {
  const { user } = await open({
    'GET /api/v1/channels': () => page(['history'], 'next'),
    'GET /api/v1/channels?cursor=next': () => page(['travel']),
  });
  await user.click(screen.getByRole('button', { name: '채널 더 보기' }));
  await user.selectOptions(screen.getByLabelText('채널'), await screen.findByRole('option', { name: 'travel' }));
  expect(screen.getByLabelText<HTMLSelectElement>('채널').value).toBe(channel('travel').channelId);
});
