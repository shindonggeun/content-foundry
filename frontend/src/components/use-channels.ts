import { useInfiniteQuery } from '@tanstack/react-query';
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

/** 채널 이름. 목록에 없으면 ID 이고, 읽는 동안은 비어 있다. */
export function useSlug(channelId: string): string {
  const { data, isPending } = useChannels();
  const slug = data?.pages.flatMap(({ items }) => items).find((channel) => channel.channelId === channelId)?.slug;
  return slug ?? (isPending ? '' : channelId);
}
