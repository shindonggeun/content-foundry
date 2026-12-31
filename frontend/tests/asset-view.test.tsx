import { act, fireEvent, screen, waitFor } from '@testing-library/react';
import { beforeEach, describe, expect, it, vi } from 'vitest';
import type { Asset } from '@/api/client';
import type { VideoInput } from '@/api/scene-video-links';
import { AssetView } from '@/components/asset-view';
import { CONTENT_ID, content, revision, withScript } from './content-helpers';
import { asset, ASSET_ID, CHANNEL_ID, failure, renderApp, reply, session, stubApi } from './helpers';

let search = '';
vi.mock('next/navigation', () => ({ usePathname: () => '/', useSearchParams: () => new URLSearchParams(search) }));
beforeEach(() => {
  search = `id=${ASSET_ID}`;
});

const SESSION = 'GET /api/v1/auth/session';
const ASSET = `GET /api/v1/assets/${ASSET_ID}`;
const CONTENT = `${ASSET}/content`;
const PATH = `/api/v1/assets/${ASSET_ID}/content`;
// 조회는 5xx 에 한 번 자동으로 다시 묻는다
const RETRIED = { timeout: 3000 };

function open(values: Partial<Asset> = {}, routes: Parameters<typeof stubApi>[0] = {}) {
  const api = stubApi({
    [SESSION]: () => reply(200, session()),
    [ASSET]: () => reply(200, asset(values)),
    [CONTENT]: () => new Response('x', { status: 206 }),
    ...routes,
  });
  return { api, ...renderApp(<AssetView />) };
}

it.each<[Asset['rightsStatus'], string]>([
  ['REVIEW_REQUIRED', '이용 권리 확인 안 됨'],
  ['CLEARED', '이용 권리 확인됨'],
  ['NOT_PUBLISHABLE', '공개할 수 없음'],
])('권리 %s 를 글자로 보인다', async (rightsStatus, text) => {
  open({ rightsStatus });
  await screen.findByText(text);
});

describe('미리보기', () => {
  it.each<[Asset['kind'], string, string]>([
    ['IMAGE', 'img', '미리보기'],
    ['VIDEO', 'video', '미리보기'],
    ['AUDIO', 'audio', '미리듣기'],
  ])('%s 는 볼 수 있는지 확인한 뒤 <%s> 로 연다', async (kind, tag, name) => {
    const { api } = open({ kind });
    const link = await screen.findByRole('link', { name: '내려받기' });
    expect(link.getAttribute('href')).toBe(`${PATH}?download`);
    const media = document.querySelector(tag)!;
    expect(media.getAttribute('src')).toBe(PATH);
    expect(media.getAttribute('alt') ?? media.getAttribute('aria-label')).toBe(name);
    expect(api.callsTo(CONTENT)[0].init.headers).toEqual({ Range: 'bytes=0-0' });
  });

  it('자막은 내려받기만 있다', async () => {
    open({ kind: 'CAPTION', mediaType: 'text/vtt' });
    await screen.findByText('자막은 내려받아 확인합니다');
    screen.getByRole('link', { name: '내려받기' });
  });

  it('503 이면 안내하고, 다시 시도하면 연다', async () => {
    const { api, user } = open({}, { [CONTENT]: () => failure(503, 'STORAGE_UNAVAILABLE') });
    const text = (await screen.findByRole('alert', {}, RETRIED)).textContent;
    expect(text).toContain('STORAGE_UNAVAILABLE 설명');
    expect(text).toContain('저장소 설정을 확인하세요');
    expect(document.querySelector('img')).toBeNull();
    expect(screen.queryByRole('link', { name: '내려받기' })).toBeNull();
    screen.getByText('image/png');

    api.routes[CONTENT] = () => new Response('x', { status: 206 });
    await user.click(screen.getByRole('button', { name: '다시 시도' }));
    await screen.findByAltText('미리보기');
  });

  it('재생하다 실패하면 다시 확인해, 받을 수 있으면 형식 문제로 알리고 내려받기를 남긴다', async () => {
    const { api } = open({ kind: 'VIDEO', mediaType: 'video/mp4' });
    fireEvent.error(await screen.findByLabelText('미리보기'));
    await screen.findByText(/이 브라우저가 재생하지 못하는 형식/);
    expect(api.callsTo(CONTENT)).toHaveLength(2);
    screen.getByRole('link', { name: '내려받기' });
  });

  it('재생하다 저장소가 멈췄으면 503 을 보인다', async () => {
    const { api } = open({ kind: 'VIDEO', mediaType: 'video/mp4' });
    const video = await screen.findByLabelText('미리보기');
    api.routes[CONTENT] = () => failure(503, 'STORAGE_UNAVAILABLE');
    fireEvent.error(video);
    expect((await screen.findByRole('alert', {}, RETRIED)).textContent).toContain('HTTP 503');
    expect(screen.queryByText(/재생하지 못하는 형식/)).toBeNull();
  });

  it('탭으로 돌아와도 다시 확인하지 않는다', async () => {
    const { api } = open();
    await screen.findByAltText('미리보기');
    act(() => void window.dispatchEvent(new Event('visibilitychange')));
    await waitFor(() => expect(api.callsTo(SESSION)).toHaveLength(2));
    expect(api.callsTo(CONTENT)).toHaveLength(1);
  });
});

