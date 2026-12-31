'use client';

import { useQuery, useQueryClient } from '@tanstack/react-query';
import Link from 'next/link';
import { useEffect, useId, useRef, type ReactNode } from 'react';
import {
  getBudgets, listProviderAccounts,
  type AccountBudget, type Budgets, type OpenRequest, type ProviderAccount, type QuotaPool, type SourceMode,
} from '@/api/budgets';
import { ApiError } from '@/api/client';
import { ErrorNotice } from '@/components/error-notice';
import { ExternalLink, safeLink } from '@/components/external-link';
import { localTime } from '@/components/file-parts';
import { recoverFocus } from '@/components/focus';
import { Meta } from '@/components/meta';
import { Facts, openFile } from '@/components/sound-parts';
import { alertBox, badge, button, dangerBadge, heading, row, rows, section, sectionHeading } from '@/components/styles';
import { useNow } from '@/components/use-now';
import { useSession } from '@/session/auth-gate';
import { recheckSession, reloadSession } from '@/session/session';
import { ObservationForm } from './observation-form';
import {
  amount, availability, BLOCKS, exactTime, grouped, hasEnded, kindName, latestOf, needsObservation, newest, notStarted, poolName, refusal,
  siblingsOf, unitName, usedOnce,
} from './pool';
import { PoolPolicySection } from './pool-policy';

const MODES: Record<SourceMode, string> = {
  MOCK: '모의 · 실제 한도가 아님', MANUAL_IMPORT: '사람이 공급사에서 가져옴', LOCAL: '이 서버에서 실행', OFFICIAL_API: '공급사 API',
};
const CAPABILITIES: Record<string, string> = { RESEARCH: '조사', IMAGE: '이미지', SPEECH: '음성' };
const STATES: Record<OpenRequest['state'], string> = {
  RESERVED: '아직 보내지 않음', SUBMITTED: '보냈을 수 있음', UNKNOWN: '접수나 사용량을 모름',
};

export function QuotaScreen() {
  const { user } = useSession();
  return (
    <>
      <h1 className={heading}>한도</h1>
      {/* 화면 안내일 뿐이다. 권한은 서버가 403 으로 판단한다 */}
      {user.admin ? <Quotas userId={user.userId} /> : <p>관리자만 한도를 볼 수 있습니다</p>}
    </>
  );
}

const isPast = ({ pools }: AccountBudget, pool: QuotaPool) => latestOf(pools, pool) !== pool;

/** 403 은 실패가 아니라 값으로 둔다. 그 뒤의 조회가 다른 이유로 실패해도 앞서 읽은 값이 다시 보이지 않는다. */
const orDenied = (error: ApiError) => {
  if (error.status === 403) return error;
  throw error;
};
const granted = <T,>(data: T | ApiError | undefined) => (data instanceof ApiError ? undefined : data);

