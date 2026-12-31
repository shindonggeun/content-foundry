import { expect, it } from 'vitest';
import type { Asset } from '@/api/client';
import { VideoUploads } from '@/video-import/upload';
import { asset, ASSET_ID, CHANNEL_ID, EVIDENCE_ID, failure, reply, stubApi } from './helpers';

const CREATE = 'POST /api/v1/assets/uploads';
const LIST = `GET /api/v1/channels/${CHANNEL_ID}/assets?kind=VIDEO`;
const file = new File(['영상'], 'a.mp4', { type: 'video/mp4' });

/** 같은 접수 키에는 같은 파일을 돌려준다. 올린 파일이 목록에는 아직 없다고 본다. */
function open(read: () => Response) {
  const ids = new Map<string, string>();
  let made: Partial<Asset> = {};
  const api = stubApi({
    [LIST]: () => reply(200, { items: [], nextCursor: null }),
    [`GET /api/v1/assets/${ASSET_ID}`]: read,
    [CREATE]: (init: RequestInit) => {
      const key = new Headers(init.headers).get('Idempotency-Key')!;
      const { sha256, sizeBytes } = JSON.parse(String(init.body));
      if (!ids.has(key)) ids.set(key, ids.size ? EVIDENCE_ID : ASSET_ID);
      made = { assetId: ids.get(key), channelId: CHANNEL_ID, sha256, sizeBytes, kind: 'VIDEO', mediaType: 'video/mp4', status: 'READY' };
      return reply(201, asset(made));
    },
  });
  const uploads = new VideoUploads();
  const prepare = () => uploads.prepare(file, 6000, CHANNEL_ID, new Map(), () => 'csrf-1', new AbortController().signal);
  return { api, prepare };
}

it('올린 영상을 다른 화면에서 지웠으면 새 키로 다시 접수한다', async () => {
  const { api, prepare } = open(() => failure(404, 'RESOURCE_NOT_FOUND'));
  expect((await prepare()).assetId).toBe(ASSET_ID);
  expect((await prepare()).assetId).toBe(EVIDENCE_ID);
  expect(api.callsTo(CREATE)).toHaveLength(2);
});

it('올린 영상을 확인하지 못했으면 새로 접수하지 않는다', async () => {
  const { api, prepare } = open(() => failure(500, 'INTERNAL_ERROR'));
  await prepare();
  await expect(prepare()).rejects.toMatchObject({ status: 500 });
  expect(api.callsTo(CREATE)).toHaveLength(1);
});
