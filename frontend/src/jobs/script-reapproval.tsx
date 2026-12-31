'use client';

import { useQuery, useQueryClient } from '@tanstack/react-query';
import Link from 'next/link';
import { useEffect, useId, useRef, useState, type Dispatch, type RefObject, type SetStateAction } from 'react';
import { newKey, type ApiError } from '@/api/client';
import { getRevision, type ContentState } from '@/api/contents';
import { decideScript, getScriptDecisions, type Content, type ScriptDecisionBody } from '@/api/conversations';
import type { components } from '@/api/schema.gen';
import { ConfirmedAction } from '@/components/confirmed-action';
import { ErrorNotice } from '@/components/error-notice';
import { recoverFocus } from '@/components/focus';
import { voiceName } from '@/components/setup-readiness';
import { alertBox, button, input, section, sectionHeading } from '@/components/styles';
import { useSession } from '@/session/auth-gate';
import { UNLINKED_NOTICE } from './approval-context';
import { LastDecision, readNow, SettingsLink } from './script-review';

type Decision = components['schemas']['ScriptApprovalRequest']['decision'];
type Read = Awaited<ReturnType<typeof readReapproval>>;

/** 응답을 잃은 결정. before 는 보내기 전의 마지막 결정이고 found 는 목록에서 같은 결정을 본 것이다. 같은 내용(id)을 다시 누르면 같은 키를 쓴다. */
type Lost = { state: 'lost'; found?: boolean; decision: Decision; subjectHash: string; notes: string | null; before: string | null; id: string; key: string };
/** 구역이 사라졌다 다시 생겨도 이을 것. 위 화면이 갖는다. */
export type ReapprovalMemory = {
  revisionId: string | null;
  sent: { state: 'done'; decision: Decision; approvalId: string } | Lost | null;
  /** 보내기 직전에 다시 승인할 것이 없어졌다. at 은 그때의 콘텐츠 버전, seen 은 바뀐 뒤 처음 본 버전이다. 또 바뀌면 지난 일이다. */
  gone: { at: number; seen: number | null } | null;
  /** 응답을 잃은 결정을 확인하지 못한 채 검수를 새로 기다리게 된 콘텐츠의 버전. */
  unresolved: number | null;
  notes: string;
  /** 응답이 역할을 주지 않아 거절된 뒤에야 안다. */
  forbidden: boolean;
  /** 마지막으로 보인 콘텐츠의 버전과 확인할 것. */
  seen: string | null;
  changed: boolean;
};
export const NOTHING_SENT: ReapprovalMemory = {
  revisionId: null, sent: null, gone: null, unresolved: null, notes: '', forbidden: false, seen: null, changed: false,
};

/** 대본 검수를 지났고 업로드는 시작하지 않은 상태. 다시 승인할 수 있는지는 서버의 reapproval 이 정한다. */
const REVIEWED: ContentState[] = ['ASSETS_PENDING', 'RENDER_READY', 'RENDERING', 'REVIEW_REQUIRED', 'APPROVED'];

const RESULTS: Record<Decision, { done: string; same: string; next: string }> = {
  APPROVE: { done: '대본을 다시 승인했습니다.', same: '승인', next: '콘텐츠는 ‘파일 준비 중’ 단계부터 다시 진행합니다.' },
  REJECT: {
    done: '대본을 반려했습니다.', same: '반려',
    next: '콘텐츠는 검수 전인 ‘대본 준비됨’으로 돌아갔습니다. 대본 아래에서 검수를 다시 요청할 수 있습니다.',
  },
};

/** 결정 목록은 최근 것부터 이만큼만 온다. */
const MAX_ITEMS = 100;

async function readReapproval(contentId: string, revisionId: string, revisionNo: number, signal: AbortSignal) {
  const { items, reapproval } = await getScriptDecisions(revisionId, signal);
  // 승인 해시는 근거가 바뀌면 달라진다. 다시 승인할 것이 있을 때만 새로 읽는다
  const revision = reapproval && (await getRevision(contentId, revisionNo, signal));
  return { items, again: reapproval && revision ? { ...reapproval, revision } : null };
}

