import { useId, useRef, useState, type FormEvent } from 'react';
import { flushSync } from 'react-dom';
import type { Evidence } from '@/api/research';
import { localTime } from '@/components/file-parts';
import { Meta } from '@/components/meta';
import { Choices } from '@/components/sound-parts';
import { badge, button, dangerBadge, primaryButton } from '@/components/styles';
import { TextField } from '@/components/text-field';
import { FINDINGS, RELATION_OF, RELATIONS } from './evidence';
import { keyOf, overturns, placeOf, put, same, valueProblems, valuesOf, type Finding, type Values } from './review-basket';
import { PANEL, useReviewing, type Form } from './reviewing';

const ABOUT: [Finding, string][] = [
  ['DIRECT', '원문의 이 위치가 범위와 시점, 단위까지 주장을 직접 뒷받침합니다. 서로 독립된 원천이 둘 이상이라야 ‘뒷받침됨’이 됩니다. 옮긴 글이면 같은 원자료로 묶어 하나로 셉니다. 독립인지 알 수 없으면 고르지 마세요.'],
  ['AUTHORITATIVE', '이 범위를 정하는 공식 규격이라 이 원문 하나로 충분합니다.'],
  ['PARTIAL', '주장의 일부만 확인됩니다.'],
  ['REFUTES', '원문의 내용이 주장과 어긋납니다.'],
  ['CONTEXT', '주장을 뒷받침하지도 반박하지도 않는 배경입니다.'],
  ['UNCHECKED', '아직 결론을 내리지 않았습니다.'],
];

type SlotProps = { claimId: string; claimNo: number; index: number; evidence: Evidence };

/** 근거 하나의 검토를 받아 담는다. 담기만 하고 보내지 않는다. */
export function ReviewSlot({ claimId, claimNo, index, evidence }: SlotProps) {
  const reviewing = useReviewing();
  const root = useRef<HTMLDivElement>(null);
  if (!reviewing || reviewing.locked || evidence.provider === 'FAKE') return null;

  const { facts, basket, gathered, forms, setForm, sending, update } = reviewing;
  const { sourceVersionId, locator, relation } = evidence;
  const id = { claimId, sourceVersionId, locator };
  const key = keyOf(id);
  const first = facts.spots.get(key)!;
  if (first.index !== index) return <p className="text-sm text-muted">근거 {first.index + 1}번과 같은 원문의 같은 위치라 그 근거에서 함께 검토합니다.</p>;

  const current = valuesOf(evidence.review);
  const entry = gathered.get(key);
  const form = forms.get(key);

  /** 누른 버튼이 사라지므로 이 자리로 초점을 옮긴다. */
  function change(task: () => void) {
    flushSync(task);
    root.current?.focus();
  }

  function open() {
    const initial = entry?.values ?? current;
    const saved = initial?.expiresAt ?? null;
    // 담은 뒤에 찾은 반증은 보지 못하고 한 확인이라 위치부터 다시 확인받는다
    const unseen = entry !== undefined && overturns(facts, entry) && entry.before?.finding !== 'REFUTES';
    setForm(key, {
      finding: initial?.finding ?? null, locatorConfirmed: !unseen && (initial?.locatorConfirmed ?? false), rightsConfirmed: initial?.rightsConfirmed ?? false,
      expiry: saved ? localInput(saved) : '', saved, before: entry ? entry.before : current,
    });
  }

  return (
    <div ref={root} tabIndex={-1} role="group" aria-label={`${placeOf({ claimNo, index })} 검토`} className="flex flex-col items-start gap-3">
      {form ? (
        <ReviewFields form={form} current={current} relation={relation} onChange={(next) => setForm(key, next)}
          onCancel={() => change(() => setForm(key, null))}
          onGather={(values) => change(() => {
            update((latest) => put(latest, { ...id, values, before: current }));
            setForm(key, null);
          })} />
      ) : entry ? (
        <div className="flex w-full flex-col items-start gap-2 rounded-lg border border-accent p-3">
          <p className="flex flex-wrap items-center gap-2 font-medium"><span className={badge}>저장 전 검토</span>{FINDINGS[entry.values.finding]}</p>
          <ValuesMeta values={entry.values} />
          <div className="flex flex-wrap gap-2">
            <button type="button" className={button} onClick={() => change(open)}>고치기</button>
            <button type="button" className={button} disabled={sending !== null} onClick={() => change(() => update((latest) => (
              { ...latest, entries: latest.entries.filter((other) => keyOf(other) !== key) })))}>빼기</button>
            <button type="button" className={button} onClick={() => document.getElementById(PANEL)?.focus()}>
              담은 검토 {basket.entries.length}건 보기
            </button>
          </div>
        </div>
      ) : (
        <button type="button" className={button} onClick={() => change(open)}>{current ? '다시 검토' : '검토하기'}</button>
      )}
    </div>
  );
}

