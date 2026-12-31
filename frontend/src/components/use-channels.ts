import { useInfiniteQuery } from '@tanstack/react-query';
import { useEffect } from 'react';
import { channelName } from '@/api/channel-names';
import { listChannels } from '@/api/client';
import { useSession } from '@/session/auth-gate';

export function useChannels() {
  const { user } = useSession();
  return useInfiniteQuery({
    queryKey: ['channels', user.userId],
    queryFn: ({ pageParam, signal }) => listChannels(pageParam, signal),
    initialPageParam: null as string | null,
    getNextPageParam: (last) => last.nextCursor,
  });
}

export function useChannel(channelId: string) {
  const { data, error, fetchNextPage, hasNextPage, isFetching, isPending } = useChannels();
  const channel = data?.pages.flatMap(({ items }) => items).find((item) => item.channelId === channelId);
  const hasMore = !channel && hasNextPage && !error;

  useEffect(() => {
    if (hasMore && !isFetching) void fetchNextPage({ cancelRefetch: false });
  }, [fetchNextPage, hasMore, isFetching]);

  return { channel, loading: isPending || hasMore };
}

/**
 * 목록이 알려 준 내 역할로는 권리를 기록할 수 없다. 버튼을 감추는 데만 쓴다. 이전 API 라 값이 없거나, 목록을 아직 읽지
 * 못했거나, 다시 읽다 실패했으면 모르는 것이라 감추지 않고 서버의 답을 따른다.
 */
export function useRightsRole(channelId: string) {
  const { error, isFetching, refetch } = useChannels();
  const role = useChannel(channelId).channel?.myRole;
  return { cannotRecord: !error && (role === 'VIEWER' || role === 'EDITOR'), isFetching, refetch };
}

/** 채널 목록을 읽는 동안은 비워 두고, 목록에 없으면 대체 이름을 보인다. */
export function useChannelName(channelId: string, fallback = channelId): string {
  const { channel, loading } = useChannel(channelId);
  return channel ? channelName(channel) : loading ? '' : fallback;
}