/** 사람이 확인하는 것. 하나라도 달라지면 앞의 확인으로 보내지 않는다. */
const targetOf = ({ again, items }: Read) =>
  again
    ? JSON.stringify([
        again.revision.scriptSubjectHash, again.reason, again.productionSettingsVersion, again.voiceSource, again.voiceId, !!again.problem,
        items[0]?.approvalId ?? null,
      ])
    : '';

/** 응답을 잃은 결정과 같은 것의 자리. 보내기 전의 결정까지만 본다. 목록이 거기까지 닿지 않으면 없다고 할 수 없어 null 이다. */
function findLost({ decision, subjectHash, notes, before }: Lost, items: Read['items']) {
  const end = items.findIndex(({ approvalId }) => approvalId === before);
  const newer = end < 0 ? items : items.slice(0, end);
  const at = newer.findIndex((item) => item.decision === decision && item.subjectHash === subjectHash && item.notes === notes);
  return at < 0 && end < 0 && items.length >= MAX_ITEMS ? null : at;
}

/** 앞에서 한 결정이 어떻게 됐는지. 말할 것이 없으면 null 이다. */
function resultOf({ sent, gone }: ReapprovalMemory, data: Read | undefined, state: ContentState, version: number) {
  if (sent?.state === 'done') {
    const { done, next } = RESULTS[sent.decision];
    // 반려는 검수 전으로 돌아간 동안만 알린다. 그 밖의 상태에서 목록을 아직 못 읽었으면 지난 반려일 수 있다
    if (sent.decision === 'REJECT' && state !== 'SCRIPT_READY' && !data) return null;
    // 아직 앞의 조회이면 목록에 없다. 그 뒤에 다른 결정이 있으면 지난 결과다
    return data && data.items.findIndex(({ approvalId }) => approvalId === sent.approvalId) > 0 ? null : `${done} ${next}`;
  }
  if (sent && data) {
    const { same, next } = RESULTS[sent.decision];
    const at = findLost(sent, data.items);
    if (at !== null && at >= 0) {
      return (
        `응답을 받지 못했지만 다시 읽어 보니 같은 결정(${same})이 저장돼 있습니다. 다른 사람이 한 결정인지는 알 수 없습니다. ` +
        (at > 0 ? '그 뒤에 다른 결정이 더 있습니다.' : next)
      );
    }
    // 아직 결정할 것이 남아 있으면 버튼 옆의 안내가 알린다
    if (data.again) return null;
    return at === null
      ? '응답을 받지 못했습니다. 그 뒤의 결정이 많아 보낸 결정이 저장됐는지 확인할 수 없습니다. 지금은 이 대본을 다시 승인할 것이 없습니다.'
      : '응답을 받지 못했습니다. 다시 읽어 보니 보낸 결정은 저장돼 있지 않고, 지금은 이 대본을 다시 승인할 것이 없습니다.';
  }
  return gone && (gone.seen ?? version) === version && !data?.again
    ? '보내지 않았습니다. 지금은 이 대본을 다시 승인할 것이 없습니다. 다른 사람이 먼저 결정했거나 제작 설정이 되돌려졌을 수 있습니다.'
    : null;
}

type Props = {
  content: Content;
  revisionId: string;
  revisionNo: number;
  readOnly: boolean;
  memory: ReapprovalMemory;
  onMemory: Dispatch<SetStateAction<ReapprovalMemory>>;
  /** 콘텐츠를 다시 읽게 한 거절. 구역이 사라져도 이유가 남게 위 화면이 갖는다. */
  refused: ApiError | null;
  onRefused: (error: ApiError | null) => void;
  onRefresh: () => void;
  onDenied: () => void;
  /** 이 구역에서 초점을 둔 요소. 콘텐츠를 다시 읽는 사이 이 구역이 새로 생겨도 남게 위 화면이 갖는다. */
  focusedRef: RefObject<Element | null>;
};

