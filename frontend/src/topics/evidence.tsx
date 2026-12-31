import type { ReactNode } from 'react';
import type { Evidence } from '@/api/research';
import { ExternalLink, safeLink } from '@/components/external-link';
import { localTime } from '@/components/file-parts';
import { Meta } from '@/components/meta';
import { badge, dangerBadge } from '@/components/styles';

type Review = NonNullable<Evidence['review']>;

export const RELATIONS: Record<Evidence['relation'], string> = { SUPPORTS: '지지', REFUTES: '반박', CONTEXT: '배경' };
export const FINDINGS: Record<Review['finding'], string> = {
  UNCHECKED: '검토를 마치지 않음',
  DIRECT: '직접 뒷받침',
  AUTHORITATIVE: '공식 규격',
  PARTIAL: '일부만 뒷받침',
  REFUTES: '반증',
  CONTEXT: '배경 설명',
};
export const RELATION_OF: Record<Review['finding'], Evidence['relation'] | null> = {
  UNCHECKED: null, DIRECT: 'SUPPORTS', AUTHORITATIVE: 'SUPPORTS', PARTIAL: 'SUPPORTS', REFUTES: 'REFUTES', CONTEXT: 'CONTEXT',
};

/** 사람이 위치를 확인하고 반증이 아니라고 검토한 것만 풀린 반박이다. 서버가 빠진 반박을 셀 때와 같은 규칙이다. */
export const isRefuting = ({ relation, review }: Evidence) => review?.finding === 'REFUTES' ||
  (relation === 'REFUTES' && (!review?.locatorConfirmed || review.finding === 'UNCHECKED'));
export const isSettled = (evidence: Evidence) => evidence.relation === 'REFUTES' && !isRefuting(evidence);

/** 이 근거를 그대로 믿으면 안 되는 이유. 기한은 상태를 계산한 시각과 견준다. */
function problemsOf(evidence: Evidence, checkedAt: string) {
  const { provider, relation, review } = evidence;
  if (provider === 'FAKE') return ['시험 자료라 근거가 될 수 없음'];
  if (!review) return ['검토 전'];
  const reviewed = RELATION_OF[review.finding];
  return [
    review.finding === 'UNCHECKED' && FINDINGS.UNCHECKED,
    reviewed && reviewed !== relation && !isSettled(evidence) && '제출과 검토가 다름',
    review.superseded && '원문이 교체됨',
    review.expiresAt && Date.parse(review.expiresAt) <= Date.parse(checkedAt) && '기한 지남',
    !review.locatorConfirmed && '위치 확인 안 됨',
    !review.rightsConfirmed && '이용 권리 확인 안 됨',
  ].filter((problem) => typeof problem === 'string');
}

/** 판정은 직접 뒷받침하는 근거의 원자료와 주소를 센다. 둘 가운데 하나라도 같으면 근거가 여럿이어도 하나다. */
export function overlapOf(evidence: Evidence, all: Evidence[]) {
  const { review, url } = evidence;
  if (review?.finding !== 'DIRECT') return null;
  const others = all.filter((other) => other !== evidence && other.review?.finding === 'DIRECT');
  if (others.some((other) => other.review?.originId === review.originId)) return '같은 원자료, 하나로 셈';
  return others.some((other) => other.url === url) ? '같은 주소, 하나로 셈' : null;
}

/** 접은 근거에 무엇이 있는지. 펼치지 않아도 문제를 알 수 있어야 한다. */
export function tally(items: Evidence[], all: Evidence[], checkedAt: string) {
  const counts = new Map<string, number>();
  for (const item of items) {
    const names = [
      RELATIONS[item.relation],
      item.review?.finding === 'PARTIAL' && FINDINGS.PARTIAL,
      ...problemsOf(item, checkedAt),
      overlapOf(item, all),
    ];
    for (const name of names) if (name) counts.set(name, (counts.get(name) ?? 0) + 1);
  }
  return [...counts].map(([name, count]) => `${name} ${count}`).join(' · ');
}

type Props = { id: string; no: number; evidence: Evidence; overlap: string | null; checkedAt: string; children?: ReactNode };

export function EvidenceItem({ id, no, evidence, overlap, checkedAt, children }: Props) {
  const { relation, review, locator, url, provider, versionNo, fetchedAt } = evidence;
  const link = safeLink(url);
  const checked = review && review.finding !== 'UNCHECKED' ? review : null;
  return (
    <li className={`flex min-w-0 flex-col gap-2 border-l-4 pl-3 wrap-anywhere ${isRefuting(evidence) ? 'border-danger' : 'border-line'}`}>
      <p className="flex flex-wrap items-center gap-2">
        <span id={id} tabIndex={-1} className="scroll-mt-4 text-sm font-semibold">근거 {no}</span>
        {isRefuting(evidence) && <span className={dangerBadge}>반박 근거</span>}
        {isSettled(evidence) && <span className={badge}>반박으로 제출됨, 검토 결과 다름</span>}
        {problemsOf(evidence, checkedAt).map((problem) => <span key={problem} className={dangerBadge}>{problem}</span>)}
        <span className={badge}>제출한 관계: {RELATIONS[relation]}</span>
        {checked && <span className={badge}>검토 결과: {FINDINGS[checked.finding]}</span>}
      </p>
      {overlap && <p className="text-sm text-muted">{overlap}</p>}
      <div>
        <p className="text-sm text-muted">인용 위치</p>
        <p className="whitespace-pre-wrap">{locator}</p>
      </div>
      {provider !== 'FAKE' && (link ? <p><ExternalLink url={link} /></p> : <p className="text-danger">열 수 없는 주소</p>)}
      <Meta
        items={[
          `원문 버전 ${versionNo}`,
          <>저장 <time dateTime={fetchedAt}>{localTime(fetchedAt)}</time></>,
          review?.locatorConfirmed && '위치 확인됨',
          review?.rightsConfirmed && '이용 권리 확인됨',
          review?.expiresAt
            ? <>기한 <time dateTime={review.expiresAt}>{localTime(review.expiresAt)}</time></>
            : checked && '기한 없음',
        ]}
      />
      {children}
    </li>
  );
}