function Quotas({ userId }: { userId: string }) {
  const client = useQueryClient();
  const queryKey = ['budgets', userId];
  type Read = Budgets | ApiError;
  const budgets = useQuery({
    queryKey,
    queryFn: async ({ signal }): Promise<Read> => {
      const read = await getBudgets(signal).catch(orDenied);
      return read instanceof ApiError ? read : newest(granted(client.getQueryData<Read>(queryKey)), read);
    },
    // 이 기기의 시계가 바뀌면 흐른 시간을 알 수 없다. 켜 둔 화면에 오래된 숫자가 남지 않게 다시 읽는다
    refetchInterval: 3 * 60_000,
    refetchOnWindowFocus: 'always',
  });
  const accounts = useQuery({
    queryKey: ['provider-accounts', userId], queryFn: ({ signal }) => listProviderAccounts(signal).catch(orDenied),
  });
  const now = useNow(10_000);

  const denied = [budgets.data, accounts.data].find((data) => data instanceof ApiError);
  const overview = denied ? undefined : granted(budgets.data);
  const priced = denied ? undefined : granted(accounts.data)?.items;
  const failed = budgets.error ?? accounts.error;

  const again = useRef<HTMLButtonElement>(null);
  const lostRight = useRef(false);
  useEffect(() => {
    // 누른 버튼이 값과 함께 사라진다
    if (denied && lostRight.current) recoverFocus(again.current, null);
    lostRight.current = false;
  }, [denied]);
  function deny(error: ApiError) {
    lostRight.current = true;
    client.setQueryData<Read>(queryKey, error);
    void reloadSession(client);
  }

  const reload = () => client.invalidateQueries({ queryKey });
  async function readLatest() {
    try {
      // 조회 캐시를 거치면 끊긴 조회나 뒤로 간 시계 때문에 앞의 값을 새 값으로 받을 수 있다
      const read = await getBudgets();
      client.setQueryData<Read>(queryKey, (known) => newest(granted(known), read));
      return read;
    } catch (failure) {
      const error = failure as ApiError;
      if (error.status === 403) deny(error);
      void recheckSession(client, error);
      throw error;
    }
  }
  function save(changed: QuotaPool) {
    // 받은 시각은 그대로 둔다. 새로 고치면 asOf 뒤로 흐른 시간을 잃는다
    const updatedAt = client.getQueryState(queryKey)?.dataUpdatedAt;
    client.setQueryData<Read>(queryKey, (known) => !known || known instanceof ApiError ? known : {
      ...known,
      accounts: known.accounts.map((account) => ({
        // 응답이 늦게 오는 사이 다른 변경을 읽었으면 그것이 최신이다
        ...account, pools: account.pools.map((pool) => (pool.id === changed.id && pool.version <= changed.version ? changed : pool)),
      })),
    }, { updatedAt });
    void reload();
  }
  // 이 기기의 시계가 틀려도 되게, 서버의 asOf 에 받은 뒤 흐른 시간만 더한다
  const serverTime = (at: number) => Date.parse(overview?.asOf ?? '') + Math.max(0, at - budgets.dataUpdatedAt);

  const shown: (AccountBudget | ProviderAccount)[] | undefined = overview?.accounts ?? priced;
  return (
    <>
      <p className="text-sm text-muted">
        한 요청은 단위가 같은 한도 모두에 들어가고, 하나라도 막히거나 모자라면 예약하지 않습니다. 그래서 한도끼리 더하지 않습니다. 이 화면은 공급사에 묻지 않고 저장된 값만 읽습니다.
      </p>
      {overview && <p>{exactTime(overview.asOf)}에 읽은 값</p>}
      {/* 결과와 상관없이 같은 자리에 두어 누른 뒤에도 초점이 남는다 */}
      <button ref={again} type="button" className={button} onClick={() => void Promise.all([budgets.refetch(), accounts.refetch()])}>
        {failed || denied ? '다시 시도' : '다시 읽기'}
      </button>
      {denied && <ErrorNotice error={denied}><p>관리자 권한을 확인할 때까지 값을 감춥니다.</p></ErrorNotice>}
      {failed && (
        <ErrorNotice error={failed}>
          {budgets.error && (
            <p>{overview ? '새로 읽지 못했습니다. 아래는 위의 시각에 읽은 값이라 지금과 다를 수 있습니다.' : '한도와 사용량을 읽지 못했습니다.'}</p>
          )}
          {accounts.error && <p>가격을 읽지 못했습니다.</p>}
        </ErrorNotice>
      )}
      {budgets.isPending && <p role="status">한도를 불러오는 중입니다</p>}
      {shown?.length === 0 && <p>공급사 계정이 없습니다. 계정과 첫 한도를 등록하는 화면은 아직 없어 서버에서 등록해야 합니다.</p>}
      {shown?.map((account) => (
        <Account key={account.id} account={account} prices={priced?.find(({ id }) => id === account.id)?.prices}>
          {'pools' in account && (
            <>
              <Cash account={account} />
              {account.pools.length === 0 && <p>한도가 없습니다. 한도가 없으면 예약하지 않습니다.</p>}
              {[...account.pools].sort((a, b) => Number(isPast(account, a)) - Number(isPast(account, b))).map((pool) => {
                const shared = { account, pool, now: serverTime(now) };
                const ended = hasEnded(pool, shared.now);
                // 관측이 새 기간을 열어 id 가 바뀌어도 적은 결과가 그 자리에 남는다
                return isPast(account, pool) ? <Pool key={pool.id} {...shared} /> : (
                  <Pool key={`${pool.poolKind} ${pool.unit}`} {...shared}>
                    {(describedBy) => (ended && usedOnce(pool)) || (
                      <>
                        {needsObservation(account.sourceMode) && !notStarted(pool, shared.now) && (
                          <ObservationForm accountId={account.id} pool={pool} describedBy={describedBy}
                            serverNow={() => serverTime(Date.now())} reload={reload} deny={deny} />
                        )}
                        <PoolPolicySection account={account} pool={pool} describedBy={describedBy} ended={ended}
                          readLatest={readLatest} save={save} deny={deny} />
                      </>
                    )}
                  </Pool>
                );
              })}
            </>
          )}
        </Account>
      ))}
      {overview && <OpenRequests requests={overview.unresolvedRequests} truncated={overview.unresolvedRequestsTruncated} accounts={overview.accounts} />}
    </>
  );
}