/** 검수를 지난 대본을 고치지 않고 다시 결정한다. 할 수 있는지와 고정될 음성은 모두 서버의 응답을 따른다. */
export function ScriptReapproval(props: Props) {
  const { content, revisionId, revisionNo, readOnly, onMemory, refused, onDenied, focusedRef } = props;
  const { contentId, version, state } = content;
  const { user } = useSession();
  const client = useQueryClient();
  const memory = props.memory.revisionId === revisionId ? props.memory : { ...NOTHING_SENT, revisionId };
  const { sent } = memory;
  const query = {
    queryKey: ['script-reapproval', user.userId, revisionId, version],
    queryFn: ({ signal }: { signal: AbortSignal }) => readReapproval(contentId, revisionId, revisionNo, signal),
  };
  const eligible = !readOnly && REVIEWED.includes(state);
  const waiting = state === 'AWAITING_SCRIPT_REVIEW';
  // 반려가 저장됐으면 상태가 바뀌어 있다. 보낸 것이 있으면 그래도 읽어 결과를 확인한다
  const { data, error, isLoading, isFetching, refetch } = useQuery({ ...query, enabled: eligible || (!!sent && !waiting) });
  const denied = error?.status === 404;
  useEffect(() => {
    if (denied) onDenied();
  }, [denied, onDenied]);

  // 저장한 뒤 아직 앞의 조회면 같은 것을 다시 누르게 하지 않는다
  const behind = sent?.state === 'done' && !data?.items.some(({ approvalId }) => approvalId === sent.approvalId);
  // 거절되면 위 화면이 이 조회를 무효로 한다. 새로 읽을 때까지 앞의 결정과 버튼을 감춘다
  const rejected = !!refused && !!client.getQueryState(query.queryKey)?.isInvalidated;
  const again = eligible && !behind && !rejected ? data?.again : null;
  const { gone } = memory;
  const lost = sent?.state === 'lost' ? sent : null;
  const found = !!lost && !!data && (findLost(lost, data.items) ?? -1) >= 0;
  useEffect(() => {
    if (!found) return;
    // 저장된 메모만 지운다. 그 뒤에 고쳐 쓴 메모는 남긴다
    onMemory((now) => now.sent?.state !== 'lost' || now.sent.found ? now : {
      ...now, sent: { ...now.sent, found: true }, notes: (now.notes.trim().normalize('NFC') || null) === now.sent.notes ? '' : now.notes,
    });
  }, [found, onMemory]);

  // 검수를 다시 기다리면 앞의 결정은 지난 일이다. 지우지 않으면 승인된 뒤 다시 나온다. 마지막 반려는 검수 화면이 보인다
  const past = waiting && !!sent;
  const unresolved = memory.unresolved === version || (waiting && !!lost && !lost.found);
  useEffect(() => {
    if (past) onMemory((now) => ({ ...now, sent: null, ...(unresolved && { unresolved: version }) }));
  }, [past, unresolved, version, onMemory]);
  useEffect(() => {
    if (gone?.seen === null && gone.at !== version) onMemory((now) => ({ ...now, gone: { ...gone, seen: version } }));
  }, [gone, version, onMemory]);

  const result = unresolved
    ? '앞에서 보낸 결정의 결과는 확인하지 못했습니다. 지금은 콘텐츠가 대본 검수를 새로 기다리고 있습니다.'
    // gone 은 버전에 묶여 있어 여기서 감추면 승인된 뒤에도 다시 나오지 않는다
    : waiting ? null : resultOf(memory, data, state, version);
  const failed = (eligible || sent?.state === 'lost') && (!data || (rejected && !isFetching)) && error && !denied ? error : null;

  // 버전이 바뀌면 구역이 새로 생겨 열어 둔 확인이 닫힌다. 말없이 닫히지 않게 앞에서 보인 것과 견준다
  const shown = again && data ? `${version}/${targetOf(data)}` : null;
  useEffect(() => {
    if (!shown) return;
    onMemory((now) => {
      const last = now.revisionId === revisionId ? now : { ...NOTHING_SENT, revisionId };
      if (last.seen === shown && !last.gone) return now;
      return { ...last, seen: shown, changed: last.changed || (last.seen !== null && last.seen !== shown), gone: null };
    });
  }, [shown, revisionId, onMemory]);

  const root = useRef<HTMLElement>(null);
  useEffect(() => {
    // 초점을 둔 것이 사라졌을 때만 옮긴다. 읽는 중이면 남은 구역이 정해질 때까지 기다린다
    if (isLoading || !focusedRef.current || focusedRef.current.isConnected) return;
    focusedRef.current = null;
    recoverFocus(root.current ?? document.getElementById('script'), null, { preventScroll: true });
  });

  // 거절되면 확인 단계를 닫아, 다시 읽은 내용을 보고 처음부터 확인받는다
  const [round, setRound] = useState(0);

  if (!again && !result && !refused && !failed) return null;
  return (
    <section
      ref={root}
      tabIndex={-1}
      aria-labelledby="script-reapproval"
      aria-describedby="script-reapproval-result"
      className={section}
      onFocus={({ target }) => void (focusedRef.current = target)}
      onBlur={({ target }) => {
        // 창만 떠난 것이면 초점은 그대로다
        if (document.activeElement !== target) focusedRef.current = null;
      }}
    >
      <div>
        <h2 id="script-reapproval" className={sectionHeading}>대본 다시 승인</h2>
        {/* 글과 함께 나타나면 낭독되지 않을 수 있어 비어 있어도 둔다 */}
        <div id="script-reapproval-result" role="status" className="flex flex-col gap-3">
          {result && <p>{result}</p>}
          {eligible && rejected && !failed && <p>승인 이력을 다시 읽고 있습니다</p>}
          {again && memory.changed && (
            <p className="rounded-lg bg-surface p-4">콘텐츠의 상태나 확인할 내용이 바뀌었습니다. 아래를 다시 확인한 뒤 결정하세요.</p>
          )}
        </div>
      </div>
      {refused && (
        <ErrorNotice error={refused}>
          <p>결정을 저장하지 않았습니다. 확인한 뒤 대본, 근거, 제작 설정이나 콘텐츠의 상태가 바뀌었을 수 있습니다. 다시 읽은 내용을 확인하세요.</p>
        </ErrorNotice>
      )}
      {failed && (
        <ErrorNotice error={failed}>
          <p>{sent?.state === 'lost' ? '보낸 결정이 저장됐는지 확인하지 못했습니다.' : '대본을 다시 승인해야 하는지 확인하지 못했습니다.'}</p>
          <button type="button" className={button} onClick={() => void refetch()}>
            다시 확인
          </button>
        </ErrorNotice>
      )}
      {again && data && (
        <Decisions
          key={round}
          {...props}
          memory={memory}
          query={query}
          read={data}
          again={again}
          onRestart={() => setRound((now) => now + 1)}
        />
      )}
    </section>
  );
}

