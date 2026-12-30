'use client';

import { useQuery } from '@tanstack/react-query';
import Link from 'next/link';
import { useSearchParams } from 'next/navigation';
import { Suspense } from 'react';
import { getContent, type Content } from '@/api/conversations';
import { UUID } from '@/components/asset-view';
import { useContentArchive } from '@/components/content-archive';
import { ContentView } from '@/components/content-view';
import { primaryButton } from '@/components/styles';
import { editPolicy } from '@/contents/revisions';
import { useSession } from '@/session/auth-gate';

export default function ContentPage() {
  return <Suspense>
    <ScriptEntry />
    <ContentView />
  </Suspense>;
}

function ScriptEntry() {
  const contentId = useSearchParams()?.get('id') ?? '';
  const { user } = useSession();
  const query = useQuery({
    // ContentView verifies and refreshes this resource for the active user.
    queryKey: ['content', user.userId, contentId],
    queryFn: ({ signal }) => getContent(contentId, signal),
    enabled: false,
  });
  const content = query.data;
  if (!UUID.test(contentId) || content?.contentId !== contentId || !UUID.test(content.channelId) ||
      !query.isFetchedAfterMount || query.error || editPolicy(content.state) === 'readonly') return null;
  return <ActiveScriptEntry key={content.contentId} content={content} />;
}

function ActiveScriptEntry({ content }: { content: Content }) {
  const archive = useContentArchive(content);
  if (archive.readOnly) return null;
  return <Link className={primaryButton} href={`/scripts?id=${content.contentId}&channel=${content.channelId}`}>
    대본 쓰기
  </Link>;
}
