import { useMutation, useQueryClient } from '@tanstack/react-query';
import { useEffect, useRef } from 'react';
import { ApiError } from '@/api/client';
import type { Scene } from '@/api/contents';
import { unlinkSceneVideo, type VideoStatus } from '@/api/scene-video-links';
import { alertBox } from '@/components/styles';
import { currentCsrfToken, currentUserId, recheckSession } from '@/session/session';
import { linksKey, sceneProgress, type GuideData } from './guide-data';

type Remake = { scene: Scene; status: VideoStatus };
type Result = { sceneId: string; done: boolean; message: string };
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

const version = ({ etag }: VideoStatus) => Number(etag.slice(1, -1));

export function useSceneRemake({ userId, revision, reread, reloadGuide }: Options) {
  const client = useQueryClient();
  const queryKey = linksKey(userId, revision.contentId, revision.revisionId);
  return useMutation({
    mutationFn: async ({ scene, status }: Remake): Promise<Result> => {
      const { sceneId, seq } = scene;
      const done = {
        sceneId, done: true,
        message: `장면 ${seq}의 영상 연결을 풀어 남은 장면에 넣었습니다. 프롬프트를 고쳐 다시 만들고 파일을 올리세요.`,
      };
      const isEmpty = (progress: ReturnType<typeof sceneProgress>) => progress?.byId.get(sceneId)?.video === null;
      const failed = (reason: string) => ({ sceneId, done: false, message: `장면 ${seq} · ${reason}` });
      try {
        const csrfToken = currentCsrfToken(client);
        if (!csrfToken || currentUserId(client) !== userId) throw new ApiError(401, null);
        const next = await unlinkSceneVideo(status, sceneId, csrfToken);
        if (!isEmpty(sceneProgress(revision, next))) throw new ApiError(200, null);
        // 보내는 동안 시작한 조회가 풀기 전 상태로 덮지 않게 한다.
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
        // 응답만 잃었거나 다른 곳에서 먼저 풀었다.
        if ((error.outcomeUnknown || error.code === 'VERSION_CONFLICT') && isEmpty(latest)) return done;
        if (!latest && error.status !== 404 && error.code !== 'CONTENT_STATE_CONFLICT') {
          return failed('현재 연결 상태를 읽지 못했습니다. 최신 상태를 불러온 뒤 확인하세요.');
        }
        return failed(failureMessage(error));
      }
    },
  });
}

/** 결과를 알리고, 버튼이 사라지거나 비활성이 되어 잃은 포커스를 장면 제목으로 옮긴다. */
export function RemakeResult({ result, sceneId, empty, headingId }: {
  result?: Result; sceneId: string; empty: boolean; headingId: string;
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

  // 완료 안내는 다시 연결한 뒤에, 실패 안내는 장면이 빈 것을 확인한 뒤에 남기지 않는다.
  if (!result || result.sceneId !== sceneId || result.done !== empty) return null;
  return result.done ? <p role="status">{result.message}</p>
    : <p role="alert" className={alertBox}>{result.message}</p>;
}
