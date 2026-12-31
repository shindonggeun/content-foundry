import { useQuery, useQueryClient } from '@tanstack/react-query';
import { useEffect, useRef, useState } from 'react';
import { ApiError, type Asset } from '@/api/client';
import { getContent } from '@/api/conversations';
import { getSceneVideos, linkSceneVideo, type VideoInput, type VideoStatus } from '@/api/scene-video-links';
import { UUID } from '@/components/asset-view';
import { currentCsrfToken, currentUserId, recheckSession } from '@/session/session';
import { seconds } from '@/video-tools/manual-tools';
import { knownVideos, VideoUploads } from './upload';
import { sameVoice, usesClipVoice, voiceFields, type Voice } from './voice-check';

export type Media = Pick<VideoInput, 'width' | 'height' | 'durationMs'>;
export type Candidate = {
  id: number; file: File; identity: string;
  media?: Media; tool?: VideoInput['tool']; watermark?: boolean;
  /** 고를 때 배치된 장면의 내레이션과 견준 결과다. */
  voice?: { sceneId: string; value: Voice };
  /** 폴더 감시로 찾았다. 확인을 기다리지 않고 한 번 올린다. */
  auto?: boolean;
  /** 미리보기가 크기와 길이를 읽었거나 읽지 못했다. */
  checked?: boolean;
};
export type Upload = { state: 'sending' | 'done' } | { state: 'failed'; reason: string };
type Scene = { sceneId: string; seq: number; durationMs: number };
type Pair = { file: Candidate; scene: Scene };

export function mediaProblem(media: Media | undefined, scene: Scene) {
  if (!media || !Object.values(media).every(value => Number.isInteger(value) && value > 0 && value <= 2147483647)) {
    return '영상 크기와 길이를 확인할 수 없습니다.';
  }
  const problems: string[] = [];
  if (media.width * 16 !== media.height * 9) {
    problems.push(media.width > media.height
      ? '가로 영상입니다. 제작 도구에서 비율을 세로 9:16으로 바꿔 다시 만드세요.'
      : '비율이 세로 9:16이 아닙니다. 제작 도구에서 비율을 9:16으로 바꿔 다시 만들거나 편집기에서 1080 × 1920으로 내보내세요.');
  }
  if (media.durationMs < scene.durationMs) {
    const needed = seconds(scene.durationMs);
    problems.push(`영상이 장면보다 ${seconds(scene.durationMs - media.durationMs)} 짧습니다. ${needed} 이상으로 다시 만드세요. ` +
      `한 번에 만들 수 없는 길이면 클립을 나눠 만들고 편집기에서 이어 ${needed} 이상으로 내보내세요.`);
  }
  if (problems.length) return problems.join(' ');
}

/** 확인은 들어 본 장면에만 쓴다. 다른 장면으로 옮기면 그 내레이션과 다시 견준다. */
export const voiceFor = ({ voice }: Candidate, { sceneId }: Pick<Scene, 'sceneId'>) =>
  voice && (voice.value !== 'checked' || voice.sceneId === sceneId) ? voice.value : undefined;

export function isEmpty(status: VideoStatus, scene: Scene) {
  const row = status.scenes.find(item => item.sceneId === scene.sceneId);
  return row?.seq === scene.seq && row.durationMs === scene.durationMs && row.ready === false && row.video === null;
}

function matchesLink(status: VideoStatus, scene: Scene, input: VideoInput) {
  const row = status.scenes.find(item => item.sceneId === scene.sceneId);
  const video = row?.video;
  return row?.ready && video && video.assetId === input.assetId && video.tool === input.tool &&
    video.visibleWatermark === input.visibleWatermark && video.width === input.width &&
    video.height === input.height && video.durationMs === input.durationMs && sameVoice(video, input);
}

