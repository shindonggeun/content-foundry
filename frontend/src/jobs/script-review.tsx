'use client';

import { useQuery, useQueryClient, type QueryClient, type QueryFunction, type QueryKey } from '@tanstack/react-query';
import Link from 'next/link';
import { useEffect, useId, useRef, useState, type Dispatch, type ReactNode, type RefObject, type SetStateAction } from 'react';
import { newKey, type ApiError, type ProductionSettings } from '@/api/client';
import { getRevision, type Revision, type Scene } from '@/api/contents';
import { decideScript, getContent, getScriptDecisions, type ScriptDecisionBody } from '@/api/conversations';
import { denied } from '@/api/jobs';
import type { components } from '@/api/schema.gen';
import { ConfirmedAction } from '@/components/confirmed-action';
import { ErrorNotice } from '@/components/error-notice';
import { localTime } from '@/components/file-parts';
import { recoverFocus } from '@/components/focus';
import { useSettings, voiceName } from '@/components/setup-readiness';
import { button, input, section, sectionHeading } from '@/components/styles';
import { useSession } from '@/session/auth-gate';
import { ApprovalContext } from './approval-context';

/** 보낸 결정. before 는 보내기 전의 마지막 결정이다. */
export type SentDecision = Pick<Decision, 'decision' | 'subjectHash' | 'notes'> & { before: string | null };
/** 결말을 아직 모르는 결정. 같은 내용(id)을 다시 누르면 같은 키를 쓴다. lost 는 응답을 잃은 것이고, 아니면 아직 답을 기다린다. */
type Unsettled = SentDecision & { revisionId: string; id: string; key: string; lost: boolean };
/** 콘텐츠나 새 버전을 다시 읽는 사이 구역이 새로 생겨도 이을 것. 위 화면이 갖는다. */
export type ReviewMemory = {
  notes: string;
  /** 메모를 마지막으로 고칠 때 보던 대본의 버전. */
  notesFor: number | null;
  sent: Partial<Record<Decision['decision'], Unsettled>>;
  /** 응답이 역할을 주지 않아 거절된 뒤에야 안다. */
  forbidden: boolean;
};
export const NOT_REVIEWED: ReviewMemory = { notes: '', notesFor: null, sent: {}, forbidden: false };
export const REVIEWER_ONLY =
  '대본의 승인과 반려는 이 채널의 REVIEWER 이상만 할 수 있습니다. 채널 관리자에게 권한을 요청하고, 권한을 받은 뒤 이 화면을 새로 여세요.';

type Props = {
  revision: Revision;
  /** 콘텐츠의 진행 버전. */
  version: number;
  channelId: string;
  canApprove: boolean;
  compareFrom?: number;
  onRefresh: (conflict?: { code: string; revisionNo: number; message: string }) => void;
  onDenied: () => void;
  memory: ReviewMemory;
  onMemory: Dispatch<SetStateAction<ReviewMemory>>;
  /** 반려가 저장됐다. 이 구역은 사라지므로 검수 요청 구역이 알린다. */
  onRejected: () => void;
  /** 이 구역에서 초점을 둔 요소. 구역이 사라지면 검수 요청 구역이 초점을 받는다. */
  focusedRef: RefObject<Element | null>;
};

/** 승인을 보내기 직전에 지금 값을 읽는다. 다시 시도하면 탭을 떠난 동안 멈췄다가 돌아온 뒤 사람이 모르게 보낸다. 앞선 조회에 합류해도 그렇다. */
export async function readNow<T>(client: QueryClient, { queryKey, queryFn }: { queryKey: QueryKey; queryFn: QueryFunction<T> }) {
  await client.cancelQueries({ queryKey, exact: true });
  return client.fetchQuery({ queryKey, queryFn, staleTime: 0, retry: false });
}

/** 고정될 음성을 아는 설정의 버전. 모르면 버전도 보내지 않는다. */
const versionOf = (settings?: ProductionSettings) => (settings?.settings?.voiceSource ? settings.version : undefined);
type Decision = components['schemas']['ScriptDecision'];
/** last 는 이 버전의 마지막 결정이다. 확인하는 동안 반려되고 다시 요청됐으면 상태와 해시가 같아도 다른 검수다. */
const targetOf = (hash: string, settingsVersion?: number, last?: Decision) => `${hash}/${settingsVersion ?? ''}/${last?.approvalId ?? ''}`;

