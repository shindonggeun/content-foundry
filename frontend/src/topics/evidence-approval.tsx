import { useQueryClient } from '@tanstack/react-query';
import Link from 'next/link';
import { useEffect, useId, useRef, useState, type Dispatch, type RefObject, type SetStateAction } from 'react';
import { ApiError, newKey } from '@/api/client';
import { decideEvidence, getResearch, type EvidenceApprovalRequest, type Research, type ResearchRevision } from '@/api/research';
import { ConfirmedAction } from '@/components/confirmed-action';
import { ErrorNotice } from '@/components/error-notice';
import { localTime } from '@/components/file-parts';
import { recoverFocus } from '@/components/focus';
import { alertBox, button, input, section, sectionHeading } from '@/components/styles';
import { useSession } from '@/session/auth-gate';
import { useReviewing } from './reviewing';

type Decision = EvidenceApprovalRequest['decision'];
type Last = Research['lastDecision'];
type Problem = NonNullable<ResearchRevision['approvalProblems']>[number];
type OnShow = (claim: number, evidence?: number) => void;

/** 회차가 바뀌어 구역이 새로 그려져도 이을 것. 주제를 보는 화면이 갖는다. */
export type ApprovalMemory = {
  /**
   * 저장됐거나 결과를 모르는 마지막 결정. approvalId 가 null 이면 응답을 잃었고, reread 는 그 뒤에 한 번 다시 읽었다는 뜻이다.
   * before 는 보내기 전의 마지막 결정이다.
   */
  sent: { decision: Decision; revision: number; approvalId: string | null; before: string | null; id: string; reread: boolean } | null;
  /** 결정을 보내고 응답을 기다린다. */
  sending: boolean;
  /** 확인한 대상과 본문마다 쓴 멱등 키. */
  keys: Record<string, string>;
  notes: Record<Decision, string>;
  /** no 는 거절된 회차다. */
  refused: { error: ApiError; no: number } | null;
  /** 응답이 역할을 주지 않아 거절된 뒤에야 안다. */
  forbidden: boolean;
  /** 사람이 본 것으로 치는 최근 회차. 처음 보였거나 이 화면에서 바꿨거나 확인을 연 때의 것이다. 지금과 다르면 바뀌었다고 알린다. */
  seen: { no: number; last: string | null; target: string } | null;
  /** 확인한 뒤 보내지 않은 결정. moved 면 대상이 바뀌었고, 아니면 검토 때문이다. */
  unsent: { decision: Decision; moved: boolean } | null;
};
export const NOTHING_DECIDED: ApprovalMemory = {
  sent: null, sending: false, keys: {}, notes: { APPROVE: '', REJECT: '' }, refused: null, forbidden: false, seen: null, unsent: null,
};

export const OMITTED = 'omitted-refutations';
const PROBLEMS_SHOWN = 5;
const NAMES: Record<Decision, string> = { APPROVE: '승인', REJECT: '반려' };

/**
 * 결정할 때 보낼 값과 판정. 배포하는 동안 앞의 버전이 답하면 필드가 없다. 결정이 없던 것(null)과 모르는 것(undefined)은 다르고,
 * 모르면 승인할 수 있다고 보지 않는다.
 */
function judge({ lastDecision: last }: Research, { evidenceSubjectHash: hash, approvalProblems, effectiveApprovalId: effective }: ResearchRevision) {
  const problems = approvalProblems ?? null;
  const sendable = hash !== undefined && last !== undefined;
  return {
    last, hash, problems, effective, sendable,
    known: sendable && problems !== null && effective !== undefined,
    approvable: sendable && problems?.length === 0 && effective === null,
  };
}

const HELD = { locked: '화면 위쪽의 알림을 먼저 확인해야 해서', saving: '검토를 저장하고 있어', unsaved: '저장하지 않은 검토가 생겨' };

/**
 * 검토 때문에 결정하지 못하는 까닭. 회차가 곧 바뀌거나 화면의 회차를 믿을 수 없으면 둘 다 막는다. 반려는 저장된 회차에 하므로
 * 저장하지 않은 검토와 관계없다.
 */
function heldBy(reviewing: ReturnType<typeof useReviewing>, decision: Decision): keyof typeof HELD | null {
  if (!reviewing || reviewing.locked) return 'locked';
  if (reviewing.sending !== null) return 'saving';
  return decision === 'APPROVE' && (reviewing.basket.entries.length > 0 || reviewing.forms.size > 0) ? 'unsaved' : null;
}