export const ValuesMeta = ({ values: { locatorConfirmed, rightsConfirmed, expiresAt } }: { values: Values }) => (
  <Meta items={[
    locatorConfirmed ? '위치 확인함' : '위치 확인 안 함',
    rightsConfirmed ? '이용 권리 확인함' : '이용 권리 확인 안 함',
    expiresAt ? <>기한 <time dateTime={expiresAt}>{localTime(expiresAt)}</time></> : '기한 없음',
  ]} />
);

/** 사람이 본 뒤에 바뀐 기존 검토. 저장하면 덮인다. */
export const ChangedReview = ({ current }: { current: Values | null }) => (
  <div>
    <p><span className={dangerBadge}>기존 검토가 바뀜</span> 지금 저장된 검토: {current ? FINDINGS[current.finding] : '없음'}. 저장하면 이 기존 검토를 덮습니다.</p>
    {current && <ValuesMeta values={current} />}
  </div>
);

/** 저장은 되지만 고른 결과와 다른 상태가 되는 검토. */
export function Outcome({ values, relation }: { values: Pick<Values, 'finding' | 'locatorConfirmed'>; relation: Evidence['relation'] }) {
  const { finding, locatorConfirmed } = values;
  return (
    <div role="status" className="text-sm font-medium empty:hidden">
      {finding === 'REFUTES' && !locatorConfirmed && <p>위치를 확인하지 않은 반증이라, 이 근거만으로는 ‘반박됨’이 되지 않습니다. 위치를 확인한 다른 반증이 없으면 주장은 ‘원문 대조 전’이 됩니다.</p>}
      {RELATION_OF[finding] === 'SUPPORTS' && relation !== 'SUPPORTS' && (
        <p>‘{RELATIONS[relation]}’으로 제출된 근거라, 뒷받침한다고 검토해도 주장은 ‘뒷받침됨’이 되지 않습니다. 다른 문제가 없어도 ‘확인 전’으로 남습니다.</p>
      )}
    </div>
  );
}

/** datetime-local 은 시간대 없이 이 기기의 시각을 쓴다. */
function localInput(instant: string) {
  const at = new Date(instant);
  return new Date(at.getTime() - at.getTimezoneOffset() * 60_000).toISOString().slice(0, 16);
}

/** 읽을 수 없는 날짜는 그대로 두어 기한 검사에서 걸리게 한다. */
function toInstant(local: string) {
  const at = new Date(local);
  return Number.isNaN(at.getTime()) ? local : at.toISOString();
}

type FieldsProps = {
  form: Form; current: Values | null; relation: Evidence['relation'];
  onChange: (form: Form) => void; onGather: (values: Values) => void; onCancel: () => void;
};

