'use client';

import { useQuery } from '@tanstack/react-query';
import { useSearchParams } from 'next/navigation';
import { UUID } from '@/components/asset-view';
import { useSession } from '@/session/auth-gate';
import { VideoFileSelection } from '@/video-import/file-selection';
import { loadGuide } from '@/video-tools/guide-data';

export function CurrentRevisionVideoImport() {
  const contentId = useSearchParams()?.get('id') ?? '';
  const { user } = useSession();
  const guide = useQuery({
    // SceneVideoGuide owns the fetch and refresh. This observer reads its result.
    queryKey: ['scene-video-guide', user.userId, contentId],
    queryFn: ({ signal }) => loadGuide(contentId, signal),
    enabled: false,
  });
  const status = guide.error?.status;
  if (!UUID.test(contentId) || !guide.isFetchedAfterMount || !guide.data ||
      status === 401 || status === 403 || status === 404) return null;

  const { revision } = guide.data;
  return <VideoFileSelection
    key={`${user.userId}:${contentId}:${revision.revisionId}`}
    userId={user.userId}
    contentId={contentId}
    revisionId={revision.revisionId}
    revisionNo={revision.revisionNo}
    scenes={revision.scenes}
    refreshFailed={!!guide.error}
  />;
}