/** 사람이 확인하는 것. 하나라도 달라지면 앞의 확인으로 보내지 않는다. */
function targetOf(data: Research, decision: Decision) {
  if (!data.research) return '';
  const { last, hash, effective, approvable } = judge(data, data.research);
  return JSON.stringify([
    data.topicId, data.latestRevision, data.research.researchRevision, hash ?? '모름', last === undefined ? '모름' : last?.approvalId ?? null,
    effective === undefined ? '모름' : effective, decision === 'APPROVE' && approvable,
  ]);
}

/** 앞에서 한 결정이 어떻게 됐는지. 말할 것이 없으면 null 이다. */
function resultOf({ sent, sending }: ApprovalMemory, last: Last, failed: boolean) {
  if (!sent || sending) return null;
  const { decision, revision, approvalId, before, reread } = sent;
  const moved = last !== undefined && (last?.approvalId ?? null) !== before;
  if (approvalId !== null) {
    if (last?.approvalId === approvalId) return `조사 회차 ${revision}번의 근거를 ${NAMES[decision]}했습니다.`;
    if (moved) return null;
    return `결정을 저장했습니다. ${failed ? '지금 상태는 읽지 못했습니다.' : '지금 상태를 다시 읽고 있습니다.'}`;
  }
  // 조회에는 마지막 결정 하나만 있고 누가 했는지와 메모는 없다
  if (moved && last) {
    return last.decision === decision && last.researchRevision === revision
      ? `응답을 받지 못했지만 다시 읽어 보니 같은 결정(회차 ${revision}번 ${NAMES[decision]})이 저장돼 있습니다. 보낸 결정인지, 적은 메모가 남았는지는 알 수 없습니다.`
      : `응답을 받지 못했습니다. 다시 읽어 보니 다른 결정(회차 ${last.researchRevision}번 ${NAMES[last.decision]})이 마지막입니다. 보낸 결정이 그 앞에 저장됐는지는 알 수 없습니다.`;
  }
  // 다시 읽을 때마다 말을 바꾸지 않는다
  if (!reread) return '응답을 받지 못했습니다. 저장됐는지 다시 읽고 있습니다.';
  return failed || last === undefined
    ? '응답을 받지 못했고 지금 상태도 읽지 못해, 보낸 결정이 저장됐는지 알 수 없습니다.'
    : '응답을 받지 못했습니다. 다시 읽어 보니 새로 저장된 결정은 아직 없습니다.';
}

type Props = {
  data: Research;
  research: ResearchRevision;
  /** 마지막으로 다시 읽은 것이 실패했다. */
  failed: boolean;
  /** 이 화면에서 마지막으로 저장한 회차. */
  saved: number | null;
  memory: ApprovalMemory;
  onMemory: Dispatch<SetStateAction<ApprovalMemory>>;
  /** 이 구역에서 초점을 둔 요소. 회차가 바뀌어 구역이 새로 생겨도 남게 위 화면이 갖는다. */
  focusedRef: RefObject<Element | null>;
  latestHref: string;
  refresh: () => Promise<void>;
  onShow: OnShow;
};

