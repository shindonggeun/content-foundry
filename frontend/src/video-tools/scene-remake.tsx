import { useMutation, useQueryClient } from '@tanstack/react-query';
import { useEffect, useRef } from 'react';
import { ApiError } from '@/api/client';
import type { Scene } from '@/api/contents';
import { linkSceneVideo, unlinkSceneVideo, type VideoInput, type VideoStatus } from '@/api/scene-video-links';
import { alertBox } from '@/components/styles';
import { currentCsrfToken, currentUserId, recheckSession } from '@/session/session';
import { sameVoice, voiceFields, type Voice } from '@/video-import/voice-check';
import { linksKey, sceneProgress, type GuideData } from './guide-data';

type Change = {
  scene: Scene;
  status: VideoStatus;
  /** 있으면 연결을 풀지 않고 이 영상의 목소리 확인만 저장한다. */
  listened?: { video: VideoInput; voice: Voice };
};
type Result = { sceneId: string; done: boolean; message: string; /** 목소리 확인으로 보낸 값. 없으면 다시 만들기다. */ heard?: VideoInput };
type Options = {
  userId: string;
  revision: GuideData['revision'];
  /** 연결 상태를 새로 읽는다. 읽지 못하면 null 이다. */
  reread: () => Promise<ReturnType<typeof sceneProgress>>;
  reloadGuide: () => void;
};

function failureMessage({ status, code, outcomeUnknown, message }: ApiError) {
  if (code === 'CSRF_TOKEN_INVALID') return '로그인 정보가 바뀌었습니다. 다시 누르세요.';
  if (status === 401) return '로그인 세션을 확인하세요.';
  if (status === 403) return '채널 편집 권한을 확인하세요.';
  if (status === 404) return '현재 대본에서 장면을 찾을 수 없습니다. 최신 대본을 확인하세요.';
  if (code === 'VERSION_CONFLICT') return '다른 곳에서 연결을 먼저 바꿨습니다. 새로 읽은 영상을 확인하고 다시 누르세요.';
  if (code === 'CONTENT_STATE_CONFLICT') return '지금 콘텐츠 상태에서는 영상을 바꿀 수 없습니다. 콘텐츠 화면에서 상태를 확인하세요.';
  if (outcomeUnknown) return '처리 결과를 확인하지 못했습니다. 새로 읽은 영상을 확인하고 다시 누르세요.';
  return message;
}

const VOICE_SAVED: Record<Voice, string> = {
  checked: '목소리를 확인했습니다. 완성 영상에 이 목소리를 넣습니다.',
  sound: '소리가 있다고 저장했습니다. 내레이션과 같은지 들어 본 뒤 확인하세요.',
  none: '소리가 없는 영상입니다. 내레이션을 읽는 영상으로 다시 만드세요. 그때까지 목소리를 확인할 장면으로 남습니다.',
};

const matches = (video: VideoInput | null | undefined, heard: VideoInput) =>
  video?.assetId === heard.assetId && sameVoice(video, heard);

const version = ({ etag }: VideoStatus) => Number(etag.slice(1, -1));

export function useSceneVideoChange({ userId, revision, reread, reloadGuide }: Options) {
  const client = useQueryClient();
  const queryKey = linksKey(userId, revision.contentId, revision.revisionId);
  return useMutation({
    mutationFn: async ({ scene, status, listened }: Change): Promise<Result> => {
      const { sceneId, seq } = scene;
      // 응답의 연결 정보에는 요청으로 보낼 수 없는 값이 있어 보낼 값만 고른다.
      const input = listened && {
        assetId: listened.video.assetId, tool: listened.video.tool, visibleWatermark: listened.video.visibleWatermark,
        width: listened.video.width, height: listened.video.height, durationMs: listened.video.durationMs,
        ...voiceFields(listened.voice),
      };
      const done = {
        sceneId, heard: input, done: true,
        message: listened ? `장면 ${seq} · ${VOICE_SAVED[listened.voice]}` : `장면 ${seq}의 영상 연결을 풀어 남은 장면에 넣었습니다. 프롬프트를 고쳐 다시 만들고 파일을 올리세요.`,
      };
      const applied = (progress: ReturnType<typeof sceneProgress>) => {
        const video = progress?.byId.get(sceneId)?.video;
        return input ? matches(video, input) : video === null;
      };
      const failed = (reason: string) => ({ sceneId, heard: input, done: false, message: `장면 ${seq} · ${reason}` });
      try {
        const csrfToken = currentCsrfToken(client);
        if (!csrfToken || currentUserId(client) !== userId) throw new ApiError(401, null);
        const next = input
          ? await linkSceneVideo(status, sceneId, input, csrfToken, new AbortController().signal)
          : await unlinkSceneVideo(status, sceneId, csrfToken);
        if (!applied(sceneProgress(revision, next))) throw new ApiError(200, null);
        // 보내는 동안 시작한 조회가 바꾸기 전 상태로 덮지 않게 한다.
        await client.cancelQueries({ queryKey, exact: true });
        // 응답이 늦는 사이 다른 연결을 읽었으면 그 상태를 지킨다.
        client.setQueryData<VideoStatus>(queryKey, old => old && version(old) > version(next) ? old : next);
        return done;
      } catch (failure) {
        const error = failure as ApiError;
        await recheckSession(client, error);
        if (error.status === 401 || error.status === 403) return failed(failureMessage(error));
        const latest = await reread();
        if (error.status === 404 || error.status === 409) reloadGuide();
        // 응답만 잃었거나 다른 곳에서 먼저 같은 상태로 바꿨다.
        if ((error.outcomeUnknown || error.code === 'VERSION_CONFLICT') && applied(latest)) return done;
        if (!latest && error.status !== 404 && error.code !== 'CONTENT_STATE_CONFLICT') {
          return failed('현재 연결 상태를 읽지 못했습니다. 최신 상태를 불러온 뒤 확인하세요.');
        }
        return failed(failureMessage(error));
      }
    },
  });
}

/** 결과를 알리고, 버튼이 사라지거나 비활성이 되어 잃은 포커스를 장면 제목으로 옮긴다. */
export function SceneVideoChangeResult({ result, sceneId, video, voiced, headingId }: {
  /** 지금 연결. 빈 장면은 null, 연결 상태를 모르면 undefined 다. */
  result?: Result; sceneId: string; video: VideoInput | null | undefined; voiced: boolean; headingId: string;
}) {
  const handled = useRef<Result>(undefined);
  useEffect(() => {
    if (!result || handled.current === result) return;
    handled.current = result;
    const active = document.activeElement;
    if (result.sceneId === sceneId && (!active || active === document.body || active.matches(':disabled'))) {
      document.getElementById(headingId)?.focus();
    }
  }, [result, sceneId, headingId]);

  if (!result || result.sceneId !== sceneId) return null;
  // 완료 안내는 저장한 상태가 그대로일 때만, 실패 안내는 장면이 빈 것을 확인하기 전까지만 보인다.
  const current = !result.done ? video !== null
    : result.heard ? voiced && matches(video, result.heard) : video === null;
  if (!current) return null;
  return result.done ? <p role="status">{result.message}</p>
    : <p role="alert" className={alertBox}>{result.message}</p>;
}
