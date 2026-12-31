import { createContext, useCallback, useContext, useEffect, useMemo, useRef, useState, useSyncExternalStore, type ReactNode } from 'react';
import { flushSync } from 'react-dom';
import type { ResearchRevision } from '@/api/research';
import { ConfirmedAction } from '@/components/confirmed-action';
import { recoverFocus } from '@/components/focus';
import { alertBox, button, sectionHeading } from '@/components/styles';
import { readDraft, useDraft, writeDraft } from '@/conversations/drafts';
import { useSession } from '@/session/auth-gate';
import { carry, factsOf, keyOf, parseBasket, questionsOf, tidy, type Basket, type Entry, type Facts, type Finding, type Question, type Values } from './review-basket';

/** 근거를 새 탭에서 보고 돌아오면 화면이 다시 불릴 수 있어, 담은 검토를 대화의 초안과 같은 저장소에 둔다. */
export const basketName = (topicId: string) => `research-review-${topicId}`;
export const PANEL = 'gathered-reviews';
/** 응답을 잃었거나 보내는 사이 더 담았으면 남은 것에 이미 저장된 검토가 섞여 있을 수 있다. */
export const LEFT = '그 가운데 이미 저장된 것이 있는지는 최근 회차에서 다시 확인하면 가려냅니다.';

/** 담기 전의 입력. before 는 입력을 연 때의 검토, saved 는 처음 채운 기한이다. */
export type Form = {
  finding: Finding | null; locatorConfirmed: boolean; rightsConfirmed: boolean; expiry: string; saved: string | null; before: Values | null;
};
/** sending 은 보내고 응답을 기다리는 글이다. */
type Progress = { forms: ReadonlyMap<string, Form>; sending: string | null };
export type Work = ReturnType<typeof createWork>;

/** 쪽을 옮기거나 회차가 바뀌어 화면이 새로 그려져도 쓰던 입력과 보내는 중인 것을 둔다. 이 기기에 저장하지는 않는다. */
export function createWork() {
  let progress: Progress = { forms: new Map(), sending: null };
  const listeners = new Set<() => void>();
  const change = (next: Partial<Progress>) => {
    progress = { ...progress, ...next };
    listeners.forEach((listener) => listener());
  };
  return {
    get: () => progress,
    setForm(key: string, form: Form | null) {
      const forms = new Map(progress.forms);
      if (form) forms.set(key, form);
      else forms.delete(key);
      change({ forms });
    },
    setSending: (sending: string | null) => change({ sending }),
    subscribe(listener: () => void) {
      listeners.add(listener);
      return () => void listeners.delete(listener);
    },
  };
}

/** 저장하지 않은 검토가 남았는지는 basket, locked, forms, sending 을 모두 봐야 안다. */
type Shared = {
  topicId: string;
  facts: Facts;
  basket: Basket;
  /** 다른 회차에서 담은 것이 있거나, 방금 저장한 회차를 아직 읽지 못했다. 이 회차로는 아무것도 정하지 않는다. */
  locked: boolean;
  questions: Question[];
  gathered: Map<string, Entry>;
  /** 저장해 둔 글 그대로. 같은 글이면 같은 멱등 키로 보낸다. */
  text: string;
  /** 담지 않은 입력. */
  forms: ReadonlyMap<string, Form>;
  setForm: Work['setForm'];
  sending: string | null;
  setSending: Work['setSending'];
  update: (change: (basket: Basket) => Basket) => void;
  onSaved: (revision: number) => void;
  refresh: () => void;
};

const Context = createContext<Shared | null>(null);
/** null 은 최근 회차를 보는 중이 아니라는 뜻이지 담은 검토가 없다는 뜻이 아니다. */
export const useReviewing = () => useContext(Context);

const empty = (base: number): Basket => ({ base, entries: [], origins: {}, asked: [] });
const save = (userId: string, name: string, basket: Basket) =>
  writeDraft(userId, name, basket.entries.length > 0 ? JSON.stringify(basket) : '');

type Props = {
  topicId: string;
  research: ResearchRevision;
  work: Work;
  /** 이 화면에서 마지막으로 저장한 회차. */
  saved: number | null;
  onSaved: (revision: number) => void;
  refresh: () => void;
  children: ReactNode;
};