/** 최근 회차의 근거를 승인하고 반려한다. 할 수 있는지는 검증 상태가 아니라 서버가 준 approvalProblems 로 정한다. */
export function EvidenceApproval(props: Props) {
  const { data, research, failed, saved, memory, onMemory, focusedRef, latestHref, refresh } = props;
  const { sent, sending, seen, unsent } = memory;
  const { researchRevision: no } = research;
  const latest = no === data.latestRevision;
  const { last, known } = judge(data, research);
  const lastId = last?.approvalId ?? null;

  // 말없이 확인이 닫히지 않게 사람이 본 것과 견준다. 이 화면에서 저장한 검토와 결정은 저장한 자리가 알린다.
  // 보낸 결정의 응답이 오기 전에는 누가 바꿨는지 알 수 없다
  const current = latest && known ? { no, last: lastId, target: targetOf(data, 'APPROVE') } : null;
  const moved = current !== null && !sending && seen?.target !== current.target;
  const mine = moved && (seen === null || (seen.no !== no && saved === no) ||
    (seen.no === no && seen.last !== lastId && sent !== null && (sent.approvalId ?? lastId) === lastId));
  const changed = moved && !mine;
  const held = heldBy(useReviewing(), unsent?.decision ?? 'REJECT');
  const released = unsent !== null && !unsent.moved && held === null;
  useEffect(() => {
    if (mine) onMemory((now) => ({ ...now, seen: current }));
    if (released) onMemory((now) => ({ ...now, unsent: null }));
  });

  const root = useRef<HTMLElement>(null);
  useEffect(() => {
    // 초점을 둔 것이 사라졌을 때만 옮긴다
    if (!focusedRef.current || focusedRef.current.isConnected) return;
    focusedRef.current = null;
    recoverFocus(root.current, null, { preventScroll: true });
  });

  // 거절되거나 보내지 않으면 확인 단계를 닫아, 다시 읽은 내용을 보고 처음부터 확인받는다
  const [round, setRound] = useState(0);

  // 방금까지 최근으로 보던 회차가 앞선 회차가 됐을 때만 까닭을 남긴다
  if (!latest && (seen?.no !== no || saved === data.latestRevision)) return null;
  const result = resultOf(memory, last, failed);
  // 저장한 뒤 아직 앞의 조회면 같은 것을 다시 누르게 하지 않는다
  const behind = sent !== null && sent.approvalId !== null && lastId === sent.before && lastId !== sent.approvalId;
  // 이 화면에서 검토를 저장해 새 회차가 됐으면 앞 회차의 거절은 끝난 이야기다
  const refused = memory.refused && (saved ?? 0) <= memory.refused.no ? memory.refused : null;
  const notSent = unsent?.moved ? '확인하는 사이 상태가 바뀌어 결정을 보내지 않았습니다. ' : unsent && held && `${HELD[held]} 결정을 보내지 않았습니다. `;
  return (
    <section
      ref={root}
      tabIndex={-1}
      aria-labelledby="evidence-approval"
      aria-describedby="evidence-approval-result"
      className={`${section} wrap-anywhere`}
      onFocus={({ target }) => void (focusedRef.current = target)}
      onBlur={({ target }) => {
        // 창만 떠난 것이면 초점은 그대로다
        if (document.activeElement !== target) focusedRef.current = null;
      }}
    >
      <div>
        <h2 id="evidence-approval" className={sectionHeading}>근거 승인</h2>
        {/* 글과 함께 나타나면 낭독되지 않을 수 있어 비어 있어도 둔다 */}
        <div id="evidence-approval-result" role="status" className="flex flex-col gap-3">
          {result && <p>{result}</p>}
          {(notSent || changed || !latest) && (
            <p className="rounded-lg bg-surface p-4">
              {notSent}
              {changed && '회차, 근거의 상태나 마지막 결정이 앞에서 본 것과 다릅니다. 아래를 다시 확인한 뒤 결정하세요.'}
              {!latest && `그사이 회차 ${data.latestRevision}번이 생겨 이 회차에는 결정할 수 없습니다. 최근 회차에서 확인하세요.`}
            </p>
          )}
        </div>
      </div>
      {refused && <Refused error={refused.error} stale={refused.no !== no} failed={failed} problems={research.approvalProblems ?? []} />}
      {failed && (refused || behind || sent?.approvalId === null) && <Reread refresh={refresh} />}
      {!latest && <Link href={latestHref} className={button}>최근 회차 보기</Link>}
      {latest && !behind && (
        // 마지막 결정이 달라지면 앞의 확인과 오류는 지난 이야기다
        <Decisions key={`${round}/${lastId}`} {...props} onRestart={() => setRound((now) => now + 1)}
          onOpen={() => onMemory((now) => ({ ...now, seen: current ?? now.seen, unsent: null }))} />
      )}
    </section>
  );
}

const Reread = ({ refresh }: Pick<Props, 'refresh'>) => (
  <button type="button" className={button} onClick={() => void refresh()}>다시 읽기</button>
);