it.each<[Asset['sourceMode'], number]>([
  ['MANUAL_IMPORT', 1],
  ['MOCK', 0],
  ['LOCAL', 0],
  ['OFFICIAL_API', 0],
])('출처가 %s 인 음성의 등록 링크는 %i개다', async (sourceMode, count) => {
  open({ kind: 'AUDIO', sourceMode });
  await screen.findByLabelText('미리듣기');
  expect(screen.queryAllByRole('link', { name: '음악·효과음으로 등록' })).toHaveLength(count);
});

it('확정하지 않은 파일은 내용을 요청하지 않는다', async () => {
  const { api } = open({ status: 'PENDING', readyAt: null, contentUrl: null });
  await screen.findByText('확정한 파일만 볼 수 있습니다');
  expect(api.callsTo(CONTENT)).toHaveLength(0);
});

it('없거나 다른 채널의 파일은 404 로만 보인다', async () => {
  open({}, { [ASSET]: () => failure(404, 'RESOURCE_NOT_FOUND') });
  expect((await screen.findByRole('alert')).textContent).toContain('찾을 수 없습니다');
});

it.each(['', 'id=', 'id=../channels', 'id=7d3c1a52'])('주소의 "%s" 로는 요청하지 않는다', async (query) => {
  search = query;
  const { api } = open();
  await screen.findByText(/파일을 찾을 수 없습니다/);
  expect(api.callsTo(ASSET)).toHaveLength(0);
});