/** 이 버전에 내린 결정. 최근 것부터 온다. */
export const scriptDecisions = (userId: string, revisionId: string) => ({
  queryKey: ['script-decisions', userId, revisionId],
  queryFn: ({ signal }: { signal: AbortSignal }) => getScriptDecisions(revisionId, signal),
});

/** 결정 목록은 최근 것부터 이만큼만 온다. */
const MAX_ITEMS = 100;

/** 응답을 잃은 결정과 같은 것의 자리. 보내기 전의 결정까지만 본다. 목록이 거기까지 닿지 않으면 없다고 할 수 없어 null 이다. */
export function findLost({ decision, subjectHash, notes, before }: SentDecision, items: Decision[]) {
  const end = items.findIndex(({ approvalId }) => approvalId === before);
  const newer = end < 0 ? items : items.slice(0, end);
  const at = newer.findIndex((item) => item.decision === decision && item.subjectHash === subjectHash && item.notes === notes);
  return at < 0 && end < 0 && items.length >= MAX_ITEMS ? null : at;
}

/** 결정을 보내는 사람에게 마지막 결정을 보인다. 보인 것의 ID 를 결정과 함께 보낸다. */
export function LastDecision({ last, children }: { last?: Decision; children?: ReactNode }) {
  if (!last) return <p className="text-sm text-muted">이 버전에는 아직 승인이나 반려가 없습니다.</p>;
  const name = last.decision === 'REJECT' ? '반려' : '승인';
  return (
    <div className="wrap-anywhere">
      <p>이 버전은 {localTime(last.decidedAt)}에 {name}됐습니다. {children}</p>
      {(last.notes || last.decision === 'REJECT') && <p className="whitespace-pre-wrap">{name} 메모: {last.notes ?? '없음'}</p>}
    </div>
  );
}

/** 대본 반려의 확인 단계. 첫 검수와 재승인이 함께 쓴다. */
export function RejectFields({ revisionNo, notes, notesFor, onNotes, readOnly }: {
  revisionNo: number; notes: string; notesFor?: number | null; onNotes: (notes: string) => void; readOnly: boolean;
}) {
  const id = useId();
  const tooLong = notesTooLong(notes);
  return (
    <>
      <p>
        버전 {revisionNo}의 대본을 반려합니다. 콘텐츠가 검수 전인 ‘대본 준비됨’으로 돌아갑니다. 반려한 뒤 승인하려면
        대본 아래에서 검수를 먼저 요청해야 합니다.
      </p>
      <div className="flex flex-col gap-1">
        <label htmlFor={id} className="font-medium">반려 메모 (선택)</label>
        <textarea
          id={id}
          className={`${input} py-2`}
          rows={3}
          readOnly={readOnly}
          aria-invalid={tooLong}
          aria-describedby={`${id}-hint`}
          value={notes}
          onChange={({ target }) => onNotes(target.value)}
        />
        <div id={`${id}-hint`} className="text-sm">
          <p className="text-muted">2000자까지. 결정과 함께 남고 고칠 수 없습니다.</p>
          {notes && notesFor && notesFor !== revisionNo && (
            <p>버전 {notesFor}에서 쓴 메모입니다. 버전 {revisionNo}에도 맞는지 확인하세요.</p>
          )}
          <p aria-live="polite">{tooLong && `지금 ${lengthOf(notes)}자입니다. 줄여야 반려할 수 있습니다.`}</p>
        </div>
      </div>
    </>
  );
}

/** 서버는 NFC 만 받고 탭을 거절한다. 붙여 넣은 글에는 풀어진 한글이나 탭이 있을 수 있다. */
export const tidyNotes = (notes: string) => notes.replaceAll('\t', ' ').trim().normalize('NFC');
/** 서버처럼 코드 포인트로 센다. */
const lengthOf = (notes: string) => [...tidyNotes(notes)].length;
export const notesTooLong = (notes: string) => lengthOf(notes) > 2000;