/** 다시 읽은 이유가 아래에 보이거나 앞 회차의 위치면 응답의 것은 적지 않는다. */
function Refused({ error, stale, failed, problems }: { error: ApiError; stale: boolean; failed: boolean; problems: Problem[] }) {
  const { status, code, message, traceId } = error;
  const short = code !== null && traceId !== null && (stale || problems.length > 0) ? new ApiError(status, { code, message, traceId, details: [] }) : error;
  const next = failed ? '지금 상태는 읽지 못했습니다. 다시 읽은 뒤 결정하세요.' : '다시 읽은 내용을 확인하세요.';
  return (
    <ErrorNotice error={short}>
      {code === 'APPROVAL_STALE' && (
        <p>결정을 저장하지 않았습니다. 확인한 뒤 새 회차나 다른 결정이 생겼거나 원문이 바뀌었을 수 있습니다. {next}</p>
      )}
      {code === 'CONTENT_STATE_CONFLICT' && <p>결정을 저장하지 않았습니다. 보관한 채널에는 결정을 새로 저장할 수 없습니다. 채널을 복원한 뒤 다시 하세요.</p>}
      {code === 'IDEMPOTENCY_CONFLICT' && <p>같은 요청 번호로 다른 내용이 이미 저장돼 있어 이번 결정은 저장하지 않았습니다. 다시 확인하고 누르면 새 요청으로 보냅니다.</p>}
      {status === 422 && <p>결정을 저장하지 않았습니다. {problems.length > 0 ? '아래의 승인할 수 없는 이유를 확인하세요.' : next}</p>}
    </ErrorNotice>
  );
}

