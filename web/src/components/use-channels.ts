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