type DecisionsProps = Props & {
  query: { queryKey: unknown[]; queryFn: (context: { signal: AbortSignal }) => Promise<Read> };
  read: Read;
  again: NonNullable<Read['again']>;
  onRestart: () => void;
};

function Decisions({
  content, revisionId, memory, onMemory, onRefused, onRefresh, onDenied, query, read, again, onRestart,
}: DecisionsProps) {
  const client = useQueryClient();
  const notesId = useId();
  const [busy, setBusy] = useState<Decision | null>(null);
  const target = targetOf(read);
  const { reason, voiceSource, voiceId, problem, revision, productionSettingsVersion } = again;
  const { forbidden } = memory;
  const invalid = reason === 'NO_EFFECTIVE_APPROVAL';
  const voice = voiceName(voiceSource, voiceId);
  const remember = (next: Partial<ReapprovalMemory>) => onMemory((now) => ({ ...(now.revisionId === revisionId ? now : memory), ...next }));

  async function readTarget() {
    const now = await readNow(client, query);
    if (!now.again) {
      // 응답을 잃은 결정이 있으면 그 결과를 보인다
      if (memory.sent?.state !== 'lost') remember({ sent: null, gone: { at: content.version, seen: null } });
      onRefresh();
    }
    return targetOf(now);
  }

  async function send(decision: Decision, token: string) {
    const notes = decision === 'REJECT' ? memory.notes.trim().normalize('NFC') : '';
    const { items } = read;
    const body = {
      decision,
      subjectVersion: revision.revisionNo,
      subjectHash: revision.scriptSubjectHash,
      // 보인 음성의 버전이다. 따로 읽은 설정으로 바꾸면 보지 않은 음성이 고정된다
      productionSettingsVersion,
      // 사람이 확인한 화면의 마지막 결정이다. 보내기 직전에 읽은 목록에서 고르면 보지 않은 결정을 봤다고 하게 된다
      lastDecisionId: items[0]?.approvalId ?? null,
      ...(notes && { notes }),
    } satisfies ScriptDecisionBody;
    const id = JSON.stringify([target, body]);
    const lost = memory.sent?.state === 'lost' ? memory.sent : null;
    // 앞의 결정이 이미 저장됐는데 같은 키로 보내면 지난 응답만 받고 지금 것은 저장되지 않는다. 저장됐으면 마지막 결정이 달라져 id 도 다르다
    const retried = lost?.id === id ? lost : null;
    const key = retried?.key ?? newKey();
    onRefused(null);
    try {
      const { approvalId } = await decideScript(revisionId, body, token, key);
      remember({ sent: { state: 'done', decision, approvalId }, gone: null, notes: '' });
    } catch (failure) {
      const { outcomeUnknown, status } = failure as ApiError;
      if (outcomeUnknown) {
        const { subjectHash } = body;
        remember({ sent: retried ?? { state: 'lost', decision, subjectHash, notes: notes || null, before: items[0]?.approvalId ?? null, id, key } });
      } else if (retried && (status === 409 || status === 422)) {
        // 같은 키를 지금 판정해 거절했으니 앞의 요청도 저장되지 않았다. 그 밖의 거절은 앞의 요청이 어떻게 됐는지 말해 주지 않는다
        remember({ sent: null });
      }
      throw failure;
    }
  }

  function onError(error: ApiError) {
    if (error.status === 409) {
      onRestart();
      onRefused(error);
    } else if (error.code === 'CHANNEL_ACCESS_DENIED') {
      remember({ forbidden: true });
    } else if (error.status === 404) {
      onDenied();
    } else if (error.outcomeUnknown || error.status === 422) {
      onRefresh();
    }
  }

  const action = (decision: Decision) => ({
    target,
    alwaysRead: true,
    readTarget,
    send: (token: string) => send(decision, token),
    onSuccess: onRefresh,
    onError,
    onBusyChange: (now: boolean) => setBusy((last) => (now ? decision : last === decision ? null : last)),
    hint: ({ outcomeUnknown }: ApiError) =>
      outcomeUnknown && <p>같은 내용으로 다시 누르면, 앞의 결정이 이미 저장됐을 때는 그 결과를 보이고 아니면 지금 저장합니다.</p>,
  });

  return (
    <>
      {invalid ? (
        <p>
          이 대본에는 지금 유효한 승인이 없습니다. 다시 승인하기 전에는 승인이 필요한 작업을 시작할 수 없습니다. 연결한 근거의 승인이 끝났을 때처럼
          대본을 고치지 않아도 이렇게 될 수 있지만, 앞 승인이 무효가 된 까닭은 이 화면에서 알 수 없습니다.
        </p>
      ) : (
        <p>
          승인한 뒤 음성 방식이나 음색이 바뀌었거나, 앞 승인에 음성이 적혀 있지 않습니다. 다시 승인하기 전에는 앞 승인에 적힌 음성을 그대로 쓰고,
          적혀 있지 않으면 음성과 제작 계획을 만들 수 없습니다.
        </p>
      )}
      <LastDecision last={read.items[0]} />
      <p>
        다시 승인하면 고정될 음성: <strong className="wrap-anywhere">{voice}</strong>
      </p>
      {problem && (
        <div className={alertBox}>
          <p className="font-semibold">지금은 다시 승인할 수 없습니다.</p>
          <p>{problem}</p>
          {/* 이유의 종류는 응답에 없다. 문장을 읽어 가르지 않고, 있을 수 있는 이유의 화면을 함께 둔다 */}
          {invalid && (
            <>
              <p>
                근거가 이유이면 근거 화면에서 승인할 수 있는지 확인하고 승인하세요. 이 대본에 연결한 조사 회차가 최근 회차가 아니면 최근 회차를
                승인해도 이 이유는 남습니다.
              </p>
              <Link href={`/topics/research?id=${content.topic.topicId}&content=${content.contentId}`} className={button}>
                연결한 근거 확인하기
              </Link>
            </>
          )}
          {voiceSource === 'APP_SPEECH' && (
            <>
              <p>음성이 이유이면 제작 설정에서 음색을 정하거나 음성 방식을 바꾸세요.</p>
              <SettingsLink channelId={content.channelId} />
            </>
          )}
        </div>
      )}
      {forbidden && (
        <p>
          대본의 승인과 반려는 이 채널의 REVIEWER 이상만 할 수 있습니다. 채널 관리자에게 권한을 요청하고, 권한을 받은 뒤 이 화면을 새로 여세요.
        </p>
      )}
      <p className="text-sm">{UNLINKED_NOTICE}</p>
      <ConfirmedAction label="대본 다시 승인" available={!problem && !forbidden && busy !== 'REJECT'} {...action('APPROVE')}>
        <p>
          버전 {revision.revisionNo}의 대본과 장면 {revision.sceneCount}개를 고치지 않고 다시 승인합니다. 함께 고정할 음성:{' '}
          <strong className="wrap-anywhere">{voice}</strong>
        </p>
        <ul className="list-disc space-y-1 pl-5 text-sm">
          <li>콘텐츠가 ‘파일 준비 중’ 단계로 돌아가고, 합성과 최종 검수는 그 뒤에 다시 거칩니다.</li>
          <li>앞 승인으로 만든 작업은 이어지지 않습니다. 아직 시작하지 않은 작업은 시작하지 않고 멈추며, 외부에 이미 보낸 요청은 끝까지 갑니다.</li>
          <li>
            시작하지 못하고 멈춘 앞의 작업은 ‘차단됨’으로 남습니다. 이런 작업은 취소하고, 결과를 모르는 작업은 대조를 마쳐야 콘텐츠를 보관할 수
            있습니다.
          </li>
        </ul>
      </ConfirmedAction>
      <ConfirmedAction label="대본 반려" available={invalid && !forbidden && busy !== 'APPROVE'} {...action('REJECT')}>
        <p>
          버전 {revision.revisionNo}의 대본을 반려합니다. 콘텐츠가 검수 전인 ‘대본 준비됨’으로 돌아갑니다. 반려한 뒤 다시 승인하려면
          대본 아래에서 검수를 먼저 요청해야 합니다.
        </p>
        <div className="flex flex-col gap-1">
          <label htmlFor={notesId} className="font-medium">반려 메모 (선택)</label>
          <textarea
            id={notesId}
            className={`${input} py-2`}
            rows={3}
            maxLength={2000}
            readOnly={busy === 'REJECT'}
            aria-describedby={`${notesId}-hint`}
            value={memory.notes}
            onChange={({ target }) => remember({ notes: target.value })}
          />
          <p id={`${notesId}-hint`} className="text-sm text-muted">2000자까지. 결정과 함께 남고 고칠 수 없습니다.</p>
        </div>
      </ConfirmedAction>
    </>
  );
}
