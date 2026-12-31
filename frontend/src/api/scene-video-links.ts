import { ApiError, errorFrom, postJson } from './client';
import type { components } from './schema.gen';

export type VideoInput = components['schemas']['SceneVideoInput'];
export type VideoStatus = components['schemas']['SceneVideos'] & { etag: string };

async function snapshot(revisionId: string, path: string, init: RequestInit): Promise<VideoStatus> {
  let status: number | null = null;
  try {
    const response = await fetch(`/api/v1/revisions/${encodeURIComponent(revisionId)}/${path}`, {
      ...init, cache: 'no-store',
    });
    status = response.status;
    const body = await response.json();
    if (!response.ok) throw errorFrom(status, body);
    const etag = response.headers.get('ETag');
    if (!etag || !/^"[1-9][0-9]{0,8}"$/.test(etag) || body?.revisionId !== revisionId || !Array.isArray(body.scenes)) {
      throw new ApiError(status, null);
    }
    return { ...body, etag };
  } catch (error) {
    throw error instanceof ApiError ? error : new ApiError(status, null);
  }
}

export const getSceneVideos = (revisionId: string, signal: AbortSignal) =>
  snapshot(revisionId, 'scene-videos', { signal });

export const linkSceneVideo = (
  current: VideoStatus, sceneId: string, body: VideoInput, csrf: string, signal: AbortSignal,
) => snapshot(current.revisionId, `scenes/${encodeURIComponent(sceneId)}/video`, {
  ...postJson(body, { 'If-Match': current.etag, 'X-CSRF-Token': csrf }),
  method: 'PUT', signal,
});

/** 연결만 푼다. 파일은 채널에 남는다. */
export const unlinkSceneVideo = (current: VideoStatus, sceneId: string, csrf: string) =>
  snapshot(current.revisionId, `scenes/${encodeURIComponent(sceneId)}/video`, {
    method: 'DELETE', headers: { 'If-Match': current.etag, 'X-CSRF-Token': csrf },
  });