describe('확정 영상 연결', () => {
  const list = `GET /api/v1/channels/${CHANNEL_ID}/contents`;
  const script = revision();
  const scene = { ...script.scenes[0], sceneId: 'aaaabbbb-1111-4222-8333-444455556666' };
  const revisionPath = `GET /api/v1/contents/${CONTENT_ID}/revisions/3`;
  const status = `GET /api/v1/revisions/${script.revisionId}/scene-videos`;
  const put = `PUT /api/v1/revisions/${script.revisionId}/scenes/${scene.sceneId}/video`;
  const file: Partial<Asset> = { kind: 'VIDEO', mediaType: 'video/mp4', durationMs: 6000, channelId: CHANNEL_ID };
  const dimensions = { width: 180, height: 320, durationMs: 5000 };
  const input = { assetId: ASSET_ID, tool: 'MUSE', visibleWatermark: false, ...dimensions };
  const action = (name: string) => screen.getByRole<HTMLButtonElement>('button', { name });
  const select = (name: string) => screen.findByRole<HTMLSelectElement>('combobox', { name });

  function snapshot(assetId: string | null, version = 3, voice?: Pick<VideoInput, 'hasAudio' | 'voiceChecked'>) {
    const response = reply(200, {
      voiceSource: voice ? 'SCENE_VIDEO' : 'APP_SPEECH',
      revisionId: script.revisionId, remainingScenes: assetId ? 0 : 1,
      scenes: [{ ...scene, ready: !!assetId, video: assetId ? { ...input, hasAudio: false, voiceChecked: false, ...voice, assetId, includeSourceAudio: false } : null }],
    });
    response.headers.set('ETag', '"' + version + '"');
    return response;
  }

  async function choose(overrides: Parameters<typeof stubApi>[0] = {}, width = 180, duration = 5, registered = 6000) {
    const { user, api } = open({ ...file, durationMs: registered }, {
      [list]: () => reply(200, { items: [withScript('주제')], nextCursor: null }),
      [revisionPath]: () => reply(200, { ...script, scenes: [scene] }),
      [status]: () => snapshot(null),
      [put]: () => snapshot(ASSET_ID, 4),
      ...overrides,
    });
    const video = await screen.findByLabelText('미리보기');
    Object.defineProperties(video, {
      videoWidth: { value: width }, videoHeight: { value: 320 }, duration: { value: duration }, readyState: { value: 1 },
    });
    fireEvent.loadedMetadata(video);
    await user.click(action('장면에 연결하기'));
    await screen.findByRole('option', { name: /한글의 탄생/ });
    await user.selectOptions(await select('콘텐츠'), CONTENT_ID);
    await user.selectOptions(await select('장면'), scene.sceneId);
    return { user, api };
  }

  it('현재 채널과 일치하고 저장한 대본이 있는 콘텐츠만 보여 준다', async () => {
    const { api, user } = open(file, {
      [list]: () => reply(200, { items: [
        withScript('다른 채널', { channelId: ASSET_ID }), content('미저장'), withScript('보관됨', { archivedAt: '2026-01-01' }),
      ], nextCursor: 'second' }),
      [list + '?cursor=second']: () => reply(200, { items: [withScript('다음 쪽')], nextCursor: null }),
    });
    await user.click(await screen.findByRole('button', { name: '장면에 연결하기' }));
    const more = await screen.findByRole('button', { name: '콘텐츠 더 보기' });
    expect((await select('콘텐츠')).options).toHaveLength(1);
    await user.click(more);
    await screen.findByRole('option', { name: /한글의 탄생/ });
    expect(api.callsTo(put)).toHaveLength(0);
  });

  it('별도로 확인한 도구와 워터마크, 실측값, 연결 버전을 보내고 같은 영상은 다시 연결하지 않는다', async () => {
    const { user, api } = await choose();
    await user.selectOptions(await select('제작 도구'), 'MUSE');
    expect(action('이 장면에 연결').disabled).toBe(true);
    await user.selectOptions(await select('보이는 워터마크'), 'no');
    await user.click(action('이 장면에 연결'));
    await screen.findByText('장면 1에 연결했습니다.');
    expect(api.callsTo(put)).toHaveLength(1);
    const { init } = api.callsTo(put)[0];
    expect(init.headers).toMatchObject({ 'If-Match': '"3"', 'X-CSRF-Token': session().csrfToken });
    expect(JSON.parse(String(init.body))).toEqual(input);
    expect(screen.queryByRole('button', { name: '교체 검토' })).toBeNull();
  });

  it('영상의 목소리를 쓰는 대본은 듣고 고른 결과를 함께 보내고, 장면을 다시 고르면 확인을 비운다', async () => {
    const heard = { hasAudio: true, voiceChecked: true };
    const { user, api } = await choose({ [status]: () => snapshot(null, 3, {}), [put]: () => snapshot(ASSET_ID, 4, heard) });
    await user.selectOptions(await select('제작 도구'), 'MUSE');
    await user.selectOptions(await select('보이는 워터마크'), 'no');
    expect(screen.getByText(/첫 줄\s+둘째 줄/)).toBeTruthy();
    expect(action('이 장면에 연결').disabled).toBe(true);
    await user.selectOptions(await select('영상의 목소리'), 'checked');
    await user.selectOptions(await select('장면'), '');
    await user.selectOptions(await select('장면'), scene.sceneId);
    expect((await select('영상의 목소리')).value).toBe('');
    await user.selectOptions(await select('영상의 목소리'), 'checked');
    await user.click(action('이 장면에 연결'));
    await screen.findByText('장면 1에 연결했습니다.');
    expect(JSON.parse(String(api.callsTo(put)[0].init.body))).toEqual({ ...input, ...heard });
    expect(screen.getByText(/현재 연결 영상 · .*목소리 확인함/)).toBeTruthy();
    expect(screen.queryByRole('link', { name: /목소리 확인하기/ })).toBeNull();
  });

  it('목소리 확인이 저장되지 않은 응답은 연결 완료로 보지 않는다', async () => {
    const { user } = await choose({
      [status]: () => snapshot(null, 3, {}), [put]: () => snapshot(ASSET_ID, 4, { hasAudio: true, voiceChecked: false }),
    });
    await user.selectOptions(await select('제작 도구'), 'MUSE');
    await user.selectOptions(await select('보이는 워터마크'), 'no');
    await user.selectOptions(await select('영상의 목소리'), 'checked');
    await user.click(action('이 장면에 연결'));
    await screen.findByText(/결과를 확인하지 못했습니다/);
    expect(screen.queryByText('장면 1에 연결했습니다.')).toBeNull();
  });

  it('이미 연결된 영상의 목소리를 확인하지 않았으면 장면 화면으로 보낸다', async () => {
    await choose({ [status]: () => snapshot(ASSET_ID, 3, { hasAudio: true, voiceChecked: false }) });
    expect(screen.getByRole('link', { name: /장면 1 목소리 확인하기/ }).getAttribute('href')).toBe('/scene-videos?id=' + CONTENT_ID);
  });

  it('기존 연결을 확인하고 교체를 취소하면 쓰지 않는다', async () => {
    const { user, api } = await choose({ [status]: () => snapshot(CHANNEL_ID) });
    expect(screen.getByLabelText('현재 연결 영상').getAttribute('src')).toBe('/api/v1/assets/' + CHANNEL_ID + '/content');
    await user.selectOptions(await select('제작 도구'), 'GOOGLE_FLOW');
    await user.selectOptions(await select('보이는 워터마크'), 'yes');
    await user.click(action('교체 검토'));
    expect(screen.getByText(/대본 승인은 유지.*최종 영상 승인/)).toBeTruthy();
    await user.click(action('교체 취소'));
    expect(api.callsTo(put)).toHaveLength(0);
    expect(screen.queryByRole('button', { name: '교체 확정' })).toBeNull();
  });

  it('빈 장면에 먼저 영상이 들어오면 자동 교체하지 않고 선택을 유지한다', async () => {
    let changed = false;
    const { api, user } = await choose({
      [status]: () => changed ? snapshot(CHANNEL_ID, 6) : snapshot(null),
      [put]: () => { changed = true; return failure(409, 'VERSION_CONFLICT'); },
    });
    await user.selectOptions(await select('제작 도구'), 'MUSE');
    await user.selectOptions(await select('보이는 워터마크'), 'no');
    await user.click(action('이 장면에 연결'));
    await screen.findByRole('button', { name: '교체 검토' });
    expect((await select('장면')).value).toBe(scene.sceneId);
    expect((await select('보이는 워터마크')).value).toBe('no');
    expect(api.callsTo(put)).toHaveLength(1);
    expect(screen.queryByRole('button', { name: '교체 확정' })).toBeNull();
  });

  it.each([
    [320, 5, 6000, '세로 9:16'], [180, 4, 6000, '짧습니다'], [180, 5, 4000, '짧습니다'],
  ] as const)('가로 %i, 실측 %i초, 등록 %ims가 조건에 맞지 않으면 연결을 막는다', async (width, duration, registered, reason) => {
    const { api, user } = await choose({}, width, duration, registered);
    await user.selectOptions(await select('제작 도구'), 'MUSE');
    await user.selectOptions(await select('보이는 워터마크'), 'no');
    expect(screen.getByRole('alert').textContent).toContain(reason);
    expect(action('이 장면에 연결').disabled).toBe(true);
    expect(api.callsTo(put)).toHaveLength(0);
  });

  it('지난 대본이나 권한 상실로 연결이 거절되면 장면을 지우고 목록을 다시 읽는다', async () => {
    const { user, api } = await choose({ [put]: () => failure(404, 'RESOURCE_NOT_FOUND') });
    await user.selectOptions(await select('제작 도구'), 'MUSE');
    await user.selectOptions(await select('보이는 워터마크'), 'no');
    await user.click(action('이 장면에 연결'));
    await screen.findByText(/최신 목록에서 다시 선택/);
    expect(api.callsTo(list)).toHaveLength(2);
    expect(screen.queryByRole('combobox', { name: '장면' })).toBeNull();
    expect((await select('콘텐츠')).value).toBe('');
  });

  it('상태상 변경할 수 없는 콘텐츠는 버전 충돌로 처리하지 않는다', async () => {
    const { user, api } = await choose({ [put]: () => failure(409, 'CONTENT_STATE_CONFLICT') });
    await user.selectOptions(await select('제작 도구'), 'MUSE');
    await user.selectOptions(await select('보이는 워터마크'), 'no');
    await user.click(action('이 장면에 연결'));
    await screen.findByText('지금은 콘텐츠를 바꿀 수 없습니다');
    expect(api.callsTo(status)).toHaveLength(1);
    expect(api.callsTo(put)).toHaveLength(1);
  });

  it('임시 영상에서는 장면 선택을 제공하지 않는다', async () => {
    const { api } = open({ ...file, status: 'PENDING' });
    await screen.findByText('확정한 파일만 볼 수 있습니다');
    expect(screen.queryByRole('button', { name: '장면에 연결하기' })).toBeNull();
    expect(api.callsTo(list)).toHaveLength(0);
  });
});
