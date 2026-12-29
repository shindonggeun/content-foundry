import { Suspense } from 'react';
import { ConversationWorkspace } from '@/components/conversation-workspace';

export default function ChannelConversationsPage() {
  return (
    <Suspense>
      <ConversationWorkspace />
    </Suspense>
  );
}
