'use client';

import { useQuery, useQueryClient } from '@tanstack/react-query';
import { useEffect, useId, useRef, useState, type Dispatch, type RefObject, type SetStateAction } from 'react';
import { newKey, postJson, request, type ApiError } from '@/api/client';
import { getRevision, type ContentState, type Revision } from '@/api/contents';
import { getContent, getScriptDecisions, type Content } from '@/api/conversations';
import type { components } from '@/api/schema.gen';
import { ConfirmedAction } from '@/components/confirmed-action';
import { ErrorNotice } from '@/components/error-notice';
import { localTime } from '@/components/file-parts';
import { recoverFocus } from '@/components/focus';
import { section, sectionHeading } from '@/components/styles';
import { STATES } from '@/contents/states';
import { useSession } from '@/session/auth-gate';
import { UNLINKED_NOTICE } from './approval-context';
import { readNow } from './script-review';

/** 콘텐츠를 다시 읽는 사이 구역이 새로 생겨도 이을 것. 위 화면이 갖는다. */
export type RequestMemory = {
  /** 확인을 열었거나 보낸 것. from 은 그때의 대상이고 seen 은 바뀐 뒤 처음 본 대상이다. 또 바뀌면 지난 일이라 알리지 않는다. */
  last: { step: 'opened' | 'lost' | 'done'; from: string; seen: string | null } | null;
  /** 같은 대상을 다시 보낼 때 쓰는 키. */
  sent: { target: string; key: string } | null;
  /** 응답이 역할을 주지 않아 거절된 뒤에야 안다. */
  forbidden: boolean;
};
export const NOT_REQUESTED: RequestMemory = { last: null, sent: null, forbidden: false };

// ContentState.afterReviewRequest 와 같다. 이미 기다리는 상태는 요청할 것이 없다. 서버가 다시 검사한다
const REQUESTABLE: ContentState[] = ['DRAFT', 'RESEARCH_READY', 'CLAIMS_VERIFIED', 'SCRIPT_READY'];

/** 사람이 본 콘텐츠와 대본. 하나라도 달라지면 앞의 확인으로 보내지 않는다. */
const targetOf = ({ version, state, archivedAt, currentRevision }: Content, hash: string) =>
  JSON.stringify([version, state, archivedAt ?? null, currentRevision?.revisionId, hash]);

/** 앞에서 한 일이 어떻게 됐는지. 말할 것이 없으면 null 이다. */
function resultOf({ last }: RequestMemory, target: string, { state, archivedAt }: Content) {
  if (!last || (last.seen && last.seen !== target)) return null;
  const { step } = last;
  if (last.from === target) return step === 'done' ? '대본 검수를 요청했습니다. 콘텐츠를 다시 읽고 있습니다.' : null;
  const waiting = state === 'AWAITING_SCRIPT_REVIEW' && !archivedAt;
  const now = `지금 상태는 ‘${archivedAt ? '보관됨' : STATES[state].name}’입니다.`;
  if (step === 'done') {
    return waiting
      ? '대본 검수를 요청했습니다. 아직 승인되지 않았습니다. 검수하는 사람이 대본을 확인하고 승인하거나 반려합니다.'
      : `대본 검수를 요청했지만 그 뒤 콘텐츠가 바뀌었습니다. ${now}`;
  }
  if (step === 'lost') {
    return waiting
      ? '응답을 받지 못했지만 다시 읽어 보니 콘텐츠가 대본 검수를 기다리고 있습니다. 이 요청으로 바뀌었는지는 알 수 없습니다.'
      : `응답을 받지 못했고 그 뒤 콘텐츠나 대본이 바뀌어, 요청이 저장됐는지 알 수 없습니다. ${now}`;
  }
  return waiting
    ? '검수 요청을 보내지 않았습니다. 그사이 콘텐츠가 이미 대본 검수를 기다리는 상태로 바뀌었습니다.'
    : `확인을 연 뒤 콘텐츠나 대본이 바뀌어 검수 요청을 보내지 않았습니다. ${now} 바뀐 내용을 다시 확인하세요.`;
}