function message(error: unknown) {
  if (!(error instanceof ApiError)) return '파일을 읽지 못했습니다. 파일을 다시 선택하세요.';
  if (error.status === 401 || error.status === 403) return '로그인과 채널 편집 권한을 확인하세요.';
  if (error.status === 404) return '현재 채널에서 파일이나 대본을 찾을 수 없습니다.';
  // 화면이 막는 조합이다. 다른 값의 거절과 섞이지 않게 서버의 이유를 그대로 보인다.
  const voice = error.details.find(({ path }) => path === '/voiceChecked');
  if (voice) return voice.reason;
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
  const [uploaded, setUploaded] = useState<Partial<Record<number, Upload>>>({});
  const [paused, setPaused] = useState(false);
  const [notice, setNotice] = useState('');
  // 연결과 자동 업로드는 동시에 하나만 진행한다. itemId는 업로드만 할 때 있다.
  const active = useRef<{ controller: AbortController; itemId?: number } | null>(null);
  useEffect(() => () => active.current?.controller.abort(), []);

  // 한 번 올라간 파일은 그 뒤의 중단이나 실패로 되돌리지 않는다.
  const mark = (id: number, upload?: Upload) =>
    setUploaded(old => old[id]?.state === 'done' ? old : { ...old, [id]: upload });

  const csrfFor = (signal: AbortSignal) => () => {
    signal.throwIfAborted();
    const token = currentCsrfToken(client);
    if (!token || currentUserId(client) !== userId) throw new ApiError(401, null);
    return token;
  };

  async function currentChannel(signal: AbortSignal) {
    const content = await getContent(contentId, signal);
    if (content.contentId !== contentId || content.currentRevision?.revisionId !== revisionId ||
        !UUID.test(content.channelId)) throw new ApiError(404, null);
    return content.channelId;
  }

  async function store(
    file: File, durationMs: number, channelId: string,
    videos: Map<string, Asset>, csrf: () => string, signal: AbortSignal,
  ) {
    const asset = await uploads.prepare(file, durationMs, channelId, videos, csrf, signal);
    void client.invalidateQueries({ queryKey: ['assets', userId, channelId] });
    void client.invalidateQueries({ queryKey: ['storage-usage', userId, channelId] });
    return asset;
  }

  async function recheckAccess(error: unknown) {
    if (!(error instanceof ApiError)) return;
    // 권한이 없으면 다음 파일도 거절된다. 토큰만 바뀐 경우는 새로 읽고 계속한다.
    if ((error.status === 401 || error.status === 403) && error.code !== 'CSRF_TOKEN_INVALID') setPaused(true);
    await recheckSession(client, error);
    if (error.status === 404 || error.status === 403) {
      await client.invalidateQueries({ queryKey: ['scene-video-guide', userId, contentId] });
    }
  }

  /** 장면에 연결하지 않고 파일 하나만 올린다. 실패해도 스스로 다시 보내지 않는다. */
  async function upload(item: Candidate) {
    const { id, media } = item;
    if (!media || active.current) return;
    const controller = new AbortController();
    active.current = { controller, itemId: id };
    const { signal } = controller;
    const csrf = csrfFor(signal);
    mark(id, { state: 'sending' });
    let result: Upload | undefined;
    try {
      csrf();
      const channelId = await currentChannel(signal);
      await store(item.file, media.durationMs, channelId, new Map(), csrf, signal);
      result = { state: 'done' };
      setPaused(false);
      // 앞선 확인에서 남은 업로드 오류를 지운다.
      setErrors(old => ({ ...old, [id]: '' }));
    } catch (error) {
      if (!signal.aborted) {
        result = { state: 'failed', reason: message(error) };
        await recheckAccess(error);
      }
    } finally {
      // 다음 항목은 이 상태 변경을 보고 시작하므로 active를 먼저 비운다.
      active.current = null;
      mark(id, result);
    }
  }

  /** id가 없으면 어떤 항목이든 중단한다. 진행 중인 장면 연결은 건드리지 않는다. */
  function cancelUpload(id?: number) {
    const current = active.current;
    if (current?.itemId !== undefined && (id === undefined || current.itemId === id)) current.controller.abort();
  }

  async function confirm(pairs: Pair[], done: (item: Candidate) => void) {
    if (!query.data || query.isFetching || query.error || active.current || !pairs.length) return;
    const controller = new AbortController();
    active.current = { controller };
    const { signal } = controller;
    const csrf = csrfFor(signal);
    setBusy(true);
    setNotice('');
    const fail = (id: number, reason: string) => setErrors(old => ({ ...old, [id]: reason }));
    try {
      csrf();
      const channelId = await currentChannel(signal);
      let status = await getSceneVideos(revisionId, signal);
      signal.throwIfAborted();
      client.setQueryData(queryKey, status);
      // 음성 방식만 바뀌면 ETag 는 그대로다. 받을 값이 달라지므로 다시 확인하게 한다.
      if (query.data.etag !== status.etag || usesClipVoice(query.data) !== usesClipVoice(status)) {
        setNotice('연결 상태가 변경되었습니다. 새 배치를 확인하고 다시 연결하세요.');
        return;
      }
      const videos = await knownVideos(channelId, signal);
      for (const { file: item, scene } of pairs) {
        const { media, tool, watermark, id } = item;
        const problem = mediaProblem(media, scene);
        // 카드가 지금 배치된 장면 기준으로 이미 알린다. 저장하면 배치를 바꾼 뒤에도 이전 장면의 길이가 남는다.
        if (media && problem) continue;
        if (!isEmpty(status, scene) || !media || problem || !tool || watermark === undefined) {
          fail(id, problem ?? '빈 장면과 제작 도구, 워터마크를 확인하세요.');
          continue;
        }
        const voice = usesClipVoice(status) ? voiceFor(item, scene) : undefined;
        if (usesClipVoice(status) && !voice) {
          fail(id, '영상의 목소리를 듣고 확인 결과를 고르세요.');
          continue;
        }
        let input: VideoInput | undefined;
        try {
          csrf();
          const asset = await store(item.file, media.durationMs, channelId, videos, csrf, signal);
          mark(id, { state: 'done' });
          if (!asset.durationMs || asset.durationMs < scene.durationMs) {
            fail(id, '등록된 영상이 장면보다 짧습니다.');
            continue;
          }
          if (status.scenes.some(row => row.video?.assetId === asset.assetId)) {
            fail(id, '같은 영상이 이미 대본에 연결되어 있습니다.');
            continue;
          }
          input = { ...media, assetId: asset.assetId, tool, visibleWatermark: watermark, ...(voice && voiceFields(voice)) };
          status = await linkSceneVideo(status, scene.sceneId, input, csrf(), signal);
          signal.throwIfAborted();
          if (!matchesLink(status, scene, input)) throw new ApiError(200, null);
          client.setQueryData(queryKey, status);
          done(item);
        } catch (error) {
          if (signal.aborted) return;
          // 멈춘 대기열의 항목은 여기서 처음 올린다. 실패하면 대기열이 재개돼도 스스로 다시 올리지 않는다.
          if (!input && item.auto) mark(id, { state: 'failed', reason: message(error) });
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
        await recheckAccess(error);
      }
    } finally {
      active.current = null;
      if (!signal.aborted) setBusy(false);
    }
  }
  return { query, busy, confirm, errors, notice, upload, cancelUpload, uploaded, paused };
}
