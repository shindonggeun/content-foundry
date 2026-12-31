import { ApiError, errorFrom, postJson, request } from './client';
import type { components } from './schema.gen';

type Schemas = components['schemas'];
export type VideoToolInfo = Schemas['VideoToolInfo'];
export type VideoTool = VideoToolInfo['tool'];
/** audio 가 true 면 목소리까지 든 영상을 요청하는 문구다. 계약이 아직 false 로 고정한 동안에도 boolean 으로 읽는다. */
export type SceneVideoPrompt = Omit<Schemas['SceneVideoPrompt'], 'audio'> & { audio: boolean };
export type SceneVideoSnapshot = { prompt: SceneVideoPrompt; etag: string };

export const listVideoTools = (signal: AbortSignal) =>
  request<VideoToolInfo[]>('/api/v1/video-tools', { signal, cache: 'no-store' });

const scenePath = (revisionId: string, sceneId: string) =>
  `/api/v1/revisions/${encodeURIComponent(revisionId)}/scenes/${encodeURIComponent(sceneId)}`;

async function readSnapshot(path: string, sceneId: string, init: RequestInit): Promise<SceneVideoSnapshot> {
  let status: number | null = null;
  try {
    const response = await fetch(path, init);
    status = response.status;
    const body = await response.json();
    if (!response.ok) throw errorFrom(status, body);
    const etag = response.headers.get('ETag');
    if (!etag || body?.selection?.sceneId !== sceneId) throw new ApiError(status, null);
    return { prompt: body, etag };
  } catch (error) {
    throw error instanceof ApiError ? error : new ApiError(status, null);
  }
}

export const getSceneVideoPrompt = (revisionId: string, sceneId: string, signal: AbortSignal) =>
  readSnapshot(`${scenePath(revisionId, sceneId)}/video-prompt`, sceneId, { signal, cache: 'no-store' });

export const selectSceneVideoTool = (
  revisionId: string,
  sceneId: string,
  tool: VideoTool,
  etag: string,
  csrfToken: string,
) => readSnapshot(`${scenePath(revisionId, sceneId)}/video-tool`, sceneId, {
  ...postJson({ tool }, { 'If-Match': etag, 'X-CSRF-Token': csrfToken }),
  method: 'PUT',
});