function Decisions({ data, research, memory, onMemory, refresh, onShow, onRestart, onOpen }: Props & { onRestart: () => void; onOpen: () => void }) {
  const client = useQueryClient();
  const { user } = useSession();
  const { topicId } = data;
  const { researchRevision: no, claims, omittedRefutationCount: omitted } = research;
  const { last, hash, problems, effective, sendable, known, approvable } = judge(data, research);
  const { forbidden, notes, sending, sent } = memory;
  const reviewing = useReviewing()!;
  const { basket, forms, facts } = reviewing;
  const held = { APPROVE: heldBy(reviewing, 'APPROVE'), REJECT: heldBy(reviewing, 'REJECT') };
  const [busy, setBusy] = useState<Decision | null>(null);
  const [omittedRead, setOmittedRead] = useState(false);

  const allowed: Record<Decision, boolean> = {
    APPROVE: approvable && held.APPROVE === null && !forbidden,
    REJECT: sendable && held.REJECT === null && !forbidden,
  };
  const now = useRef(allowed);
  useEffect(() => void (now.current = allowed));

  const remember = (next: Partial<ApprovalMemory>) => onMemory((before) => ({ ...before, ...next }));

  async function readTarget(decision: Decision) {
    // 번호를 정해 연 화면도 최근 회차를 읽어야 그사이 생긴 회차를 안다
    const queryKey = ['topic-research', user.userId, topicId, null];
    await client.cancelQueries({ queryKey, exact: true });
    const read = await client.fetchQuery({
      queryKey, queryFn: ({ signal }) => getResearch(topicId, null, signal), staleTime: 0, gcTime: 0, retry: false,
    });
    const target = targetOf(read, decision);
    const moved = target !== targetOf(data, decision);
    // 다시 읽거나 인증 코드를 받는 사이 검토를 더 담았을 수 있다
    if (!moved && now.current[decision]) return target;
    remember({ unsent: { decision, moved } });
    if (moved) {
      onRestart();
      void refresh();
    }
    return '';
  }

  /** 근거의 승인이 달라지면 대본을 다시 승인할 수 있는지도 달라진다. 콘텐츠 화면이 앞의 판정부터 보이지 않게 지운다. */
  function reread() {
    client.removeQueries({ queryKey: ['script-reapproval', user.userId] });
    return refresh();
  }

  async function send(decision: Decision, token: string) {
    const note = notes[decision].trim().normalize('NFC');
    const body: EvidenceApprovalRequest = {
      decision, subjectVersion: no, subjectHash: hash!, lastDecisionId: last?.approvalId ?? null, ...(note && { notes: note }),
    };
    const id = JSON.stringify([targetOf(data, decision), body]);
    // 응답을 잃은 뒤 같은 내용이면 같은 키라 앞의 결과를 받는다
    const key = memory.keys[id] ?? newKey();
    const record = { decision, revision: no, before: last?.approvalId ?? null, id, reread: false };
    onMemory((before) => ({ ...before, sending: true, keys: { ...before.keys, [id]: key }, refused: null }));
    try {
      const { approvalId } = await decideEvidence(topicId, body, token, key);
      onMemory((before) => ({ ...before, sending: false, sent: { ...record, approvalId }, notes: { ...before.notes, [decision]: '' } }));
    } catch (failure) {
      const { outcomeUnknown, status, code } = failure as ApiError;
      const reused = code === 'IDEMPOTENCY_CONFLICT';
      remember({ sending: false });
      if (outcomeUnknown) {
        remember({ sent: { ...record, approvalId: null } });
        void reread().then(() => onMemory((before) => (
          before.sent?.id === id && before.sent.approvalId === null ? { ...before, sent: { ...before.sent, reread: true } } : before)));
      }
      // 같은 키를 지금 판정해 거절했으니 앞의 요청도 저장되지 않았다. 그 밖의 거절은 앞의 요청이 어떻게 됐는지 말해 주지 않는다
      else if (sent?.id === id && !reused && (status === 409 || status === 422)) remember({ sent: null });
      if (reused) remember({ keys: {} });
      throw failure;
    }
  }

  function onError(error: ApiError) {
    if (error.code === 'CHANNEL_ACCESS_DENIED') return remember({ forbidden: true });
    if (error.status === 409 || error.status === 422) {
      remember({ refused: { error, no } });
      onRestart();
    }
    if (error.status === 404 || error.status === 409 || error.status === 422) void reread();
  }

  const action = (decision: Decision) => ({
    target: targetOf(data, decision),
    // 보낸 뒤 구역이 새로 그려졌으면 busy 를 모른다
    available: allowed[decision] && (busy ?? (sending ? null : decision)) === decision,
    alwaysRead: true,
    send: (token: string) => send(decision, token),
    onOpen,
    onSuccess: () => void reread(),
    onError,
    onBusyChange: (is: boolean) => setBusy((before) => (is ? decision : before === decision ? null : before)),
    hint: ({ outcomeUnknown, status }: ApiError) => (
      <>
        {outcomeUnknown && <p>같은 내용으로 다시 누르면 같은 요청으로 보냅니다. 앞의 결정이 저장됐으면 그 결과를 받고, 아니면 지금 저장합니다.</p>}
        {status === 404 && <p>결정을 저장하지 않았습니다. 이 화면이 그대로 보이면 서버를 새 버전으로 바꾸는 중일 수 있습니다. 잠시 뒤 다시 누르세요.</p>}
      </>
    ),
  });
  const note = (decision: Decision) => (
    <Note decision={decision} value={notes[decision]} readOnly={busy === decision}
      onChange={(value) => onMemory((before) => ({ ...before, notes: { ...before.notes, [decision]: value } }))} />
  );

  const others = claims.filter(({ verificationStatus }) => verificationStatus !== 'SUPPORTED').length;
  const openForm = [...forms.keys()].map((key) => facts.spots.get(key)).find(Boolean);
  return (
    <>
      <State no={no} last={last} effective={effective} />
      {sending && busy === null && <p role="status">앞서 누른 결정의 응답을 기다리고 있습니다. 응답이 오면 이어서 결정할 수 있습니다.</p>}
      {!known && held.REJECT !== 'locked' && (
        <div className={alertBox}>
          <p className="font-semibold">지금은 승인할 수 있는지 알 수 없습니다.</p>
          <p>서버의 응답에 승인할 때 쓰는 값이 없습니다. 서버를 새 버전으로 바꾸는 동안 잠깐 이럴 수 있으니 조금 뒤 다시 읽으세요.</p>
          <Reread refresh={refresh} />
        </div>
      )}
      {problems !== null && problems.length > 0 && <Problems problems={problems} claims={claims} effective={effective} onShow={onShow} />}
      {held.REJECT && (
        <p className="rounded-lg bg-surface p-4">
          {held.REJECT === 'locked'
            ? '다른 회차에서 담은 검토가 남아 있거나 방금 저장한 회차를 아직 읽지 못해, 지금은 승인하거나 반려할 수 없습니다. 화면 위쪽의 알림부터 확인하세요.'
            : '검토를 저장하고 있어 지금은 승인하거나 반려할 수 없습니다. 저장이 끝나면 새 회차에 결정하세요.'}
        </p>
      )}
      {approvable && held.APPROVE === 'unsaved' && (
        <div className={alertBox}>
          <p className="font-semibold">저장하지 않은 검토가 있어 승인할 수 없습니다.</p>
          {basket.entries.length > 0 && <p>담은 검토 {basket.entries.length}건을 저장하거나 비우세요. 저장하면 새 회차가 생기고 그 회차를 승인합니다.</p>}
          {forms.size > 0 && <p>담지 않고 쓰던 검토 {forms.size}건을 {openForm ? '담거나 취소하세요.' : '화면 위쪽의 알림에서 닫으세요.'}</p>}
          {openForm && <button type="button" className={button} onClick={() => onShow(openForm.claimNo - 1, openForm.index)}>쓰던 검토로 가기</button>}
        </div>
      )}
      {forbidden && <p>근거의 승인과 반려는 이 채널의 REVIEWER 이상만 할 수 있습니다. 채널 관리자에게 권한을 요청하고, 권한을 받은 뒤 이 화면을 새로 여세요.</p>}

      {/* 막히는 순간 확인을 닫는다. 두면 풀릴 때 누르지 않아도 다시 열린다 */}
      <ConfirmedAction key={`APPROVE/${held.APPROVE}`} label="근거 승인" ready={omitted === 0 || omittedRead} {...action('APPROVE')} readTarget={() => readTarget('APPROVE')}>
        <p>
          조사 회차 {no}번의 주장 {claims.length}개와 근거 {claims.reduce((sum, { evidence }) => sum + evidence.length, 0)}건, 저장된 검토, 빠진 반박{' '}
          {omitted}개를 함께 승인합니다.
        </p>
        <ul className="list-disc space-y-1 pl-5 text-sm">
          {others > 0 && <li>‘뒷받침됨’이 아닌 주장 {others}개도 들어 있습니다. 사실을 주장하는 문장이 아니라서 승인을 막지 않습니다.</li>}
          <li>작업을 만들거나 대본과 콘텐츠의 상태를 바꾸지 않습니다. 대본은 콘텐츠에서 따로 승인합니다.</li>
          <li>새 회차가 생기거나, 반려하거나, 사실 주장의 검토 기한이 지나거나, 검토한 원문의 본문이 바뀌면 무효가 됩니다. 저절로 되살아나지 않아 다시 승인해야 합니다.</li>
          {sent?.decision === 'REJECT' && sent.revision === no && sent.before === (last?.approvalId ?? null) && (
            <li>응답을 받지 못한 앞의 반려가 늦게 저장되면 이 승인이 무효가 될 수 있습니다.</li>
          )}
        </ul>
        {omitted > 0 && (
          <div className="flex flex-col items-start gap-2">
            <button type="button" className={button} onClick={() => document.getElementById(OMITTED)?.focus()}>빠진 반박 {omitted}개 보기</button>
            <label className="flex min-h-11 items-center gap-3">
              <input type="checkbox" className="size-5 shrink-0" checked={omittedRead} onChange={({ target }) => setOmittedRead(target.checked)} />
              반박이 풀리지 않은 채 빠진 주장 {omitted}개를 읽었습니다. 확인해야 승인할 수 있습니다.
            </label>
          </div>
        )}
        {note('APPROVE')}
      </ConfirmedAction>

      <ConfirmedAction key={`REJECT/${held.REJECT}`} label={effective ? '근거 승인 거두기' : '근거 반려'} {...action('REJECT')} readTarget={() => readTarget('REJECT')}>
        <p>
          조사 회차 {no}번의 근거를 반려합니다.
          {effective && ' 지금 유효한 승인이 무효가 됩니다. 같은 회차를 다시 승인해도 앞의 승인은 되살아나지 않습니다.'}
        </p>
        <ul className="list-disc space-y-1 pl-5 text-sm">
          {effective && <li>이 근거에 연결한 대본의 승인도 함께 무효가 됩니다. 대본을 근거에 연결하는 기능은 아직 없어, 지금 바뀌는 대본은 없습니다.</li>}
          {effective && <li>이 승인으로 1차 확인을 한 제작이 있으면, 완성본을 만드는 중인 합성은 실패로 끝납니다. 이어 가려면 근거를 다시 승인하고 1차 확인도 다시 해야 합니다.</li>}
          <li>주장과 근거, 저장된 검토는 그대로 남습니다. 작업을 만들거나 주제와 콘텐츠의 상태를 바꾸지 않습니다.</li>
          {(basket.entries.length > 0 || forms.size > 0) && <li>담은 검토 {basket.entries.length}건과 쓰던 검토 {forms.size}건은 저장되지 않고 이 화면에 그대로 남습니다.</li>}
        </ul>
        {note('REJECT')}
      </ConfirmedAction>
    </>
  );
}