export function ScriptReview({
  revision, version, channelId, canApprove, compareFrom, onRefresh, onDenied, memory, onMemory, onRejected, focusedRef,
}: Props) {
  const { user } = useSession();
  const client = useQueryClient();
  const titleId = useId();
  const { contentId, revisionId, revisionNo, scriptSubjectHash } = revision;
  const base = compareFrom && compareFrom < revisionNo ? compareFrom : revisionNo - 1;
  const previous = useQuery({
    queryKey: ['content-revision', user.userId, contentId, base],
    queryFn: ({ signal }) => getRevision(contentId, base, signal),
    enabled: revisionNo > 1,
    staleTime: Infinity,
  });

  // 버전의 글은 바뀌지 않지만 승인 해시는 주장 연결이 바뀌면 달라진다.
  // 위 화면이 보여 주는 캐시를 여기서 새로 읽어, 새 해시가 revision 으로 다시 내려온다.
  const latest = {
    queryKey: ['content-revision', user.userId, contentId, revisionNo],
    queryFn: ({ signal }: { signal: AbortSignal }) => getRevision(contentId, revisionNo, signal),
  };
  const current = useQuery({ ...latest, enabled: canApprove, staleTime: 5_000 });

  // 승인은 지금 제작 설정의 음성을 고정한다. 보인 설정의 버전을 함께 보내 보지 않은 음성이 고정되지 않게 한다.
  const settings = useSettings(channelId, true, canApprove);
  const [busy, setBusy] = useState<Decision['decision'] | null>(null);
  const settingsVersion = settings.error ? undefined : versionOf(settings.data);
  const decisionsQuery = scriptDecisions(user.userId, revisionId);
  const decisions = useQuery({ ...decisionsQuery, enabled: canApprove });
  const last = decisions.data?.items[0];
  const target = targetOf(scriptSubjectHash, settingsVersion, last);

  async function readTarget(decision: Decision['decision']) {
    // 콘텐츠는 위 화면이 읽는 것을 취소하거나 바꾸지 않게 캐시를 거치지 않고 읽는다
    const [content, now, voice, { items }] = await Promise.all([
      getContent(contentId, new AbortController().signal), readNow(client, latest),
      decision === 'APPROVE' ? readNow(client, settings).catch(() => undefined) : undefined,
      readNow(client, decisionsQuery),
    ]);
    // 이미 승인된 대본이면 서버가 설정의 버전을 보고 다시 승인하는 것으로 받는다. 첫 검수에서는 그렇게 보내지 않는다
    if (content.state !== 'AWAITING_SCRIPT_REVIEW' || content.currentRevision?.revisionId !== revisionId) {
      const [approve, reject] = [memory.sent.APPROVE, memory.sent.REJECT].map((sent) => sent?.revisionId === revisionId);
      const mine = reject ? (approve ? '승인이나 반려가' : '반려가') : approve && '승인이';
      onRefresh({
        code: '보내지 않음', revisionNo,
        message: `${decision === 'APPROVE' ? '승인을' : '반려를'} 보내기 전에 콘텐츠가 바뀌었습니다. ${
          mine ? `앞에서 보낸 ${mine} 저장됐거나, 다른 사람이` : '다른 사람이 먼저'} 결정했거나 새 버전을 저장했을 수 있습니다.`,
      });
      return '';
    }
    return targetOf(now.scriptSubjectHash, versionOf(voice), items[0]);
  }

  const loading = settings.isPending || !decisions.data;
  const [shown, setShown] = useState({ hash: scriptSubjectHash, target, loading, changed: false });
  if (shown.target !== target || shown.loading !== loading) {
    // 설정과 이력을 처음 읽은 것은 바뀐 것이 아니다. 그전에는 승인 버튼이 없다
    const changed = shown.changed || shown.hash !== scriptSubjectHash || !shown.loading;
    setShown({ hash: scriptSubjectHash, target, loading, changed });
  }
  /** 더 결정할 수 없는 콘텐츠의 버전. 저장한 뒤 콘텐츠를 아직 다시 읽지 못했을 때 또 누르게 하지 않는다. */
  const [finished, setFinished] = useState<number | null>(null);
  // 거절된 뒤에는 대상이 그대로여도 해시와 이력을 모두 새로 읽어야 다시 승인할 수 있다. 읽는 동안 대상이 바뀌어도 이어진다
  const [rejected, setRejected] = useState(false);
  async function reread() {
    // 이력을 읽지 못하면 다시 읽을 때까지 decisions.error 가 승인을 막는다
    void settings.refetch(); // 승인만 기다린다(ready). 설정이 늦어도 반려는 연다
    const [read] = await Promise.all([current.refetch(), decisions.refetch()]);
    if (!read.error) setRejected(false);
  }

  async function send(body: ScriptDecisionBody, token: string) {
    const { decision, subjectHash, notes = null, lastDecisionId: before } = body;
    const id = JSON.stringify([revisionId, body]);
    const last = memory.sent[decision];
    const sent = last?.id === id ? last : { decision, subjectHash, notes, before, revisionId, id, key: newKey(), lost: false };
    const settle = (next?: Unsettled) =>
      onMemory((now) => (now.sent[decision]?.key === sent.key ? { ...now, sent: { ...now.sent, [decision]: next } } : now));
    // 답을 기다리는 사이 구역이 새로 생겨도 같은 내용이면 같은 키를 쓰게 먼저 적는다
    onMemory((now) => ({ ...now, sent: { ...now.sent, [decision]: sent } }));
    try {
      await decideScript(revisionId, body, token, sent.key);
      onMemory(NOT_REVIEWED);
    } catch (failure) {
      const { outcomeUnknown, status } = failure as ApiError;
      if (outcomeUnknown) settle({ ...sent, lost: true });
      // 응답을 잃었던 키는 지금 판정한 거절만 결말이다. 그 밖의 거절은 앞의 요청이 어떻게 됐는지 말해 주지 않는다
      else if (!sent.lost || status === 409 || status === 422) settle(last?.lost && last !== sent ? last : undefined);
      throw failure;
    }
  }

  function onError(error: ApiError) {
    if (error.status === 409) {
      setRejected(true);
      void reread();
      onRefresh({ code: error.code ?? '409', revisionNo, message: error.message });
    } else if (error.code === 'CHANNEL_ACCESS_DENIED') {
      onMemory((now) => ({ ...now, forbidden: true }));
    } else if (denied(error)) {
      onDenied();
    } else if (error.outcomeUnknown) {
      onRefresh();
    }
  }

  const available = canApprove && !!decisions.data && !decisions.error && finished !== version && !rejected && !memory.forbidden;
  const action = (decision: Decision['decision']) => ({
    alwaysRead: true,
    readTarget: () => readTarget(decision),
    onBusyChange: (now: boolean) => setBusy((sending) => (now ? decision : sending === decision ? null : sending)),
    onSuccess: () => {
      setFinished(version);
      if (decision === 'REJECT') onRejected();
      onRefresh();
    },
    onError,
  });
  // 보내기 직전에 읽은 값이 아니라 사람이 확인한 화면의 값이다
  const seen = { subjectVersion: revisionNo, subjectHash: scriptSubjectHash, lastDecisionId: last?.approvalId ?? null };

  // 답을 받지 못한 결정이 저장된 것을 이력에서 찾으면 결말이 났다. 저장된 메모는 새 메모로 남기지 않는다. 해시는 버전마다 다르다
  const saved = Object.values(memory.sent).find((sent) => sent && (findLost(sent, decisions.data?.items ?? []) ?? -1) >= 0);
  useEffect(() => {
    if (!saved) return;
    onMemory((now) => ({
      ...now,
      sent: { ...now.sent, [saved.decision]: undefined },
      notes: (tidyNotes(now.notes) || null) === saved.notes ? '' : now.notes,
    }));
  }, [saved, onMemory]);

  const root = useRef<HTMLElement>(null);
  useEffect(() => {
    // 다시 읽는 버튼이 사라졌으면 여기서 되찾는다. 두면 나중에 콘텐츠를 읽을 때 뒤늦게 옮겨진다
    if (!focusedRef.current || focusedRef.current.isConnected) return;
    focusedRef.current = null;
    recoverFocus(root.current, null, { preventScroll: true });
  });

  useEffect(() => {
    if (denied(previous.error) || denied(decisions.error)) onDenied();
  }, [previous.error, decisions.error, onDenied]);

  return (
    <section
      ref={root}
      tabIndex={-1}
      aria-labelledby={titleId}
      className={section}
      onFocus={({ target: element }) => void (focusedRef.current = element)}
      onBlur={({ target: element }) => {
        // 창만 떠난 것이면 초점은 그대로다
        if (document.activeElement !== element) focusedRef.current = null;
      }}
    >
      <h3 id={titleId} className={sectionHeading}>버전 {revisionNo} 검수</h3>
      {revisionNo === 1 ? (
        <p>첫 버전입니다. 위 대본과 모든 장면을 확인하세요.</p>
      ) : previous.error ? (
        <ErrorNotice error={previous.error}>
          <button type="button" className={button} onClick={() => void previous.refetch()}>
            이전 버전 다시 읽기
          </button>
        </ErrorNotice>
      ) : previous.data ? (
        <Changes before={previous.data} after={revision} />
      ) : (
        <p role="status">이전 버전과 비교하고 있습니다</p>
      )}
      {canApprove && (decisions.error ? (
        <ErrorNotice error={decisions.error}>
          <p>이 버전에 앞서 내린 결정을 확인하지 못해 승인하거나 반려할 수 없습니다.</p>
          <button type="button" className={button} onClick={() => void decisions.refetch()}>
            결정 이력 다시 읽기
          </button>
        </ErrorNotice>
      ) : decisions.data ? (
        <LastDecision last={last}>
          {last?.decision === 'REJECT' && (last.subjectHash === scriptSubjectHash
            ? '그 뒤 고치지 않고 다시 검수를 요청했습니다. 메모를 확인한 뒤 결정하세요.'
            : '그 뒤 글은 그대로지만 주장 연결이나 근거 승인이 바뀌었고, 다시 검수를 요청했습니다. 메모를 확인한 뒤 결정하세요.')}
        </LastDecision>
      ) : (
        <p role="status">이 버전에 앞서 내린 결정을 확인하고 있습니다</p>
      ))}
      <ApprovalContext revision={revision} />
      <p className="text-sm break-all text-muted">승인 해시 <code>{scriptSubjectHash}</code></p>
      {shown.changed && canApprove && (
        <p role="status" className="rounded-lg bg-surface p-4">
          대본의 글은 그대로지만 검수할 대상이 바뀌었습니다. 주장 연결이나 제작 설정이 달라졌거나 그사이 다른 결정이 있었을 수 있으니 다시 확인한 뒤 결정하세요.
        </p>
      )}
      {canApprove && memory.forbidden && <p>{REVIEWER_ONLY}</p>}
      <ConfirmedAction
        {...action('APPROVE')}
        label="대본과 장면 승인"
        target={target}
        ready={!settings.isFetching}
        available={available && !loading && busy !== 'REJECT' && !previous.error && (revisionNo === 1 || !!previous.data)}
        send={(token) => send({ ...seen, decision: 'APPROVE', productionSettingsVersion: settingsVersion }, token)}
        hint={({ code, details }) =>
          code === 'UNPROCESSABLE_REQUEST' && details.some(({ path }) => path === 'revisionId') && <VoiceMissing channelId={channelId} />
        }
      >
        <p>버전 {revisionNo}의 대본과 장면 {revision.sceneCount}개를 승인하면 에셋 준비 단계로 넘어갑니다.</p>
        {/* 승인은 그때의 음성 방식과 음색을 고정한다. 알리기만 하고 승인할 수 있는지는 서버가 정한다 */}
        <div className="text-sm">
          <p role="status">
            {/* 새 창에서 바꾸고 돌아오면 다시 읽는다. 그동안 앞의 값을 보이지 않는다. 보내기 직전의 조회는 확인한 것과 견주기만 한다 */}
            이 승인에 함께 고정될 음성: {settings.isFetching && busy !== 'APPROVE' ? '확인 중' : <CurrentVoice settings={settings.error ? undefined : settings.data} />}
          </p>
          <p className="text-muted">
            승인한 뒤 바꾼 제작 설정은 이 승인에 적용되지 않습니다. 음성 방식이나 음색을 바꿨으면 이 콘텐츠 화면에서 대본을 고치지 않고 다시 승인할 수
            있습니다. 제작 우선순위 같은 다른 설정만 바꾼 것은 다시 승인할 수 없습니다.
          </p>
        </div>
      </ConfirmedAction>
      {/* 반려는 음성을 고정하지 않는다. 설정의 버전을 보내면 설정만 바뀌어도 거절되므로 보내지도 견주지도 않는다 */}
      <ConfirmedAction
        {...action('REJECT')}
        label="대본 반려"
        target={targetOf(scriptSubjectHash, undefined, last)}
        available={available && busy !== 'APPROVE'}
        ready={!notesTooLong(memory.notes)}
        send={(token) => {
          const notes = tidyNotes(memory.notes);
          return send({ ...seen, decision: 'REJECT', ...(notes && { notes }) }, token);
        }}
      >
        <RejectFields
          revisionNo={revisionNo}
          notes={memory.notes}
          notesFor={memory.notesFor}
          onNotes={(notes) => onMemory((now) => ({ ...now, notes, notesFor: revisionNo }))}
          readOnly={busy === 'REJECT'}
        />
      </ConfirmedAction>
      {canApprove && rejected && !current.isFetching && (
        <>
          {current.error && <ErrorNotice error={current.error} />}
          <button type="button" className={button} onClick={() => void reread()}>
            검수 대상 다시 읽기
          </button>
        </>
      )}
    </section>
  );
}

