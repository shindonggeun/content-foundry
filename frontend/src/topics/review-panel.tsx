import { useQueryClient } from '@tanstack/react-query';
import { memo, useId, useRef, useState, type ReactNode } from 'react';
import { flushSync } from 'react-dom';
import { ApiError } from '@/api/client';
import { reviewResearch, type ResearchReviewCreate } from '@/api/research';
import { ConfirmStep, settle, useConfirmStep } from '@/components/confirm-step';
import { ErrorNotice } from '@/components/error-notice';
import { ExternalLink, safeLink } from '@/components/external-link';
import { Choices } from '@/components/sound-parts';
import { alertBox, button, input, primaryButton, rows, section, sectionHeading } from '@/components/styles';
import { useNow } from '@/components/use-now';
import { draftKey, dropSent } from '@/conversations/drafts';
import { useSession } from '@/session/auth-gate';
import { recheckSession } from '@/session/session';
import { FINDINGS } from './evidence';
import {
  askedBy, bodyOf, bytesOf, entryProblems, KEEP, keyOf, MAX_BODY_BYTES, overturns, placeOf, readableDetails, reviewChanged, reviewOf,
  sourceName, sourceUse, targetsOf, type Basket, type Entry, type Facts, type Question,
} from './review-basket';
import { ChangedReview, Outcome, ValuesMeta } from './review-form';
import { basketName, ClearAll, LEFT, PANEL, useReviewing } from './reviewing';

type OnShow = (claim: number, evidence: number) => void;

/** 담은 검토와 원천을 모아 한 번에 저장한다. */
export function ReviewPanel({ onShow }: { onShow: OnShow }) {
  const reviewing = useReviewing();
  if (!reviewing || reviewing.locked) return null;
  const { basket, sending, update } = reviewing;
  const count = basket.entries.length;
  return (
    <section aria-labelledby={PANEL} className={section}>
      <h2 id={PANEL} tabIndex={-1} className={`scroll-mt-4 ${sectionHeading}`}>담은 검토 {count}건</h2>
      <p className="text-sm text-muted">
        원문을 본 결과를 근거마다 담은 뒤 여기에서 한 번에 저장합니다. 담은 것은 이 기기에만 남고, 저장은 이 채널의 REVIEWER 이상이 할 수 있습니다.
      </p>
      {count > 0 && <Save onShow={onShow} />}
      {count > 0 && <ClearAll count={count} available={sending === null} onClear={() => update((latest) => ({ ...latest, entries: [] }))} />}
    </section>
  );
}

/** 확인받은 그대로다. 보내는 사이 더 담아도 확인 단계는 보낸 것을 보인다. */
type Sent = { text: string; basket: Basket; questions: Question[]; body: ResearchReviewCreate };
/** error 가 없으면 응답의 주제가 다른 것이다. */
type Failure = { text: string; error: ApiError | null; originRefused: boolean };

