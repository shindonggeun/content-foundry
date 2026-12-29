import { act, fireEvent, screen, waitFor } from '@testing-library/react';
import { beforeEach, describe, expect, it, vi } from 'vitest';
import type { Asset } from '@/api/client';
import { AssetView } from '@/components/asset-view';
import { asset, ASSET_ID, failure, renderApp, reply, session, stubApi } from './helpers';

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