type Props = {
  content: Content;
  revision: Revision;
  readOnly: boolean;
  memory: RequestMemory;
  onMemory: Dispatch<SetStateAction<RequestMemory>>;
  /** 콘텐츠를 다시 읽게 한 거절. */
  refused: ApiError | null;
  onRefused: (error: ApiError | null) => void;
  onRefresh: () => void;
  /** 이 구역에서 초점을 둔 요소. */
  focusedRef: RefObject<Element | null>;
};

/** 다 쓴 대본의 검수를 요청한다. 승인이 아니다. */
export function ScriptReviewRequest({ content, revision, readOnly, memory, onMemory, refused, onRefused, onRefresh, focusedRef }: Props) {
  const { user } = useSession();
  const client = useQueryClient();
  const id = useId();
  const { contentId, revisionId, revisionNo, scriptSubjectHash } = revision;
  const target = targetOf(content, scriptSubjectHash);
  const requestable = !readOnly && REQUESTABLE.includes(content.state);
  const result = resultOf(memory, target, content);
  // 보낸 뒤 아직 앞의 조회면 다시 누르게 하지 않는다
  const behind = memory.last?.step === 'done' && memory.last.from === target;
  const remember = (next: Partial<RequestMemory>) => onMemory((now) => ({ ...now, ...next }));

  useEffect(() => {
    onMemory((now) => (now.last && !now.last.seen && now.last.from !== target ? { ...now, last: { ...now.last, seen: target } } : now));
  }, [target, onMemory]);

  const root = useRef<HTMLElement>(null);
  useEffect(() => {
    // 초점을 둔 것이 사라졌을 때만 옮긴다
    if (!focusedRef.current || focusedRef.current.isConnected) return;
    focusedRef.current = null;
    recoverFocus(root.current ?? document.getElementById('script'), null, { preventScroll: true });
  });

  // 거절되면 확인 단계를 닫아, 다시 읽은 내용을 보고 처음부터 확인받는다
  const [round, setRound] = useState(0);

  const latest = {
    queryKey: ['content-revision', user.userId, contentId, revisionNo],
    queryFn: ({ signal }: { signal: AbortSignal }) => getRevision(contentId, revisionNo, signal),
  };

  async function readTarget() {
    // 콘텐츠는 위 화면이 읽는 것을 취소하거나 바꾸지 않게 캐시를 거치지 않고 읽는다
    const [now, read] = await Promise.all([getContent(contentId, new AbortController().signal), readNow(client, latest)]);
    const next = targetOf(now, read.scriptSubjectHash);
    if (next !== target) onRefresh();
    return next;
  }

  async function send(token: string) {
    // 대상에 콘텐츠의 버전이 들어 있다. 저장된 뒤에는 버전이 올라, 다음 요청이 지난 응답만 받지 않는다
    const key = memory.sent?.target === target ? memory.sent.key : newKey();
    onRefused(null);
    remember({ last: null, sent: { target, key } });
    const body = { subjectVersion: revisionNo, subjectHash: scriptSubjectHash } satisfies components['schemas']['ScriptReviewRequest'];
    await request<components['schemas']['RequestedScriptReview']>(
      `/api/v1/revisions/${revisionId}/script-review-requests`,
      postJson(body, { 'X-CSRF-Token': token, 'Idempotency-Key': key }),
    );
  }

  function onError(error: ApiError) {
    if (error.status === 409) {
      setRound((now) => now + 1);
      onRefused(error);
      void client.invalidateQueries({ queryKey: latest.queryKey });
    } else if (error.code === 'CHANNEL_ACCESS_DENIED') {
      remember({ forbidden: true });
    } else if (error.outcomeUnknown) {
      remember({ last: { step: 'lost', from: target, seen: null } });
      onRefresh();
    } else if (error.status === 404) {
      // 이 경로만 없을 수도 있다. 콘텐츠를 볼 수 있는지는 다시 읽어서 정한다
      onRefresh();
    }
  }

  if (!requestable && !result && !refused) return null;
  return (
    <section
      ref={root}
      tabIndex={-1}
      aria-labelledby={`${id}-title`}
      aria-describedby={`${id}-result`}
      className={section}
      onFocus={({ target: element }) => void (focusedRef.current = element)}
      onBlur={({ target: element }) => {
        // 창만 떠난 것이면 초점은 그대로다
        if (document.activeElement !== element) focusedRef.current = null;
      }}
    >
      <div>
        <h3 id={`${id}-title`} className={sectionHeading}>대본 검수 요청</h3>
        {/* 글과 함께 나타나면 낭독되지 않을 수 있어 비어 있어도 둔다 */}
        <p id={`${id}-result`} role="status">{result}</p>
      </div>
      {refused && (
        <ErrorNotice error={refused}>
          <p>검수를 요청하지 못했습니다. 확인한 뒤 대본이나 콘텐츠의 상태가 바뀌었을 수 있습니다. 다시 읽은 내용을 확인하세요.</p>
        </ErrorNotice>
      )}
      {requestable && (
        <>
          {content.state === 'SCRIPT_READY' && <LastRejection revisionId={revisionId} version={content.version} />}
          <p id={`${id}-notice`} className="rounded-lg bg-surface p-4">{UNLINKED_NOTICE}</p>
          {memory.forbidden && (
            <p>대본 검수 요청은 이 채널의 EDITOR 이상만 할 수 있습니다. 채널 관리자에게 권한을 요청하고, 권한을 받은 뒤 이 화면을 새로 여세요.</p>
          )}
          <ConfirmedAction
            key={round}
            label="대본 검수 요청"
            describedBy={`${id}-notice`}
            available={!memory.forbidden && !behind}
            target={target}
            alwaysRead
            readTarget={readTarget}
            onOpen={() => remember({ last: { step: 'opened', from: target, seen: null } })}
            send={send}
            onSuccess={() => {
              remember({ last: { step: 'done', from: target, seen: null } });
              onRefresh();
            }}
            onError={onError}
            hint={({ outcomeUnknown, status }) =>
              outcomeUnknown ? (
                <p>앞의 요청이 이미 저장됐어도 다시 누르면 두 번 요청되지 않습니다.</p>
              ) : status === 404 && (
                <p>콘텐츠가 계속 보이면 서버가 아직 이 기능을 지원하지 않을 수 있습니다. 잠시 뒤 다시 누르세요.</p>
              )
            }
          >
            <p>
              버전 {revisionNo}의 대본과 장면 {revision.sceneCount}개의 검수를 요청합니다. 콘텐츠가 대본 검수를 기다리는
              ‘{STATES.AWAITING_SCRIPT_REVIEW.name}’ 상태로 바뀝니다.
            </p>
            <p>요청은 승인이 아닙니다. 검수하는 사람이 승인하거나 반려합니다.</p>
          </ConfirmedAction>
        </>
      )}
    </section>
  );
}

/** 고치지 않고 다시 요청하기 전에 앞에서 왜 반려됐는지 보인다. 막지는 않는다. */
function LastRejection({ revisionId, version }: { revisionId: string; version: number }) {
  const { user } = useSession();
  const { data, error } = useQuery({
    queryKey: ['script-decisions', user.userId, revisionId, version],
    queryFn: ({ signal }) => getScriptDecisions(revisionId, signal),
  });
  if (error) return <p className="text-sm text-muted">이 버전이 반려된 적이 있는지 확인하지 못했습니다.</p>;
  const last = data?.items[0];
  if (last?.decision !== 'REJECT') return null;
  return (
    <div className="wrap-anywhere">
      <p>이 버전은 {localTime(last.decidedAt)}에 반려됐습니다. 고치지 않고 다시 요청할 수도 있습니다.</p>
      <p className="whitespace-pre-wrap">반려 메모: {last.notes ?? '없음'}</p>
    </div>
  );
}