function Save({ onShow }: { onShow: OnShow }) {
  const { topicId, facts, basket, questions, text, forms, sending, setSending, update, onSaved, refresh } = useReviewing()!;
  const { user, csrfToken } = useSession();
  const client = useQueryClient();
  const { body: sent, setBody, notice, setNotice, once, heading } = useConfirmStep<Sent, Failure>();
  const [tried, setTried] = useState(false);
  // 누른 때의 판정과 화면의 표시가 같은 시각을 쓴다
  const [pressedAt, setPressedAt] = useState(0);
  const now = Math.max(useNow(), pressedAt);
  const root = useRef<HTMLDivElement>(null);
  // 확인하는 사이 담은 것이 바뀌었으면 확인부터 다시 받는다
  const confirming = sent?.text === (sending ?? text) ? sent : null;
  if (sent && !confirming) setBody(null);

  const body = bodyOf(facts, basket);
  const tooLarge = bytesOf(body) > MAX_BODY_BYTES;
  const open = [...forms.keys()].filter((key) => facts.spots.has(key));
  // 최근 회차가 바뀌었다. 새 회차를 읽으면 이 화면이 새로 열린다
  const locked = notice?.error?.code === 'VERSION_CONFLICT';

  /** 저장할 수 없으면 이유를 보이고 그 자리로 간다. */
  function blocked() {
    const at = Date.now();
    if (open.length === 0 && !tooLarge && questions.every(({ problem }) => !problem) &&
      basket.entries.every((entry) => entryProblems(facts, entry, at).length === 0)) return false;
    flushSync(() => {
      setPressedAt(at);
      setTried(true);
      setBody(null);
    });
    if (open.length > 0) {
      const { claimNo, index } = facts.spots.get(open[0]!)!;
      onShow(claimNo - 1, index);
      const form = document.activeElement?.closest('li')?.querySelector('form');
      form?.querySelector<HTMLElement>(form.querySelector(':checked') ? 'input:checked' : 'input:not(:disabled)')?.focus();
    } else {
      root.current?.querySelector<HTMLElement>('[data-wrong] button, fieldset[aria-invalid="true"] input:not(:disabled), select[aria-invalid="true"], [data-too-large]')?.focus();
    }
    return true;
  }

  const send = ({ text, body }: Sent) => once(async () => {
    if (sending !== null || blocked()) return;
    setNotice(null);
    setSending(text);
    const name = basketName(topicId);
    const key = draftKey(user.userId, name, text);
    const { value, error } = await settle(reviewResearch(topicId, body, csrfToken, key));
    setSending(null);
    if (value?.topicId === topicId) {
      dropSent(user.userId, name, key);
      return onSaved(value.researchRevision);
    }
    if (!error?.outcomeUnknown) setBody(null);
    if (!error) return setNotice({ text, error: null, originRefused: false });
    const asked = askedBy(error.details, facts);
    if (asked.length > 0) update((latest) => ({ ...latest, asked: [...new Set([...latest.asked, ...asked])] }));
    setNotice({ text, error: readable(error, body, facts), originRefused: error.details.some(({ path }) => path.startsWith('/sources')) });
    if (error.code === 'VERSION_CONFLICT') refresh();
    await recheckSession(client, error);
  });

  return (
    <div ref={root} className="flex flex-col gap-5">
      <ul className={rows}>
        {basket.entries.map((entry) => (
          <EntryRow key={keyOf(entry)} facts={facts} entry={entry} now={now} onShow={onShow}
            onRemove={confirming || locked ? null : () => {
              flushSync(() => update((latest) => ({ ...latest, entries: latest.entries.filter((other) => keyOf(other) !== keyOf(entry)) })));
              document.getElementById(PANEL)?.focus();
            }} />
        ))}
      </ul>

      {questions.length > 0 && !confirming && !locked && (
        <div className="flex flex-col gap-4">
          <h3 className="font-semibold">원문의 원천 {questions.length}개</h3>
          <div className={alertBox}>
            <p className="font-semibold text-danger">원천은 한 번 정하면 바꿀 수 없습니다.</p>
            <p>
              독립인지 확인하지 못했으면 ‘{FINDINGS.DIRECT}’으로 검토하지 마세요. 다른 결과로 검토하는 원문은 이미 정해진 원천을 그대로 쓸 수
              있습니다.
            </p>
          </div>
          <details open={facts.sources.size <= SOURCES_OPEN}>
            <summary className="min-h-11 cursor-pointer py-3 font-medium text-accent">이 회차의 원문 {facts.sources.size}개</summary>
            <ul className="list-disc space-y-1 pl-5 text-sm wrap-anywhere">
              {[...facts.sources].map(([id, { name }]) => <li key={id}>{name} · {sourceUse(facts, id)}</li>)}
            </ul>
          </details>
          {questions.map((question) => <OriginQuestion key={question.id} question={question} tried={tried} facts={facts} basket={basket} update={update} />)}
        </div>
      )}

      <h3 ref={heading} tabIndex={-1} className="scroll-mt-4 font-semibold">{confirming ? '저장하기 전에 확인하세요' : '저장'}</h3>
      {notice && (notice.error ? (
        <ErrorNotice error={notice.error}>
          <Hint error={notice.error} sameText={notice.text === text} originRefused={notice.originRefused} />
          {locked && <button type="button" className={button} onClick={refresh}>최근 회차 다시 읽기</button>}
        </ErrorNotice>
      ) : (
        <p role="alert" className={alertBox}>응답의 주제가 이 주제와 달라 저장됐는지 확인할 수 없습니다. ‘상태 다시 확인’으로 최근 회차를 확인하세요.</p>
      ))}
      {tried && open.length > 0 && (
        <p role="alert" className={alertBox}>담지 않고 쓰던 검토가 {open.length}건 있습니다. 담거나 취소한 뒤 저장하세요.</p>
      )}
      {tooLarge && (
        <p role="alert" data-too-large tabIndex={-1} className={alertBox}>
          담은 검토가 한 번에 보낼 수 있는 크기(64KiB)를 넘어 저장할 수 없습니다. 일부를 빼고 저장한 다음 나머지를 나눠 저장하세요.
        </p>
      )}
      {confirming ? (
        <ConfirmStep action="검토 저장" busy={sending !== null} locked={false} onBack={() => setBody(null)} onConfirm={() => void send(confirming)}
          facts={[['저장할 검토', `${confirming.basket.entries.length}건`], ['새로 정하는 원천', `원문 ${decidedOf(facts, confirming).length}개`]]}>
          <Summary facts={facts} sent={confirming} />
        </ConfirmStep>
      ) : sending !== null ? (
        <p role="status">앞서 누른 저장이 끝나기를 기다리고 있습니다. 끝나면 이어서 저장할 수 있습니다.</p>
      ) : !locked && (
        <button type="button" className={primaryButton} onClick={() => blocked() || setBody({ text, basket, questions, body })}>담은 검토 저장</button>
      )}
    </div>
  );
}

