import { useInfiniteQuery, useQuery } from '@tanstack/react-query';
import Link from 'next/link';
import { useState } from 'react';
import { ApiError } from '@/api/client';
import { getContent, listContents, type Conversation, type Message, type ResearchDraftSaved } from '@/api/conversations';
import { denied } from '@/api/jobs';
import { listCandidates } from '@/api/topics';
import { ErrorNotice } from '@/components/error-notice';
import { button, input, primaryButton, section, sectionHeading } from '@/components/styles';
import { useSession } from '@/session/auth-gate';
import { useResearchSaves } from './research-saves';
import { isStreaming } from './thread';

type Props = {
  conversation: Conversation;
  answer?: Message;
  /** 사람이 직접 고르거나 가져온 답변인가. */
  picked: boolean;
  busy: boolean;
};

export function SaveResearch({ conversation, answer, picked, busy }: Props) {
  const { channelId, contentId, conversationId } = conversation;
  const { user } = useSession();
  const [chosen, choose] = useState('');
  // 사람이 저장할 것으로 알고 있는 답변
  const [seen, setSeen] = useState('');
  const saves = useResearchSaves(conversationId);
  const linked = useQuery({
    queryKey: ['content', user.userId, contentId],
    queryFn: ({ signal }) => getContent(contentId!, signal),
    enabled: contentId !== null,
  });
  const contents = useInfiniteQuery({
    queryKey: ['contents', user.userId, channelId],
    queryFn: ({ pageParam, signal }) => listContents(channelId, pageParam, signal),
    initialPageParam: null as string | null,
    getNextPageParam: last => last.nextCursor,
    enabled: contentId === null,
  });
  const candidates = useInfiniteQuery({
    queryKey: ['ideas', user.userId, channelId, 'list', 'SELECTED'],
    queryFn: ({ pageParam, signal }) => listCandidates(channelId, 'SELECTED', pageParam, signal),
    initialPageParam: null as string | null,
    getNextPageParam: last => last.nextCursor,
    enabled: contentId === null,
  });
  const topics = new Map<string, string>();
  if (contentId === null) {
    if (!denied(contents.error)) {
      for (const item of contents.data?.pages.flatMap(page => page.items) ?? []) {
        if (item.channelId === channelId && !topics.has(item.topic.topicId)) topics.set(item.topic.topicId, item.topic.title);
      }
    }
    if (!denied(candidates.error)) {
      for (const item of candidates.data?.pages.flatMap(page => page.items) ?? []) {
        if (item.channelId === channelId && item.status === 'SELECTED' && item.topicId && !topics.has(item.topicId)) {
          topics.set(item.topicId, item.question);
        }
      }
    }
  }
  const content = !denied(linked.error) && linked.data?.channelId === channelId && linked.data.contentId === contentId
    ? linked.data : undefined;
  const topicId = contentId === null ? (topics.has(chosen) ? chosen : '') : content?.topic.topicId ?? '';
  const body = answer && !isStreaming(answer) && topicId ? { messageId: answer.messageId, topicId } : null;
  // 답변을 고르지 않으면 가장 최근 답변이 대상이라 재조회만으로 바뀔 수 있다
  if (body && seen !== body.messageId && (picked || !seen)) setSeen(body.messageId);
  const changed = !!body && !picked && !!seen && seen !== body.messageId;
  const state = body ? saves.of(body) : undefined;
  const saved = state?.saved;
  const error = state?.error;
  const linkTo = (result: ResearchDraftSaved) => `/topics/research?${new URLSearchParams({
    id: result.topicId, revision: String(result.researchRevision), ...(contentId && { content: contentId }),
  })}`;

  return (
    <section className={section} aria-labelledby="save-research">
      <h2 id="save-research" className={sectionHeading}>조사 회차로 저장</h2>
      <p>고른 답변의 주장과 근거를 주제의 새 조사 회차로 저장합니다. 답변은 ‘조사한 주장과 근거’ 형식이어야 합니다.</p>
      <ul className="list-disc space-y-1 pl-5 text-sm text-muted">
        <li>이 대화에서 GPT가 실제로 읽은 원문의 인용만 저장됩니다.</li>
        <li>새 회차에는 이 답변의 주장만 들어갑니다. 이전 회차에만 있던 주장은 옮겨지지 않습니다.</li>
        <li>새 근거는 사람이 검토하기 전이라 확인된 사실이 아닙니다.</li>
        <li>주제에 지금 유효한 근거 승인이 있으면 무효가 됩니다. 새 회차는 따로 검토하고 승인해야 합니다.</li>
        <li>승인이나 다른 작업은 시작되지 않습니다.</li>
      </ul>
      {contentId !== null ? <>
        {linked.isPending && <p role="status">연결된 주제를 확인하고 있습니다.</p>}
        {linked.error && <ErrorNotice error={linked.error}>
          <button type="button" className={button} disabled={linked.isFetching} onClick={() => void linked.refetch()}>주제 다시 확인</button>
        </ErrorNotice>}
        {content && <p className="wrap-anywhere">저장할 주제 · <strong>{content.topic.title}</strong></p>}
        {linked.data && !linked.error && !content && <p role="alert">연결된 콘텐츠의 주제를 확인할 수 없습니다.</p>}
      </> : <>
        {topics.size > 0 && <label>저장할 주제
          <select className={input} value={topicId} disabled={saves.pending} onChange={event => choose(event.target.value)}>
            <option value="">주제 선택</option>
            {[...topics].map(([id, title]) => <option key={id} value={id}>{title}</option>)}
          </select>
        </label>}
        {(contents.isPending || candidates.isPending) && <p role="status">주제를 불러오는 중입니다.</p>}
        {contents.error && <ErrorNotice error={contents.error}>
          <button type="button" className={button} disabled={contents.isFetching} onClick={() => void contents.refetch()}>콘텐츠 주제 다시 불러오기</button>
        </ErrorNotice>}
        {candidates.error && <ErrorNotice error={candidates.error}>
          <button type="button" className={button} disabled={candidates.isFetching} onClick={() => void candidates.refetch()}>선택한 소재 다시 불러오기</button>
        </ErrorNotice>}
        {contents.hasNextPage && !contents.error && <button type="button" className={button} disabled={contents.isFetching}
          onClick={() => void contents.fetchNextPage()}>콘텐츠 주제 더 보기</button>}
        {candidates.hasNextPage && !candidates.error && <button type="button" className={button} disabled={candidates.isFetching}
          onClick={() => void candidates.fetchNextPage()}>선택한 소재 더 보기</button>}
        {topics.size === 0 && contents.isSuccess && candidates.isSuccess && !contents.hasNextPage && !candidates.hasNextPage && <>
          <p>고를 주제가 없습니다. 아이디어 노트에서 소재를 선택하면 주제가 만들어집니다.</p>
          <Link className={button} href={`/ideas?id=${channelId}`}>아이디어 노트로 이동</Link>
        </>}
      </>}
      {answer && <p className="wrap-anywhere">저장할 답변 · {answer.seq}번째 메시지 · {answer.text.slice(0, 48)}</p>}
      {changed && <div role="alert" className="flex flex-col items-start gap-3">
        <p>새 답변이 들어와 저장할 답변이 바뀌었습니다. 위의 답변을 확인하세요.</p>
        <button type="button" className={button} onClick={() => setSeen(body.messageId)}>이 답변으로 계속</button>
      </div>}
      <button type="button" className={primaryButton} disabled={!body || busy || saves.pending || !!saved || changed}
        onClick={() => body && saves.save(body)}>{state?.saving ? '저장 중…' : '조사 회차로 저장'}</button>
      {saves.pending && !state?.saving && <p role="status">앞서 누른 저장이 끝나기를 기다리고 있습니다.</p>}
      {error && <ErrorNotice error={readable(error)}>
        {error.outcomeUnknown && <p>다시 눌러도 회차는 하나만 만들어집니다.</p>}
        {error.code === 'ANSWER_IN_PROGRESS' && <p>답변이 끝난 뒤 다시 저장하세요.</p>}
        {error.code === 'CHANNEL_ACCESS_DENIED' && <p>조사 회차는 이 채널의 EDITOR 이상만 저장할 수 있습니다. 채널 관리자에게 편집 권한을 요청하세요.</p>}
      </ErrorNotice>}
      {state?.mismatched && <p role="alert">응답의 주제가 고른 주제와 달라 저장 결과를 확인할 수 없습니다.</p>}
      {saved && <>
        <div role="status" className="flex flex-col gap-4">
          <p>조사 회차 {saved.researchRevision} 저장 · 주장 {saved.claimCount}개 · 근거 {saved.evidenceCount}개</p>
          {saved.carriedEvidenceCount > 0 && <p className="rounded-lg bg-danger-soft p-4 font-semibold">
            답변에 없던 이전 반박 근거 {saved.carriedEvidenceCount}개를 이어 붙였습니다.
          </p>}
        </div>
        <Link className={button} href={linkTo(saved)}>근거 확인</Link>
      </>}
      {!saved && saves.last && <p>이 대화에서 앞서 저장한 결과 · <Link className="inline-flex min-h-11 items-center underline"
        href={linkTo(saves.last)}>조사 회차 {saves.last.researchRevision}</Link></p>}
    </section>
  );
}

