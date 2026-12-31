import { useRef, useState, type ReactNode } from 'react';
import { updatePoolPolicy, type AccountBudget, type Budgets, type PoolPolicy, type QuotaPool } from '@/api/budgets';
import type { ApiError } from '@/api/client';
import { ConfirmedAction } from '@/components/confirmed-action';
import { alertBox } from '@/components/styles';
import { TextField } from '@/components/text-field';
import { amount, BLOCKS, decimal, exceeds, kindName, latestOf, MAX_CHARACTERS, needsObservation, siblingsOf, unitName, usedOnce, usedUp } from './pool';

type Shared = {
  account: AccountBudget;
  pool: QuotaPool;
  describedBy: string;
  /** 서버의 지금 값을 새로 읽는다. */
  readLatest: () => Promise<Budgets>;
  /** 바꾼 응답을 화면에 바로 넣고 다시 조회한다. */
  save: (changed: QuotaPool) => void;
  /** 권한을 잃었다. 앞서 읽은 값을 감춘다. */
  deny: (error: ApiError) => void;
};

export function PoolPolicySection({ ended, ...shared }: Shared & { ended: boolean }) {
  const { account, pool } = shared;
  const { appLimit, blockedReason, unit } = pool;
  const blocked = blockedReason !== null;
  const [text, setText] = useState('');
  const [saved, setSaved] = useState<QuotaPool | null>(null);
  const [changingLimit, setChangingLimit] = useState(false);
  const limit = decimal(text);
  const tooMany = limit !== null && unit === 'CHARACTERS' && exceeds(limit, MAX_CHARACTERS);
  const problem = text.trim() === '' ? undefined :
    limit === null ? '쉼표 없이 정수 12자리, 소수 9자리까지 적으세요.' :
      tooMany ? `글자 수 한도는 ${amount(MAX_CHARACTERS, unit)}까지입니다.` :
        limit === appLimit ? '지금 상한과 같습니다.' : undefined;
  // 끝난 기간에 쓴 양은 다음 기간의 상한에서 빠지지 않는다
  const full = !ended && limit !== null && usedUp(limit, pool);
  const continues = !usedOnce(pool);
  const alsoBlocked = siblingsOf(account.pools, pool).filter((other) => other.blockedReason).map(kindName).join(', ');
  const onSaved = (next: QuotaPool) => {
    setText('');
    setSaved(next);
  };

  return (
    <details>
      <summary className="min-h-11 cursor-pointer py-2.5 font-medium">상한과 막힘 바꾸기</summary>
      <div className="flex flex-col gap-4 rounded-lg border border-line p-4">
        <p className="text-sm text-muted">바꾸려면 최근 2단계 인증이 필요합니다.{continues && ' 바꾼 값은 다음 기간도 이어받습니다.'}</p>
        <TextField label={`새 상한 (${unitName(unit)})`} inputMode="decimal" value={text} readOnly={changingLimit} errors={problem ? [problem] : []}
          hint={`지금 상한 ${amount(appLimit, unit)}. 0 이면 아무것도 예약하지 않습니다.`} onChange={({ target }) => setText(target.value)} />
        {/* 상한만 바꿀 때도 막힘을 함께 보낸다. 지금 값을 보내지 않으면 막힌 한도가 풀린다 */}
        <PolicyAction {...shared} label="상한 바꾸기" next={{ appLimit: limit ?? appLimit, blocked }}
          available={limit !== null && !problem} onSaved={onSaved} onBusyChange={setChangingLimit}>
          <p className="font-semibold">앱 상한 {amount(appLimit, unit)} → {amount(limit ?? appLimit, unit)}</p>
          {limit !== null && exceeds(appLimit, limit)
            ? <Stops continues={continues} when={full ? '쓴 양과 예약이 이미 새 상한에 닿아, 지금부터 ' : '쓴 양과 예약이 새 상한에 닿으면 '} />
            : <p>앱 상한만 늘어납니다. 공급사에 남은 양이 늘지는 않습니다.{full && ' 쓴 양과 예약이 새 상한에도 닿아 있어 새 예약은 계속 거절됩니다.'}</p>}
          {blocked && <p>이 한도는 막힌 채로 남습니다. 상한을 바꿔도 풀리지 않습니다.</p>}
        </PolicyAction>
        <PolicyAction {...shared} label={blocked ? '막은 한도 풀기' : '한도 막기'} next={{ appLimit, blocked: !blocked }} onSaved={onSaved}>
          <p className="font-semibold">{blocked ? '막힘 → 열림' : '열림 → 막힘'} · 상한은 {amount(appLimit, unit)} 그대로</p>
          {!blocked && <Stops continues={continues} />}
          {blocked && blockedReason !== 'MANUAL' && (
            <div className={alertBox}>
              <p className="font-semibold text-danger">원인을 먼저 확인하세요</p>
              <p>{BLOCKS[blockedReason] ?? blockedReason}. 공급사의 사용 내역과 청구를 확인하지 않고 풀면 같은 일이 되풀이될 수 있습니다.</p>
              <p>더 쓴 양은 이 화면의 실사용과 현금에 없을 수 있습니다.{needsObservation(account.sourceMode) && ' 풀기 전에 공급사에 남은 양을 새로 적으세요.'}</p>
            </div>
          )}
          {blocked && (alsoBlocked
            ? <p className="font-semibold">같은 단위의 다른 한도({alsoBlocked})도 막혀 있습니다. 그것도 풀어야 다시 예약할 수 있습니다.</p>
            : <p>막힘만 풉니다. 남은 양을 모르거나 모자라면 예약은 계속 거절되고, 멈춘 작업을 다시 시작하지도 않습니다.</p>)}
        </PolicyAction>
        {saved && saved.id === pool.id && saved.version === pool.version && (
          <p role="status">바꿨습니다. 상한 {amount(saved.appLimit, unit)}, {saved.blockedReason ? '막힘' : '열림'}</p>
        )}
      </div>
    </details>
  );
}