const SOURCES_OPEN = 5;
const decidedOf = ({ sources }: Facts, { basket, questions }: Sent) =>
  questions.filter(({ id }) => sources.get(id)!.known === null && basket.origins[id] !== KEEP);

/** 되돌리기 어려운 것부터 적는다. */
function Summary({ facts, sent }: { facts: Facts; sent: Sent }) {
  const { entries, origins, base } = sent.basket;
  const overturned = entries.filter((entry) => overturns(facts, entry));
  const changed = entries.filter((entry) => reviewChanged(facts, entry)).length;
  return (
    <>
      {overturned.length > 0 && (
        <div className={alertBox}>
          <p className="font-semibold text-danger">찾아 둔 반증 {overturned.length}건이 다른 결과로 바뀝니다.</p>
          <ul>
            {overturned.map((entry) => (
              <li key={keyOf(entry)}>{placeOf(facts.spots.get(keyOf(entry))!)}: {FINDINGS.REFUTES} → {FINDINGS[entry.values.finding]}</li>
            ))}
          </ul>
        </div>
      )}
      {changed > 0 && <p>담은 뒤 기존 검토가 바뀐 근거가 {changed}건 있습니다. 저장하면 담은 검토로 바뀝니다.</p>}
      {sent.questions.length > 0 && (
        <ul className="list-disc space-y-1 pl-5 wrap-anywhere">
          {sent.questions.map(({ id }) => {
            const origin = origins[id];
            return (
              <li key={id}>
                {sourceName(facts, id)}: {origin === KEEP ? '이미 정해진 원천을 그대로 씀' : origin ? `${sourceName(facts, origin)} 원문과 같은 원자료` : '따로 된 원자료'}
              </li>
            );
          })}
        </ul>
      )}
      {decidedOf(facts, sent).length > 0 && <p className="font-semibold text-danger">원천은 한 번 정하면 바꿀 수 없습니다.</p>}
      <p>회차 {base}번은 그대로 두고 새 조사 회차를 만듭니다. 근거나 대본의 승인이 아니고, 지금 유효한 근거 승인이 있으면 무효가 되어 새 회차에 다시 승인해야 합니다.</p>
    </>
  );
}

/** 공용 오류 상자는 path 를 그대로 보이므로 위치만 화면의 번호와 이름으로 바꿔 넘긴다. */
function readable(error: ApiError, body: ResearchReviewCreate, facts: Facts): ApiError {
  const { status, code, message, traceId, details, retryAfterSeconds } = error;
  if (code === null || traceId === null || details.length === 0) return error;
  return new ApiError(status, { code, message, traceId, details: readableDetails(details, body, facts) }, retryAfterSeconds);
}

function Hint({ error, sameText, originRefused }: { error: ApiError; sameText: boolean; originRefused: boolean }): ReactNode {
  if (error.outcomeUnknown) {
    return sameText
      ? <p>저장됐는지 알 수 없습니다. 다시 눌러도 하나만 저장됩니다.</p>
      : <p>앞서 보낸 검토가 저장됐는지 알 수 없습니다. 이미 저장됐으면 고친 내용은 저장되지 않고 새 회차가 생겼다고 알립니다.</p>;
  }
  if (error.code === 'VERSION_CONFLICT') return <p>그 사이 새 회차가 생겼습니다. 담은 검토는 이 기기에 남아 있습니다. {LEFT}</p>;
  if (error.code === 'CONTENT_STATE_CONFLICT') return <p>보관한 채널이라 저장할 수 없습니다. 채널을 복원한 뒤 다시 저장하세요. 담은 검토는 남아 있습니다.</p>;
  if (error.code === 'CHANNEL_ACCESS_DENIED') return <p>원문 검토는 이 채널의 REVIEWER 이상만 저장할 수 있습니다. 채널 관리자에게 권한을 요청하세요. 담은 검토는 남아 있습니다.</p>;
  if (originRefused) {
    return (
      <p>
        이미 정해진 원천과 맞지 않으면, 그 원문에서 ‘이미 정해진 원천이 있으면 그대로 씁니다’를 고르세요. 그 답이 없으면 맞는 원문을 고르거나
        검토 결과를 ‘{FINDINGS.DIRECT}’이 아닌 것으로 바꾸세요. 원천을 정하지 않은 원문이라고 하면, 가리킨 원문에 따로 된 원자료인지 답하세요.
      </p>
    );
  }
  if (error.details.some(({ path }) => path === '주제')) return <p>보류하거나 제외한 주제에는 검토를 저장할 수 없습니다. 담은 검토는 남아 있습니다.</p>;
}