type AccountProps = { account: AccountBudget | ProviderAccount; prices?: ProviderAccount['prices']; children: ReactNode };

function Account({ account, prices, children }: AccountProps) {
  const id = useId();
  return (
    <section aria-labelledby={id} className={section}>
      <div className="flex min-w-0 flex-col gap-2 wrap-anywhere">
        <h2 id={id} className={sectionHeading}>{account.provider} · {account.label}</h2>
        <p className="flex flex-wrap gap-2">
          <span className={badge}>{MODES[account.sourceMode] ?? account.sourceMode}</span>
          {!account.enabled && <span className={dangerBadge}>꺼진 계정 · 새로 예약하지 않음</span>}
        </p>
      </div>
      {children}
      {prices && <Prices prices={prices} />}
    </section>
  );
}

/** USD 로 세는 한도는 공급사의 잔액일 수 있어 현금과 따로 적는다. */
function Cash({ account: { cash, cashUnknownSettlements } }: { account: AccountBudget }) {
  return (
    <div>
      <p>정산한 현금 · {cash.map(({ currency, settled }) => `${grouped(settled)} ${currency}`).join(', ') || '알려 준 정산 없음'}</p>
      {cashUnknownSettlements > 0 && <p className="text-danger">현금을 알려 주지 않은 정산 {cashUnknownSettlements}건은 위에 넣지 못했습니다.</p>}
    </div>
  );
}

type PoolProps = { account: AccountBudget; pool: QuotaPool; now: number; children?: (describedBy: string) => ReactNode };

function Pool({ account, pool, now, children }: PoolProps) {
  const id = useId();
  const { sourceMode, enabled } = account;
  const { unit, blockedReason, observation } = pool;
  const available = availability(sourceMode, pool, now);
  const value = 'known' in available
    ? `${amount(available.known, unit)}${sourceMode === 'MOCK' ? ' (모의 값)' : ''}` : `알 수 없음 · ${available.unknown}`;
  const others = children ? siblingsOf(account.pools, pool).flatMap((other) => {
    const reason = refusal(sourceMode, other, now);
    return reason ? [`같은 단위의 ${kindName(other)} ${reason}`] : [];
  }) : [];
  const stopped = [!enabled && '꺼진 계정', blockedReason && '막힌 한도', ...others].filter(Boolean).join(', ');
  const observed = needsObservation(sourceMode);

  return (
    <article aria-labelledby={id} className="flex min-w-0 flex-col gap-3 rounded-xl border border-line p-4 wrap-anywhere">
      <h3 id={id} className="font-semibold">{poolName(pool)}{!children && ' · 지난 기간'}</h3>
      <Facts facts={[
        ['쓸 수 있는 양', stopped
          ? <><strong className="text-danger">지금은 쓸 수 없음 · {stopped}</strong><span className="block text-sm text-muted">그 이유를 빼고 계산한 값 · {value}</span></>
          : <strong>{value}</strong>],
        ...(blockedReason ? [['막힌 이유', BLOCKS[blockedReason] ?? blockedReason] as [string, string]] : []),
        ['기간', `${localTime(pool.startsAt)}부터 ${localTime(pool.endsAt)} 전까지`],
        ['앱 상한', amount(pool.appLimit, unit)],
        ['예약', `${amount(pool.reservedEstimate, unit)} (결과를 기다리는 요청의 예상 최대)`],
        ['결과 모름', `${amount(pool.unknownEstimate, unit)} (결과를 모르는 요청의 예상 최대)`],
        ['실사용', amount(pool.settledActual, unit)],
        ['마지막 확인', observation ? (
          <>남은 양 {amount(observation.providerRemaining, unit)}<span className="block text-sm text-muted">
            {exactTime(observation.observedAt)} · 공급사 화면에서 사람이 보고 입력</span></>
        ) : observed ? '이 기간에 확인한 값이 없습니다' : '필요 없음'],
      ]} />
      {unit === 'USD' && <p className="text-sm text-muted">USD 는 이 한도를 세는 단위입니다. 공급사 크레딧일 수 있고, 현금으로 낸 돈이 아닙니다.</p>}
      {!children && <p>새 기간이 시작한 한도입니다. 닫히지 않은 요청이 남아 보이며, 값을 적거나 바꿀 수 없습니다.</p>}
      {children && hasEnded(pool, now) && (
        <p>{usedOnce(pool) ? '기간이 끝났습니다. 한 번 쓰는 한도라 다시 열리지 않습니다.' : <>기간이 끝났습니다. {observed
          ? '지금 남은 양을 적으면 새 기간이 열립니다. 새로 시작한 기간 안에서 본 값이어야 합니다.' : '다음 예약 때 새 기간이 열립니다.'} 되풀이하지 않는 한도는 다시 열리지 않습니다.</>}</p>
      )}
      {children?.(id)}
    </article>
  );
}