function ReviewFields({ form, current, relation, onChange, onGather, onCancel }: FieldsProps) {
  const id = useId();
  const [wrong, setWrong] = useState<Partial<Record<keyof Values, string>>>({});
  const { finding, locatorConfirmed, rightsConfirmed, expiry, saved } = form;
  const refuted = current?.finding === 'REFUTES';

  function submit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    const fields = event.currentTarget;
    // 날짜나 시각만 적으면 값이 비어 기한 없음으로 보인다
    const unfinished = fields.querySelector<HTMLInputElement>('input[type="datetime-local"]')!.validity.badInput;
    // 고치지 않았으면 초까지 그대로 둔다
    const expiresAt = expiry === '' ? null : saved && expiry === localInput(saved) ? saved : toInstant(expiry);
    const values = { finding: finding ?? 'UNCHECKED', locatorConfirmed, rightsConfirmed, expiresAt };
    const problems = {
      ...valueProblems(values, current, Date.now()),
      ...(finding === null && { finding: '검토 결과를 고르세요.' }),
      ...(unfinished && { expiresAt: '날짜와 시각을 모두 적거나 지우세요.' }),
    };
    if (Object.keys(problems).length === 0) return onGather(values);
    flushSync(() => setWrong(problems));
    fields.querySelector<HTMLElement>('fieldset[aria-invalid="true"] input:not(:disabled), input[aria-invalid="true"]')?.focus();
  }

  const checkbox = (name: 'locatorConfirmed' | 'rightsConfirmed', label: string, hint?: string) => (
    <div>
      <label className="flex min-h-11 items-center gap-3">
        <input type="checkbox" className="size-5 shrink-0" checked={form[name]} onChange={(event) => onChange({ ...form, [name]: event.target.checked })}
          aria-invalid={Boolean(wrong[name])} aria-describedby={`${id}-${name}-hint ${id}-${name}`} />
        {label}
      </label>
      <p id={`${id}-${name}-hint`} className="text-sm text-muted empty:hidden">{hint}</p>
      <p id={`${id}-${name}`} className="text-sm text-danger empty:hidden">{wrong[name]}</p>
    </div>
  );

  return (
    <form noValidate onSubmit={submit} className="flex w-full min-w-0 flex-col gap-4 rounded-lg border border-line p-3">
      {!same(form.before, current) && <ChangedReview current={current} />}
      <Choices legend="검토 결과" name={`${id}-finding`} value={finding ?? ''} errors={wrong.finding ? [wrong.finding] : []}
        hint={refuted ? '지금 반증으로 검토한 근거입니다. 위치를 확인하고 다른 결과를 골라야 바꿀 수 있고, 검토를 마치지 않은 상태로는 되돌릴 수 없습니다.' : undefined}
        onChange={(value) => onChange({ ...form, finding: value as Finding })}
        options={ABOUT.map(([value, about]) => ({
          value,
          disabled: refuted && value === 'UNCHECKED',
          label: <span className="block py-2"><span className="font-medium">{FINDINGS[value]}</span>{' '}<span className="block text-sm text-muted">{about}</span></span>,
        }))} />
      <fieldset className="min-w-0">
        <legend className="font-medium">확인한 것</legend>
        {checkbox('locatorConfirmed', '저장한 원문에서 인용 위치를 확인했습니다',
          '위의 링크는 지금의 웹 페이지를 엽니다. 저장한 때와 내용이 다를 수 있으니, 인용한 글이 그 위치에 그대로 없으면 표시하지 마세요.')}
        {checkbox('rightsConfirmed', '이용 권리와 인용 범위를 확인했습니다')}
      </fieldset>
      {finding && <Outcome values={{ finding, locatorConfirmed }} relation={relation} />}
      <TextField type="datetime-local" label="기한 (선택)" max="9999-12-31T23:59" value={expiry} errors={wrong.expiresAt ? [wrong.expiresAt] : []}
        hint="이 기기의 시각입니다. 이때부터 오래된 근거로 봅니다. 비우면 기한이 없습니다."
        onChange={(event) => onChange({ ...form, expiry: event.target.value })} />
      <div className="flex flex-wrap gap-2">
        <button type="submit" className={primaryButton}>검토 담기</button>
        <button type="button" className={button} onClick={onCancel}>취소</button>
      </div>
    </form>
  );
}