function CurrentVoice({ settings }: { settings?: ProductionSettings }) {
  const { voiceSource, voiceId } = settings?.settings ?? {};
  if (!voiceSource) return '확인할 수 없음. 승인하면 그때 서버에 저장된 제작 설정의 음성이 그대로 고정됩니다.';
  return (
    <strong className="wrap-anywhere">
      {voiceName(voiceSource, voiceId ?? null)}
      {!settings?.voiceSourceChosen && ` (고르지 않음, 음색이 ${voiceId ? '있어' : '없어'} 적용)`}
    </strong>
  );
}

/** 승인은 저장되지 않았다. 고치고 돌아오면 설정의 버전이 달라져 바뀐 음성을 다시 확인받는다. */
function VoiceMissing({ channelId }: { channelId: string }) {
  return (
    <>
      <p>
        이 채널은 앱이 만드는 음성을 쓰는데 등록된 음색이 없어 승인하지 못했습니다. 제작 설정에서 음색을 정하거나 음성 방식을 바꾼 뒤 이 화면으로
        돌아와, 바뀐 음성을 확인하고 다시 승인하세요.
      </p>
      <SettingsLink channelId={channelId} />
    </>
  );
}

/** 새 창으로 열어 이 화면에서 확인하던 것을 남겨 둔다. */
export function SettingsLink({ channelId }: { channelId: string }) {
  return (
    <>
      <p>제작 설정은 이 채널의 OWNER 만 바꿀 수 있습니다.</p>
      <Link href={`/channels/settings?id=${channelId}`} target="_blank" rel="noopener" className={button}>
        제작 설정 열기 (새 창)
      </Link>
    </>
  );
}