function Prices({ prices }: { prices: ProviderAccount['prices'] }) {
  if (prices.length === 0) return <p>적용 중인 가격이 없습니다. 가격이 없는 모델은 예약하지 않습니다.</p>;
  return (
    <details>
      <summary className="min-h-11 cursor-pointer py-2.5 font-medium">가격 {prices.length}개</summary>
      <ul className={rows}>
        {prices.map((price) => {
          const { model, capability, unit, sourceUrl } = price;
          const link = safeLink(sourceUrl);
          return (
            <li key={`${model} ${capability} ${unit}`} className={`${row} wrap-anywhere`}>
              <strong>{model} · {CAPABILITIES[capability] ?? capability}</strong>
              <span>{price.cashFree ? `현금이 들지 않음 · ${unitName(unit)} 단위` : price.pricePerUnit && price.currency
                ? `${unitName(unit)} 하나에 ${grouped(price.pricePerUnit)} ${price.currency} · 현금이 드는 요청은 아직 예약하지 않음` : '가격을 알 수 없음'}</span>
              <Meta items={[`${localTime(price.checkedAt)}에 공급사 문서에서 확인`, `${localTime(price.effectiveAt)}부터 적용`]} />
              {link ? <ExternalLink url={link} /> : <span className="text-sm text-muted">{sourceUrl ? '출처 주소를 안전하게 열 수 없음' : '출처를 적지 않음'}</span>}
            </li>
          );
        })}
      </ul>
    </details>
  );
}

function OpenRequests({ requests, truncated, accounts }: { requests: OpenRequest[]; truncated: boolean; accounts: AccountBudget[] }) {
  const id = useId();
  return (
    <section aria-labelledby={id} className={section}>
      <h2 id={id} className={sectionHeading}>닫히지 않은 요청</h2>
      <p className="text-sm text-muted">결과가 정해지지 않아 한도를 잡고 있는 요청입니다. 오래된 것부터 보입니다. 이 화면에서는 읽기만 합니다.</p>
      {truncated && <p role="status" className={alertBox}>{requests.length}개까지만 보입니다. 뒤에 더 있습니다.</p>}
      {requests.length === 0 ? <p>닫히지 않은 요청이 없습니다.</p> : (
        <ul className={rows}>
          {requests.map((request) => (
            <li key={request.id} className={`${row} wrap-anywhere`}>
              <strong>{request.model} · {CAPABILITIES[request.capability] ?? request.capability}</strong>
              <span>{STATES[request.state] ?? request.state}{request.accepted && ' · 공급사가 접수한 기록 있음'}</span>
              <span>예상 최대 {amount(request.estimatedMax, request.unit)}</span>
              <Meta items={[
                `${request.provider} · ${accounts.find((account) => account.id === request.accountId)?.label ?? '다른 계정'}`,
                MODES[request.sourceMode] ?? request.sourceMode, localTime(request.createdAt), `요청 키 ${request.requestKey}`,
              ]} />
              {request.jobId && <Link href={`/jobs/view?id=${request.jobId}`} className={openFile}>작업 보기</Link>}
            </li>
          ))}
        </ul>
      )}
    </section>
  );
}
