import type { Revision, Topic } from '@/api/contents';
import type { Content } from '@/api/conversations';
import { CONTENT_ID } from './conversation-helpers';
import { CHANNEL_ID } from './helpers';

export { CONTENT_ID };
export const TOPIC_ID = '2f3e4d5c-3333-4444-8555-aaaabbbbcccc';
const AT = '2026-10-01T03:04:05.123456Z';

export const topic = (values: Partial<Topic> = {}): Topic => ({
  topicId: TOPIC_ID,
  channelId: CHANNEL_ID,
  title: '한글은 누가 만들었나',
  brief: null,
  status: 'TRIAGED',
  createdAt: AT,
  ...values,
});

export const content = (title: string, values: Partial<Content> = {}): Content => ({
  contentId: CONTENT_ID,
  channelId: CHANNEL_ID,
  topic: { topicId: TOPIC_ID, title },
  state: 'DRAFT',
  version: 1,
  currentRevision: null,
  createdAt: AT,
  updatedAt: AT,
  ...values,
});

const summary = {
  revisionId: '8c7b6a59-4444-4555-8666-ddddeeeeffff',
  revisionNo: 3,
  title: '한글의 탄생',
  sceneCount: 2,
  contentHash: 'b'.repeat(64),
  createdAt: '2026-10-03T03:04:05.123456Z',
};
export const withScript = (title: string, values: Partial<Content> = {}) => content(title, { currentRevision: summary, ...values });

export const revision = (): Revision => ({
  ...summary,
  contentId: CONTENT_ID,
  scriptSubjectHash: 'c'.repeat(64),
  scenes: [
    { sceneId: 'scene-1', seq: 1, durationMs: 4500, narration: '첫 줄\n둘째 줄', caption: '<b>1443년</b>', imagePrompt: '궁궐', videoPrompt: null },
    { sceneId: 'scene-2', seq: 2, durationMs: 6000, narration: '백성을 위해', caption: '세종', imagePrompt: null, videoPrompt: null },
  ],
});