type RowProps = { facts: Facts; entry: Entry; now: number; onShow: OnShow; onRemove: (() => void) | null };

function EntryRow({ facts, entry, now, onShow, onRemove }: RowProps) {
  const { claimNo, index, evidence } = facts.spots.get(keyOf(entry))!;
  const place = placeOf({ claimNo, index });
  const problems = entryProblems(facts, entry, now);
  return (
    <li className="flex min-w-0 flex-col items-start gap-1 py-3 wrap-anywhere" data-wrong={problems.length > 0 || undefined}>
      <button type="button" className="min-h-11 text-left font-medium text-accent underline underline-offset-4" onClick={() => onShow(claimNo - 1, index)}>
        {place}
      </button>
      <p>{sourceName(facts, entry.sourceVersionId)} · <span className="font-medium">{FINDINGS[entry.values.finding]}</span></p>
      <ValuesMeta values={entry.values} />
      <Outcome values={entry.values} relation={evidence.relation} />
      {reviewChanged(facts, entry) && <ChangedReview current={reviewOf(facts, entry)} />}
      {problems.map((problem) => <p key={problem} className="text-danger">{problem} 이 근거로 가서 고치세요.</p>)}
      {onRemove && <button type="button" className={button} aria-label={`${place} 빼기`} onClick={onRemove}>빼기</button>}
    </li>
  );
}

const SAME = 'same';
const SEPARATE = 'separate';

type OriginProps = { question: Question; tried: boolean; facts: Facts; basket: Basket; update: (change: (basket: Basket) => Basket) => void };

/** 원천을 추측해 고르지 않는다. 사람이 답을 하나 골라야 한다. 선택지가 많아 담은 것이 바뀔 때만 다시 그린다. */
const OriginQuestion = memo(function OriginQuestion({ question: { id, mayKeep, pointed, problem }, tried, facts, basket, update }: OriginProps) {
  const fieldId = useId();
  const answer = basket.origins[id];
  const link = safeLink(facts.sources.get(id)!.url);
  const same = typeof answer === 'string' && answer !== KEEP;
  const targets = targetsOf(facts, basket, id);
  const error = problem && (tried || !problem.missing) ? problem.reason : null;
  const decide = (origin: string | null) => update((latest) => ({ ...latest, origins: { ...latest.origins, [id]: origin } }));
  return (
    <div className="flex flex-col gap-1 rounded-lg border border-line p-3 wrap-anywhere">
      <Choices legend={sourceName(facts, id)} name={`${fieldId}-origin`} errors={error && !same ? [error] : []}
        hint={`쓰인 곳: ${sourceUse(facts, id)}${pointed ? '. 다른 원문이 이 원문을 가리키고 있어 다시 다른 원문을 가리킬 수 없습니다. 모두 같은 원자료면 모두 한 원문을 고르세요.' : ''}`}
        value={answer === undefined ? '' : answer === null ? SEPARATE : same ? SAME : KEEP}
        onChange={(value) => decide(value === SEPARATE ? null : value === KEEP ? KEEP : '')}
        options={[
          { value: SEPARATE, label: '이 회차의 다른 원문과 따로 된 원자료임을 확인했습니다' },
          { value: SAME, label: '다음 원문과 같은 원자료입니다', disabled: !same && (pointed || targets.length === 0) },
          ...(mayKeep ? [{ value: KEEP, label: (
            <span className="block py-2">이미 정해진 원천이 있으면 그대로 씁니다{' '}
              <span className="block text-sm text-muted">새로 정하지 않습니다. 정해진 원천이 없으면 저장할 때 서버가 알려 주고, 그때 골라야 합니다.</span>
            </span>
          ) }] : []),
        ]}>
        {same && (
          <div className="flex flex-col gap-1">
            <label htmlFor={`${fieldId}-target`} className="text-sm">같은 원자료인 원문</label>
            <select id={`${fieldId}-target`} className={input} value={targets.includes(answer) ? answer : ''} onChange={(event) => decide(event.target.value)}
              aria-invalid={error !== null} aria-describedby={`${fieldId}-target-error`}>
              <option value="">원문 선택</option>
              {targets.map((target) => <option key={target} value={target}>{sourceName(facts, target)} · {sourceUse(facts, target)}</option>)}
            </select>
            <p id={`${fieldId}-target-error`} className="text-sm text-danger empty:hidden">{error}</p>
          </div>
        )}
      </Choices>
      {link && <p className="text-sm">원문 열기 <ExternalLink url={link} /></p>}
    </div>
  );
});
