import { useQuery, useQueryClient } from '@tanstack/react-query';
import { useEffect, useRef, useState } from 'react';
import { ApiError } from '@/api/client';
import { getContent } from '@/api/conversations';
import { getSceneVideos, linkSceneVideo, type VideoInput, type VideoStatus } from '@/api/scene-video-links';
import { UUID } from '@/components/asset-view';
import { currentCsrfToken, currentUserId, recheckSession } from '@/session/session';
import { knownVideos, VideoUploads } from './upload';

export type Media = Pick<VideoInput, 'width' | 'height' | 'durationMs'>;
export type Candidate = {
  id: number; file: File; identity: string;
  media?: Media; tool?: VideoInput['tool']; watermark?: boolean;
};
type Scene = { sceneId: string; seq: number; durationMs: number };
type Pair = { file: Candidate; scene: Scene };

export function mediaProblem(media: Media | undefined, scene: Scene) {
  if (!media || !Object.values(media).every(value => Number.isInteger(value) && value > 0 && value <= 2147483647)) {
    return '영상 크기와 길이를 확인할 수 없습니다.';
  }
  if (media.width * 16 !== media.height * 9) return '세로 9:16 영상이 필요합니다.';
  if (media.durationMs < scene.durationMs) return '영상이 장면보다 짧습니다.';
}

export function isEmpty(status: VideoStatus, scene: Scene) {
  const row = status.scenes.find(item => item.sceneId === scene.sceneId);
  return row?.seq === scene.seq && row.durationMs === scene.durationMs && row.ready === false && row.video === null;
}

function matchesLink(status: VideoStatus, scene: Scene, input: VideoInput) {
  const row = status.scenes.find(item => item.sceneId === scene.sceneId);
  const video = row?.video;
  return row?.ready && video && video.assetId === input.assetId && video.tool === input.tool &&
    video.visibleWatermark === input.visibleWatermark && video.width === input.width &&
    video.height === input.height && video.durationMs === input.durationMs;
}

function message(error: unknown) {
  if (!(error instanceof ApiError)) return '파일을 읽지 못했습니다. 파일을 다시 선택하세요.';
  if (error.status === 401 || error.status === 403) return '로그인과 채널 편집 권한을 확인하세요.';
  if (error.status === 404) return '현재 채널에서 파일이나 대본을 찾을 수 없습니다.';
  if (error.status === 422) return 'MP4 형식, 세로 9:16 비율과 장면 길이를 확인하세요.';
  if (error.status === 409) return '상태가 변경되었습니다. 배치를 다시 확인하세요.';
  return '처리 결과를 확인하지 못했습니다. 상태를 확인하고 다시 시도하세요.';
}

export function useLinks(userId: string, contentId: string, revisionId: string) {
  const client = useQueryClient();
  const queryKey = ['scene-video-links', userId, contentId, revisionId];
  const query = useQuery({
    queryKey, queryFn: ({ signal }) => getSceneVideos(revisionId, signal),
    retry: false, refetchOnWindowFocus: false, refetchOnReconnect: false, gcTime: 0,
  });
  const [uploads] = useState(() => new VideoUploads());
  const [busy, setBusy] = useState(false);
  const [errors, setErrors] = useState<Record<number, string>>({});
  const [notice, setNotice] = useState('');
  const active = useRef<AbortController | null>(null);
  useEffect(() => () => active.current?.abort(), []);

  async function confirm(pairs: Pair[], done: (item: Candidate) => void) {
    if (!query.data || query.isFetching || query.error || active.current || !pairs.length) return;
    const controller = new AbortController();
    active.current = controller;
    const { signal } = controller;
    const csrf = () => {
      signal.throwIfAborted();
      const token = currentCsrfToken(client);
      if (!token || currentUserId(client) !== userId) throw new ApiError(401, null);
      return token;
    };
    setBusy(true);
    setNotice('');
    const fail = (id: number, reason: string) => setErrors(old => ({ ...old, [id]: reason }));
    try {
      csrf();
      const content = await getContent(contentId, signal);
      if (content.contentId !== contentId || content.currentRevision?.revisionId !== revisionId ||
          !UUID.test(content.channelId)) throw new ApiError(404, null);
      let status = await getSceneVideos(revisionId, signal);
      signal.throwIfAborted();
      client.setQueryData(queryKey, status);
      if (query.data.etag !== status.etag) {
        setNotice('연결 상태가 변경되었습니다. 새 배치를 확인하고 다시 연결하세요.');
        return;
      }
      const videos = await knownVideos(content.channelId, signal);
      for (const { file: item, scene } of pairs) {
        const { file, media, tool, watermark, id } = item;
        const problem = mediaProblem(media, scene);
        if (!isEmpty(status, scene) || !media || problem || !tool || watermark === undefined) {
          fail(id, problem ?? '빈 장면과 제작 도구, 워터마크를 확인하세요.');
          continue;
        }
        let input: VideoInput | undefined;
        try {
          csrf();
          const asset = await uploads.prepare(file, media.durationMs, content.channelId, videos, csrf, signal);
          void client.invalidateQueries({ queryKey: ['assets', userId, content.channelId] });
          void client.invalidateQueries({ queryKey: ['storage-usage', userId, content.channelId] });
          if (!asset.durationMs || asset.durationMs < scene.durationMs) {
            fail(id, '등록된 영상이 장면보다 짧습니다.');
            continue;
          }
          if (status.scenes.some(row => row.video?.assetId === asset.assetId)) {
            fail(id, '같은 영상이 이미 대본에 연결되어 있습니다.');
            continue;
          }
          input = { ...media, assetId: asset.assetId, tool, visibleWatermark: watermark };
          status = await linkSceneVideo(status, scene.sceneId, input, csrf(), signal);
          signal.throwIfAborted();
          if (!matchesLink(status, scene, input)) throw new ApiError(200, null);
          client.setQueryData(queryKey, status);
          done(item);
        } catch (error) {
          if (signal.aborted) return;
          if (error instanceof ApiError) {
            if (error.status === 401 || error.status === 403 || (input && error.status === 404)) throw error;
            if (input && (error.status === 409 || error.outcomeUnknown)) {
              // 응답만 유실됐을 수 있다. 원래 장면과 모든 입력값이 일치할 때만 성공으로 본다.
              const fresh = await query.refetch();
              if (signal.aborted) return;
              if (!fresh.error && fresh.data && matchesLink(fresh.data, scene, input)) {
                done(item);
              } else {
                fail(id, message(error));
              }
              setNotice('다음 연결 전에 최신 장면 배치를 확인하세요.');
              return;
            }
          }
          fail(id, message(error));
        }
      }
    } catch (error) {
      if (!signal.aborted) {
        setNotice(message(error));
        if (error instanceof ApiError) {
          await recheckSession(client, error);
          if (error.status === 404 || error.status === 403) {
            await client.invalidateQueries({ queryKey: ['scene-video-guide', userId, contentId] });
          }
        }
      }
    } finally {
      active.current = null;
      if (!signal.aborted) setBusy(false);
    }
  }
  return { query, busy, confirm, errors, notice };
}