function Stops({ when = '', continues }: { when?: string; continues: boolean }) {
  return (
    <ul className="list-disc pl-5">
      <li>{when}새 예약이 거절되어, 이 한도를 쓰는 작업이 실패하거나 멈춥니다.</li>
      <li>이미 보낸 요청은 취소되지 않고, 쓴 양은 그대로 정산합니다.</li>
      {continues && <li>다음 기간도 이어받습니다.</li>}
    </ul>
  );
}

type ActionProps = Shared & {
  label: string;
  next: PoolPolicy;
  available?: boolean;
  onSaved: (pool: QuotaPool) => void;
  onBusyChange?: (busy: boolean) => void;
  children: ReactNode;
};

/** 확인한 version 과 바꿀 값에 확인을 묶는다. 둘 중 하나가 달라지면 다시 확인받는다. */
const targetOf = (pool: QuotaPool | undefined, next: PoolPolicy) => [pool?.id, pool?.version, next.appLimit, next.blocked].join(' ');

function PolicyAction({ account, pool, describedBy, readLatest, save, deny, label, next, available, onSaved, onBusyChange, children }: ActionProps) {
  const sent = useRef(next);
  const [compared, setCompared] = useState<'reading' | 'same' | 'different' | 'unread'>('reading');

  // 다음 기간이 시작했으면 그 기간의 id 가 나와 앞의 확인을 쓰지 않는다
  const current = async () =>
    latestOf((await readLatest()).accounts.find(({ id }) => id === account.id)?.pools ?? [], pool);

  async function failed(error: ApiError) {
    if (error.code === 'CHANNEL_ACCESS_DENIED') return deny(error);
    setCompared('reading');
    const now = await current().catch(() => null);
    if (!error.outcomeUnknown) return;
    const same = now?.appLimit === sent.current.appLimit && (now.blockedReason !== null) === sent.current.blocked;
    setCompared(!now ? 'unread' : same ? 'same' : 'different');
  }

  return (
    <ConfirmedAction
      label={label}
      describedBy={describedBy}
      available={available}
      target={targetOf(pool, next)}
      readTarget={async () => targetOf(await current(), next)}
      alwaysRead
      onBusyChange={onBusyChange}
      send={(csrfToken) => {
        sent.current = next;
        return updatePoolPolicy(pool.id, pool.version, next, csrfToken);
      }}
      onSuccess={(changed) => {
        save(changed);
        onSaved(changed);
      }}
      onError={(error) => void failed(error)}
      hint={(error) => {
        if (error.code === 'VERSION_CONFLICT') return <p>바꾸지 않았습니다. 다른 곳에서 먼저 바꿨거나 새 기간이 시작했습니다. 다시 읽은 값을 확인하세요.</p>;
        if (!error.outcomeUnknown) return null;
        return <p>{{
          reading: '보낸 값과 비교하려고 다시 읽고 있습니다.',
          same: '다시 읽어 보니 보낸 값과 같습니다. 다시 보내지 않아도 됩니다.',
          different: '다시 읽어 보니 보낸 값과 다릅니다. 위의 상한과 막힘을 확인하고 정하세요.',
          unread: '다시 읽지 못했습니다. 화면 위의 다시 읽기를 누르고 상한과 막힘을 보낸 값과 비교하세요.',
        }[compared]}</p>;
      }}
    >
      {children}
    </ConfirmedAction>
  );
}