/** 최근 회차의 검토를 모은다. 다른 회차에서 담은 것은 사람이 다시 확인할 때까지 고치지도 저장하지도 못하게 한다. */
export function Reviewing({ topicId, research, work, saved, onSaved, refresh, children }: Props) {
  const { user } = useSession();
  const name = basketName(topicId);
  const { text } = useDraft(user.userId, name);
  const { forms, sending } = useSyncExternalStore(work.subscribe, work.get, work.get);
  const facts = useMemo(() => factsOf(research), [research]);
  const stored = useMemo(() => parseBasket(text, facts), [text, facts]);
  const no = research.researchRevision;
  const unread = saved !== null && saved > no;
  const locked = unread || (stored !== null && stored.base !== no);
  const [carried, setCarried] = useState<(ReturnType<typeof carry> & { from: number }) | null>(null);
  const [reread, setReread] = useState(false);
  const top = useRef<HTMLDivElement>(null);

  const seen = useRef({ locked, carried });
  useEffect(() => {
    const before = seen.current;
    seen.current = { locked, carried };
    if (carried !== before.carried) top.current?.focus();
    // 담던 자리가 사라졌다. 처음 열 때는 초점을 옮기지 않는다
    else if (locked && !before.locked && !unread) recoverFocus(top.current, null);
  }, [locked, carried, unread]);

  // 쓰던 입력이 바뀔 때마다 원천을 다시 따지지 않게 나눠 둔다
  const basket = useMemo(() => stored ?? empty(no), [stored, no]);
  const questions = useMemo(() => (locked ? [] : questionsOf(facts, basket)), [locked, facts, basket]);
  const gathered = useMemo(() => new Map(basket.entries.map((entry) => [keyOf(entry), entry])), [basket]);
  const update = useCallback((change: (basket: Basket) => Basket) => {
    // 다른 탭이 그사이 담은 것 위에 더한다
    const latest = parseBasket(readDraft(user.userId, name).text, facts) ?? empty(no);
    if (latest.base === no) save(user.userId, name, tidy(facts, change(latest)));
  }, [user.userId, name, facts, no]);
  const shared: Shared = {
    topicId, facts, basket, locked, questions, gathered, text, forms, sending, update, onSaved, refresh,
    setForm: work.setForm, setSending: work.setSending,
  };

  const behind = !unread && stored !== null && stored.base > no;
  const closed = behind || unread ? [] : [...forms.keys()].filter((key) => !facts.spots.has(key));

  return (
    <>
      <div ref={top} tabIndex={-1} className="flex flex-col gap-3 empty:hidden">
        {unread && (
          <div className="flex flex-col items-start gap-2">
            <p role="status">저장한 회차 {saved}번을 읽고 있습니다. 여기 보이는 것은 그 앞의 회차입니다.</p>
            <button type="button" className={button} onClick={refresh}>다시 읽기</button>
          </div>
        )}
        {behind && (
          <div role="alert" className={alertBox}>
            <h2 className={`${sectionHeading} text-danger`}>이 화면이 앞선 회차를 보고 있습니다</h2>
            <p>회차 {stored.base}번에서 담은 검토 {stored.entries.length}건이 이 기기에 남아 있습니다. 최근 회차를 다시 읽으면 이어서 할 수 있습니다.</p>
            <button type="button" className={button} onClick={() => {
              setReread(true);
              refresh();
            }}>최근 회차 다시 읽기</button>
            {/* 다시 읽어도 앞선 회차면 이어 갈 회차가 없다 */}
            {reread && (
              <ClearAll count={stored.entries.length} available={sending === null} onClear={() => writeDraft(user.userId, name, '')} />
            )}
          </div>
        )}
        {locked && !behind && !unread && stored && (
          <div role="alert" className={alertBox}>
            <h2 className={`${sectionHeading} text-danger`}>그 사이 회차 {no}번이 생겼습니다</h2>
            <p>
              회차 {stored.base}번에서 담은 검토 {stored.entries.length}건이 이 기기에 남아 있습니다. {LEFT} 새 회차에도 같은 주장과 근거가
              있는 것만 옮깁니다.
            </p>
            <button type="button" className={button} onClick={() => {
              const result = carry(stored, facts);
              save(user.userId, name, result.basket);
              setCarried({ ...result, from: stored.base });
            }}>새 회차에서 다시 확인</button>
            <ClearAll count={stored.entries.length} available={sending === null} onClear={() => writeDraft(user.userId, name, '')} />
          </div>
        )}
        {closed.length > 0 && (
          <div role="alert" className={alertBox}>
            <p>담지 않고 쓰던 검토 {closed.length}건은 이 회차에 같은 근거가 없어 닫혔습니다.</p>
            <button type="button" className={button} onClick={() => closed.forEach((key) => work.setForm(key, null))}>알림 닫기</button>
          </div>
        )}
        {!locked && carried?.basket.base === no && (carried.moved === 0 || stored) && (
          <div role="status" className="flex flex-col gap-1 rounded-lg bg-surface p-4">
            <p className="font-semibold">회차 {carried.from}번에서 담은 검토 {carried.moved}건을 옮겼습니다.</p>
            {carried.missing > 0 && <p>{carried.missing}건은 새 회차에 같은 근거가 없어 옮기지 못했습니다.</p>}
            {carried.saved > 0 && <p>{carried.saved}건은 새 회차에 이미 같은 검토로 저장돼 있어 뺐습니다.</p>}
            {carried.moved > 0 && <p>아래 ‘담은 검토’에서 바뀐 것을 확인하세요.{questions.length > 0 && ' 원천은 다시 골라야 합니다.'}</p>}
          </div>
        )}
      </div>
      <Context value={shared}>{children}</Context>
    </>
  );
}

export function ClearAll({ count, available, onClear }: { count: number; available: boolean; onClear: () => void }) {
  return (
    <ConfirmedAction label="모두 비우기" available={available} onSuccess={() => {}} onError={() => {}} send={async () => {
      flushSync(onClear);
      document.getElementById(PANEL)?.focus();
    }}>
      <p>담은 검토 {count}건과 원천의 답을 이 기기에서 지웁니다. 되돌릴 수 없습니다.</p>
    </ConfirmedAction>
  );
}

/** 앞선 회차에는 담는 자리가 없다. 남아 있는 것만 알린다. */
export function Held({ topicId, research, work }: { topicId: string; research: ResearchRevision; work: Work }) {
  const { user } = useSession();
  const { text } = useDraft(user.userId, basketName(topicId));
  const { forms } = useSyncExternalStore(work.subscribe, work.get, work.get);
  const basket = useMemo(() => parseBasket(text, factsOf(research)), [text, research]);
  if (!basket && forms.size === 0) return null;
  return (
    <div role="alert" className={alertBox}>
      {basket && <p>회차 {basket.base}번에서 담은 검토 {basket.entries.length}건이 이 기기에 남아 있습니다. {LEFT}</p>}
      {forms.size > 0 && <p>담지 않고 쓰던 검토 {forms.size}건은 최근 회차에서 이어 쓸 수 있습니다.</p>}
    </div>
  );
}
