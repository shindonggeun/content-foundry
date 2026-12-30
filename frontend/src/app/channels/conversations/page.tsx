import { ChannelWriteGuard, ContentWriteGuard } from '@/components/content-archive';
import { Suspense } from 'react';
import { ConversationWorkspace } from '@/components/conversation-workspace';

export default function ChannelConversationsPage() {
  return (
    <Suspense>
      <ChannelWriteGuard><ContentWriteGuard><ConversationWorkspace /></ContentWriteGuard></ChannelWriteGuard>
    </Suspense>
  );
}
