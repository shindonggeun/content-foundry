'use client';

import { useInfiniteQuery, useMutation, useQueryClient } from '@tanstack/react-query';
import { useEffect, useState } from 'react';
import { channelName } from '@/api/channel-names';
import { listArchivedChannels, setChannelArchived } from '@/api/channels';
import { setContentArchived } from '@/api/contents';
import { useSession } from '@/session/auth-gate';
import { currentCsrfToken } from '@/session/session';
import { ErrorNotice } from './error-notice';
import { button, primaryButton } from './styles';
import { useChannels } from './use-channels';

export function useArchivedChannels(enabled: boolean) {
  const { user } = useSession();
  return useInfiniteQuery({
    queryKey: ['archived-channels', user.userId],
    queryFn: ({ pageParam, signal }) => listArchivedChannels(pageParam, signal),
    initialPageParam: null as string | null,
    getNextPageParam: (page) => page.nextCursor,
    enabled,
  });
}

function useChannelMatch(list: ReturnType<typeof useChannels>, id: string, enabled: boolean) {
  const { data, error, hasNextPage, fetchNextPage, isPending, isFetching } = list;
  const match = data?.pages.flatMap(page => page.items).find(item => item.channelId === id);
  const more = enabled && !match && hasNextPage && !error;
  useEffect(() => {
    if (more && !isFetching) void fetchNextPage({ cancelRefetch: false });
  }, [more, isFetching, fetchNextPage]);
  return { match: error ? undefined : match, loading: enabled && (isPending || more) };
}

export function useChannelArchiveState(channelId: string) {
  const active = useChannelMatch(useChannels(), channelId, !!channelId);
  const search = !!channelId && !active.loading && !active.match;
  const stored = useChannelMatch(useArchivedChannels(search), channelId, search);
  const loading = active.loading || stored.loading;
  const match = active.match ?? (search ? stored.match : undefined);
  return {
    archived: !!active.match?.archivedAt || (search && !!stored.match),
    loading,
    unknown: !loading && !match,
    name: match && channelName(match),
  };
}

type ArchiveProps = {
  kind: '채널' | '콘텐츠';
  id: string;
  archived: boolean;
  onSuccess: (archived: boolean) => void;
};

export function ArchiveAction({ kind, id, archived, onSuccess }: ArchiveProps) {
  const client = useQueryClient();
  const [confirming, setConfirming] = useState(false);
  const change = useMutation({
    mutationFn: (next: boolean) => {
      const update = kind === '채널' ? setChannelArchived : setContentArchived;
      return update(id, next, currentCsrfToken(client));
    },
    onSuccess: (_, next) => {
      setConfirming(false);
      onSuccess(next);
    },
  });

  return (
    <div className="mt-2 flex flex-col gap-2 wrap-anywhere">
      {archived ? (
        <button type="button" className={button} disabled={change.isPending} onClick={() => change.mutate(false)}>
          {kind} 복원
        </button>
      ) : confirming ? (
        <div className="flex flex-col gap-3 rounded-xl bg-surface p-4">
          <p>{kind === '채널' ? '채널을' : '콘텐츠를'} 보관하면 목록에서 숨겨지고 조회만 할 수 있습니다. 새 작업, 재시도, 대화, 대본 추가와 승인이 중단됩니다.</p>
          {kind === '채널' && <p>콘텐츠 생성, 파일 업로드와 예약 소재 수집도 중단됩니다. 채널을 복원해도 따로 보관한 콘텐츠는 그대로 남습니다.</p>}
          <p>진행 중인 작업은 완료하거나 취소하고, 미확정 외부 요청은 처리 결과를 대조하세요. {kind === '채널' ? '답변 수신이나 파일 업로드가' : '답변 수신이'} 끝나기 전에도 보관이 제한됩니다.</p>
          <p>기존 대본, 승인 기록과 파일은 유지되며 언제든 복원할 수 있습니다.</p>
          <div className="flex flex-wrap gap-2">
            <button type="button" className={primaryButton} disabled={change.isPending} onClick={() => change.mutate(true)}>
              보관 확인
            </button>
            <button type="button" className={button} disabled={change.isPending} onClick={() => {
              change.reset();
              setConfirming(false);
            }}>취소</button>
          </div>
        </div>
      ) : (
        <button type="button" className={button} onClick={() => setConfirming(true)}>{kind} 보관</button>
      )}
      {change.error && (
        <ErrorNotice error={change.error}>
          {change.error.status === 409 && <p>진행 중인 작업과 외부 요청의 결과를 확인하고, {kind === '채널' ? '답변 수신이나 파일 업로드가' : '답변 수신이'} 끝난 뒤 다시 시도하세요.</p>}
          {change.error.status === 403 && <p>{kind === '채널' ? '채널 소유자' : '편집자 또는 채널 소유자'}에게 요청하세요.</p>}
          {change.error.outcomeUnknown && <p>목록을 새로고침해 처리 결과를 확인하세요.</p>}
        </ErrorNotice>
      )}
    </div>
  );
}