/** 공용 오류 상자는 path 를 그대로 보이므로 위치만 사람이 알아볼 말로 바꿔 넘긴다. */
function readable(error: ApiError): ApiError {
  if (error.code === null || error.traceId === null || error.details.length === 0) return error;
  return new ApiError(error.status, {
    code: error.code, message: error.message, traceId: error.traceId,
    details: error.details.map(({ path, reason }) => ({ path: placeOf(path), reason })),
  }, error.retryAfterSeconds);
}

const FIELDS = new Map([
  ['statement', '문장'], ['scope', '범위'], ['type', '유형'], ['url', '원문 주소'], ['quote', '인용'], ['relation', '관계'],
]);

function placeOf(path: string): string {
  if (path === '/topicId') return '저장할 주제';
  if (path === '/messageId') return '저장할 답변';
  if (path === '/answer') return '답변 전체';
  if (path === '/answer/claims') return '주장 목록';
  const at = /^\/answer\/claims\/(\d+)(?:\/evidence\/(\d+))?(?:\/([^/]+))?$/.exec(path);
  if (!at) return path;
  const [, claim, evidence, field] = at;
  return [
    `주장 ${Number(claim) + 1}`,
    evidence && `근거 ${Number(evidence) + 1}`,
    field && (field === 'evidence' && !evidence ? '근거 목록' : FIELDS.get(field) ?? field),
  ].filter(Boolean).join(' · ');
}
