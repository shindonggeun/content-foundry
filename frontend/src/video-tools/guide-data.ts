import type { QueryClient } from '@tanstack/react-query';
import { ApiError } from '@/api/client';
import { getRevision, type Scene } from '@/api/contents';
import type { VideoStatus } from '@/api/scene-video-links';
import { UUID } from '@/components/asset-view';
import { getContent } from '@/api/conversations';
import { getSceneVideoPrompt, listVideoTools, selectSceneVideoTool, type SceneVideoSnapshot, type VideoToolInfo } from '@/api/video-tools';
import { currentCsrfToken, currentUserId, recheckSession } from '@/session/session';
import { toolProblem, videoError } from './manual-tools';

export type GuideScene = { scene: Scene } & (
  { video: SceneVideoSnapshot; error: null } | { video: null; error: ApiError }
);

export async function loadGuide(contentId: string, signal: AbortSignal) {
  const content = await getContent(contentId, signal);
  const current = content.currentRevision;
  if (!current) return null;

  const [revision, tools] = await Promise.all([
    getRevision(contentId, current.revisionNo, signal),
    listVideoTools(signal),
  ]);
  if (revision.revisionId !== current.revisionId || revision.contentId !== contentId) {
    throw new ApiError(404, null);
  }

  const scenes = await Promise.all(revision.scenes.map(async (scene): Promise<GuideScene> => {
    try {
      const video = await getSceneVideoPrompt(revision.revisionId, scene.sceneId, signal);
      return { scene, video, error: null };
    } catch (failure) {
      const error = failure as ApiError;
      if (signal.aborted || error.status === 401) throw error;
      return { scene, video: null, error };
    }
  }));
  return { revision, tools, scenes, state: content.state };
}

export type GuideData = NonNullable<Awaited<ReturnType<typeof loadGuide>>>;

export function sceneToolProblem(tool: VideoToolInfo, { scene, error }: GuideScene) {
  return toolProblem(tool, scene.durationMs) ?? (error ? videoError(error) : null);
}

export type ToolResult =
  | { scene: Scene; video: SceneVideoSnapshot }
  | { scene: Scene; message: string };

export async function applyTool(
  client: QueryClient,
  userId: string,
  revisionId: string,
  tool: VideoToolInfo,
  targets: GuideScene[],
) {
  const results: ToolResult[] = [];
  let stopped = false;
  for (const target of targets) {
    const { scene, video } = target;
    if (stopped) {
      results.push({ scene, message: '로그인 또는 편집 권한 확인이 필요해 건너뛰었습니다.' });
      continue;
    }
    const problem = sceneToolProblem(tool, target);
    if (problem || !video) {
      results.push({ scene, message: problem ?? '현재 도구 선택을 다시 불러오세요.' });
      continue;
    }
    const csrfToken = currentCsrfToken(client);
    if (currentUserId(client) !== userId || !csrfToken) {
      results.push({ scene, message: '로그인 세션을 확인하세요.' });
      continue;
    }
    try {
      results.push({ scene, video: await selectSceneVideoTool(revisionId, scene.sceneId, tool.tool, video.etag, csrfToken) });
    } catch (failure) {
      const error = failure as ApiError;
      stopped = error.status === 401 || error.status === 403;
      await recheckSession(client, error);
      results.push({
        scene,
        message: error.outcomeUnknown ? '저장 응답을 확인하지 못했습니다. 새로 읽은 도구 선택을 확인하세요.' : videoError(error),
      });
    }
  }
  return results;
}

// 파일 선택 화면의 useLinks와 같은 사용자·대본 단위의 서버 응답을 구독한다.
export const linksKey = (userId: string, contentId: string, revisionId: string) =>
  ['scene-video-links', userId, contentId, revisionId] as const;

/** 장면 목록에 보일 상태. remake 를 모르는 이전 API 의 빈 장면은 만들 차례로 본다. */
export function sceneState(row: VideoStatus['scenes'][number] | undefined) {
  if (row?.ready) return '가져옴';
  return row?.remake === true ? '다시 만들기' : '만들 차례';
}

export function sceneProgress(revision: GuideData['revision'], status: VideoStatus) {
  if (status.revisionId !== revision.revisionId || status.scenes.length !== revision.scenes.length) return null;
  const byId = new Map(status.scenes.map(row => [row.sceneId, row]));
  let remaining = 0;
  for (const scene of revision.scenes) {
    const row = byId.get(scene.sceneId);
    if (!row || row.seq !== scene.seq || row.durationMs !== scene.durationMs) return null;
    if (row.ready === false && row.video === null) remaining++;
    else if (row.ready !== true || !row.video || !UUID.test(row.video.assetId)) return null;
  }
  return remaining === status.remainingScenes ? { remaining, byId } : null;
}