function State({ no, last, effective }: { no: number; last: Last; effective: string | null | undefined }) {
  if (last === undefined) return null;
  if (effective) {
    return (
      <p>
        <strong>조사 회차 {no}번의 근거 승인이 지금 유효합니다.</strong>
        {last?.approvalId === effective && ` ${localTime(last.decidedAt)}에 승인했습니다.`}
      </p>
    );
  }
  if (last === null) return <p>이 주제의 근거를 승인하거나 반려한 적이 없습니다.</p>;
  const { decision, researchRevision, decidedAt } = last;
  return (
    <p>
      {localTime(decidedAt)}에 조사 회차 {researchRevision}번의 근거를 {NAMES[decision]}했습니다.
      {decision === 'APPROVE' && effective === null && (
        ' 지금은 그 승인이 유효하지 않습니다. 새 회차가 생겼거나, 사실 주장의 검토 기한이 지났거나, 검토한 원문의 본문이 바뀌었을 수 있습니다. 앞의 승인은 되살아나지 않습니다.'
      )}
    </p>
  );
}

type ProblemsProps = { problems: Problem[]; claims: ResearchRevision['claims']; effective: string | null | undefined; onShow: OnShow };

/** 이유의 글은 서버가 준 그대로다. 위치만 화면의 번호와 이름으로 바꾼다. */
function Problems({ problems, claims, effective, onShow }: ProblemsProps) {
  const found = problems.map(({ path, reason }) => {
    const index = Number(/^\/?claims\/(\d+)$/.exec(path)?.[1] ?? NaN);
    return { path, reason, index: index < claims.length ? index : null };
  });
  const list = (items: typeof found) => (
    <ul className="w-full divide-y divide-line">
      {items.map(({ path, reason, index }) => (
        <li key={path} className="flex flex-col items-start gap-1 py-2">
          {index !== null ? (
            <button type="button" className={button} onClick={() => onShow(index)}>주장 {index + 1}</button>
          ) : /^\/?omittedRefutations$/.test(path) ? (
            <button type="button" className={button} onClick={() => document.getElementById(OMITTED)?.focus()}>빠진 반박</button>
          ) : path === 'topicId' ? <span className="font-medium">주제</span> : <code>{path}</code>}
          <p>{reason}</p>
        </li>
      ))}
    </ul>
  );
  return (
    <div className={alertBox}>
      <p className="font-semibold text-danger">{effective ? '유효한 승인이 있지만, 지금 이 근거를 새로 승인할 수는 없습니다.' : '지금은 승인할 수 없습니다.'} 이유 {found.length}개</p>
      {found.some(({ index }) => index !== null && claims[index]!.verificationStatus === 'SUPPORTED') && (
        <p>‘뒷받침됨’인 주장도 여기에 나올 수 있습니다. 검토를 저장한 뒤 원문이 바뀐 것은 검증 상태에 드러나지 않습니다.</p>
      )}
      {list(found.slice(0, PROBLEMS_SHOWN))}
      {found.length > PROBLEMS_SHOWN && (
        <details className="w-full">
          <summary className="min-h-11 cursor-pointer py-3 font-medium text-accent">이유 {found.length - PROBLEMS_SHOWN}개 더 보기</summary>
          {list(found.slice(PROBLEMS_SHOWN))}
        </details>
      )}
    </div>
  );
}

function Note({ decision, value, readOnly, onChange }: { decision: Decision; value: string; readOnly: boolean; onChange: (value: string) => void }) {
  const id = useId();
  return (
    <div className="flex w-full flex-col gap-1">
      <label htmlFor={id} className="font-medium">{NAMES[decision]} 메모 (선택)</label>
      <textarea id={id} className={`${input} py-2`} rows={3} maxLength={2000} readOnly={readOnly} aria-describedby={`${id}-hint`}
        value={value} onChange={({ target }) => onChange(target.value)} />
      <p id={`${id}-hint`} className="text-sm text-muted">
        2000자까지. 결정과 함께 남고, 저장한 뒤에는 고치거나 이 화면에서 다시 볼 수 없습니다.
        {decision === 'APPROVE' && ' 그사이 다른 사람이 먼저 승인했으면 그 승인을 쓰고 이 메모는 남지 않습니다.'}
      </p>
    </div>
  );
}
