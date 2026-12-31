import Link from 'next/link';
import { useState, type ReactNode } from 'react';
import { flushSync } from 'react-dom';
import type { Claim, ResearchRevision } from '@/api/research';
import { Meta } from '@/components/meta';
import { openFile } from '@/components/sound-parts';
import { alertBox, badge, button, dangerBadge, rows, section, sectionHeading } from '@/components/styles';
import { OMITTED } from './evidence-approval';
import { EvidenceItem, isRefuting, isSettled, overlapOf, tally } from './evidence';
import { ReviewSlot } from './review-form';
import { ReviewPanel } from './review-panel';

type Status = Claim['verificationStatus'];
// 문제부터 보인다. 계약에 상태가 늘면 여기서 타입 검사가 실패한다
const STATUSES: Record<Status, { name: string; about: string; problem?: true }> = {
  CONTRADICTED: { name: '반박됨', about: '원문에서 확인한 반증이 있습니다.', problem: true },
  INSUFFICIENT: { name: '근거 부족', about: '근거가 없거나, 배경 설명뿐이거나, 서로 독립된 원천이 모자랍니다.', problem: true },
  STALE: { name: '오래된 근거', about: '원문이 교체됐거나 근거의 기한이 지났습니다.', problem: true },
  UNAVAILABLE: { name: '원문 대조 전', about: '아직 검토하지 않았거나, 원문에서 인용 위치를 확인하지 못했거나, 주소가 저장한 원문과 다르거나, 시험 자료입니다.', problem: true },
  UNVERIFIED: { name: '확인 전', about: '검토를 마치지 않았거나, 이용 권리 확인이 남았거나, 제출한 관계와 검토 결과가 다르거나, 사실을 주장하는 문장이 아닙니다.' },
  PARTIAL: { name: '일부만 뒷받침됨', about: '주장의 일부 범위만 확인했습니다.' },
  SUPPORTED: { name: '뒷받침됨', about: '독립된 원천 두 개 이상이나 공식 규격이 직접 뒷받침합니다.' },
};
const TYPES: Record<Claim['type'], string> = { FACT: '사실', QUESTION: '질문', OPINION: '의견', ASSUMPTION: '가정', ANALOGY: '비유' };

const SIZE = 20;
const FOLD_AFTER = 3;
const PENDING_SHOWN = 5;

type ClaimsProps = {
  research: ResearchRevision;
  hrefOf: (revision: number) => string;
  /** 담은 검토 아래에 둘 것. 주장으로 가는 길을 받는다. */
  children: (onShow: (claim: number, evidence?: number) => void) => ReactNode;
};

export function Claims({ research, hrefOf, children }: ClaimsProps) {
  const { claims, checkedAt } = research;
  const [page, setPage] = useState(0);
  const last = Math.max(0, Math.ceil(claims.length / SIZE) - 1);
  const first = page * SIZE;

  function show(index: number, evidence?: number) {
    // 다른 쪽에 있는 주장은 그린 뒤에야 초점을 받을 수 있다
    flushSync(() => setPage(Math.floor(index / SIZE)));
    const target = document.getElementById(evidence === undefined ? `claim-${index + 1}` : `claim-${index + 1}-evidence-${evidence + 1}`);
    const folded = target?.closest('details');
    if (folded) folded.open = true;
    target?.focus();
  }

  return (
    <>
      <Summary claims={claims} onShow={(index) => show(index)} />
      <Omitted research={research} hrefOf={hrefOf} />
      <section aria-label="주장 목록" className={section}>
        <h2 className={sectionHeading}>주장 {claims.length}개</h2>
        {last > 0 && <p className="text-sm text-muted">{first + 1}~{Math.min(first + SIZE, claims.length)}번을 보고 있습니다.</p>}
        <ol className={rows}>
          {claims.slice(first, first + SIZE).map((claim, index) => (
            <ClaimItem key={claim.claimId} no={first + index + 1} claim={claim} checkedAt={checkedAt} />
          ))}
        </ol>
        {last > 0 && (
          <nav aria-label="주장 쪽 이동" className="flex flex-wrap items-center gap-2">
            <button type="button" className={button} disabled={page === 0} onClick={() => show(first - SIZE)}>이전 주장</button>
            <span aria-live="polite">{page + 1} / {last + 1}쪽</span>
            <button type="button" className={button} disabled={page === last} onClick={() => show(first + SIZE)}>다음 주장</button>
          </nav>
        )}
      </section>
      <ReviewPanel onShow={show} />
      {children(show)}
    </>
  );
}

/** 모든 쪽을 합친 수다. 뒷받침되지 않은 주장은 번호를 눌러 바로 간다. */
function Summary({ claims, onShow }: { claims: Claim[]; onShow: (index: number) => void }) {
  const numbered = claims.map((claim, index) => ({ claim, index }));
  const [contradicted, ...rest] = Object.entries(STATUSES).map(([status, group]) => ({
    ...group, jump: status !== 'SUPPORTED', found: numbered.filter(({ claim }) => claim.verificationStatus === status),
  }));
  // 검토하지 않은 반박은 상태에 나타나지 않는다
  const refuted = {
    name: '반박 근거가 있는 다른 주장',
    about: '아직 풀리지 않은 반박 근거가 있지만, 지금 상태는 반박됨이 아닙니다. 아래 상태에도 함께 셉니다.',
    problem: true,
    jump: true,
    found: numbered.filter(({ claim }) => claim.verificationStatus !== 'CONTRADICTED' && claim.evidence.some(isRefuting)),
  };
  const groups = [contradicted, ...(refuted.found.length ? [refuted] : []), ...rest];
  return (
    <section aria-label="상태별 주장 수" className={section}>
      <h2 className={sectionHeading}>상태별 주장 수</h2>
      <ul className={rows}>
        {groups.map(({ name, about, problem, jump, found }) => (
          <li key={name} className="flex flex-col gap-1 py-3">
            <p className="flex items-baseline justify-between gap-3">
              <span className={problem && found.length ? 'font-semibold text-danger' : 'font-medium'}>{name}</span>
              <span className="shrink-0 tabular-nums">{found.length}개</span>
            </p>
            {found.length > 0 && <p className="text-sm text-muted">{about}</p>}
            {jump && found.length > 0 && (
              <ul className="flex max-h-48 flex-wrap gap-2 overflow-y-auto p-1">
                {found.map(({ index }) => (
                  <li key={index}>
                    <button type="button" className="min-h-11 rounded-lg bg-surface px-3 hover:bg-surface-strong" onClick={() => onShow(index)}>
                      주장 {index + 1}
                    </button>
                  </li>
                ))}
              </ul>
            )}
          </li>
        ))}
      </ul>
    </section>
  );
}