const fields = [
  ['durationMs', '목표 길이(ms)'],
  ['narration', '내레이션'],
  ['caption', '자막'],
  ['imagePrompt', '이미지 프롬프트'],
  ['videoPrompt', '영상 프롬프트'],
] as const satisfies readonly [keyof Scene, string][];

// 장면 ID는 버전마다 바뀐다. 서버의 diff와 같이 순서로 비교하고 삭제된 장면의 글도 남긴다.
function Changes({ before, after }: { before: Revision; after: Revision }) {
  const changes: [string, string | number | null, string | number | null][] = [];
  if (before.title !== after.title) changes.push(['제목', before.title, after.title]);
  for (let i = 0; i < Math.max(before.scenes.length, after.scenes.length); i++) {
    const left = before.scenes[i];
    const right = after.scenes[i];
    const prefix = `장면 ${i + 1}${!left ? ' 추가' : !right ? ' 삭제' : ''}`;
    for (const [field, label] of fields) {
      const oldValue = left?.[field] ?? null;
      const newValue = right?.[field] ?? null;
      if (oldValue !== newValue) changes.push([`${prefix} · ${label}`, oldValue, newValue]);
    }
  }
  return (
    <div className="flex flex-col gap-3 break-words">
      <p>버전 {before.revisionNo} 이후 변경 사항{changes.length === 0 && '이 없습니다'}</p>
      {changes.map(([label, from, to]) => (
        <div key={label} className="rounded-lg bg-surface p-3 whitespace-pre-wrap">
          <p className="font-semibold">{label}</p>
          <p className="text-muted">이전 · {from ?? '없음'}</p>
          <p>현재 · {to ?? '없음'}</p>
        </div>
      ))}
    </div>
  );
}