function Omitted({ research, hrefOf }: { research: ResearchRevision; hrefOf: (revision: number) => string }) {
  const { omittedRefutations: items, omittedRefutationCount: count } = research;
  if (count === 0 && items.length === 0) return null;
  const pending = items.filter(({ confirmed }) => !confirmed);
  const shown = [...items.filter(({ confirmed }) => confirmed), ...pending.slice(0, PENDING_SHOWN)];
  const folded = pending.slice(PENDING_SHOWN);
  const list = (claims: typeof items) => (
    <ul className="w-full divide-y divide-line">
      {claims.map(({ researchRevision, claimId, version, statement, scope, refutingEvidenceCount, confirmed }) => (
        <li key={`${claimId}:${version}`} className="flex flex-col gap-1 py-3">
          <span className={`text-sm font-semibold ${confirmed ? 'text-danger' : ''}`}>{confirmed ? '사람이 반증으로 확인함' : '반박으로 제출됨, 확인 전'}</span>
          <p className="font-semibold whitespace-pre-wrap">{statement}</p>
          <p className="text-sm whitespace-pre-wrap text-muted">범위: {scope}</p>
          <p className="text-sm">반박 근거 {refutingEvidenceCount}건</p>
          <Link href={hrefOf(researchRevision)} className={openFile}>마지막으로 있던 회차 {researchRevision} 보기</Link>
        </li>
      ))}
    </ul>
  );
  return (
    <section aria-label="빠진 반박" className={`${alertBox} min-w-0 wrap-anywhere`}>
      <h2 id={OMITTED} tabIndex={-1} className={`scroll-mt-4 ${sectionHeading} text-danger`}>반박이 풀리지 않은 채 빠진 주장 {count}개</h2>
      <p>
        앞 회차에서 반박 근거가 붙은 주장입니다. 문장을 고치거나 뺐다가 다시 넣은 주장도 앞의 반박이 이어지지 않아 여기에 남습니다.
      </p>
      {count > items.length && <p className="font-semibold">{count}개 중 {items.length}개만 보입니다.</p>}
      {list(shown)}
      {folded.length > 0 && (
        <details className="w-full">
          <summary className="min-h-11 cursor-pointer py-3 font-medium text-accent">확인 전인 주장 {folded.length}개 더 보기</summary>
          {list(folded)}
        </details>
      )}
    </section>
  );
}

function ClaimItem({ no, claim, checkedAt }: { no: number; claim: Claim; checkedAt: string }) {
  const { claimId, statement, scope, type, verificationStatus, evidence } = claim;
  const { name, about, problem } = STATUSES[verificationStatus];
  const numbered = evidence.map((item, index) => ({ item, index }));
  const refuting = numbered.filter(({ item }) => isRefuting(item));
  const settled = numbered.filter(({ item }) => isSettled(item));
  const others = numbered.filter(({ item }) => !isRefuting(item) && !isSettled(item));
  const shown = [...refuting, ...settled, ...others.slice(0, FOLD_AFTER)];
  const folded = others.slice(FOLD_AFTER);
  const list = (items: typeof numbered) => items.map(({ item, index }) => (
    <EvidenceItem key={index} id={`claim-${no}-evidence-${index + 1}`} no={index + 1} evidence={item}
      overlap={overlapOf(item, evidence)} checkedAt={checkedAt}>
      <ReviewSlot claimId={claimId} claimNo={no} index={index} evidence={item} />
    </EvidenceItem>
  ));
  return (
    <li className="flex min-w-0 flex-col gap-3 py-5 wrap-anywhere">
      <div className="flex flex-col gap-2">
        <h3 id={`claim-${no}`} tabIndex={-1} className="flex scroll-mt-4 flex-wrap items-center gap-2 font-semibold">
          주장 {no} <span className={problem ? dangerBadge : badge}>{name}</span>
        </h3>
        <p className="text-sm text-muted">{about}</p>
        <p className="font-semibold whitespace-pre-wrap">{statement}</p>
        <p className="text-sm whitespace-pre-wrap text-muted">범위: {scope}</p>
        <Meta items={[`유형: ${TYPES[type]}`, `근거 ${evidence.length}건`, refuting.length > 0 && `반박 근거 ${refuting.length}건`]} />
      </div>
      {evidence.length === 0 && <p>연결된 근거가 없습니다.</p>}
      {shown.length > 0 && <ul className="flex flex-col gap-5">{list(shown)}</ul>}
      {folded.length > 0 && (
        <details>
          <summary className="min-h-11 cursor-pointer py-3 font-medium text-accent">
            근거 {folded.length}건 더 보기 · {tally(folded.map(({ item }) => item), evidence, checkedAt)}
          </summary>
          <ul className="flex flex-col gap-5">{list(folded)}</ul>
        </details>
      )}
    </li>
  );
}
