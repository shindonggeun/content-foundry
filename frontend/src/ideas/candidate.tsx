import type { Candidate, Detail } from '@/api/topics';
import { localTime } from '@/components/file-parts';
import { badge } from '@/components/styles';

export const states = { OPEN: '검토 전', SELECTED: '선택됨', HOLD: '보류 중', REJECTED: '제외됨' };
const names = {
  INTEREST: '관심', GENERAL_RELEVANCE: '일상 관련성', EDUCATIONAL_VALUE: '교육적 가치',
  VISUAL_POTENTIAL: '시각화 가능성', EVIDENCE_ACCESS: '근거 접근성',
};
const kinds = { RSS: 'RSS', CSV: 'CSV', MANUAL: '직접 입력', IDEA: '아이디어 메모' };

export function Score({ score }: Pick<Candidate, 'score'>) {
  return <span className="text-sm font-medium tabular-nums text-muted">
    {score.knownMaximum ? `확인 점수 ${score.points} / ${score.knownMaximum}점` : '점수 미확인'}
  </span>;
}

function safeLink(value: string | null) {
  if (!value || !/^https?:\/\//i.test(value)) return;
  try {
    const url = new URL(value);
    if (!url.username && !url.password) return url;
  } catch {
    return;
  }
}

export function Breakdown({ candidate, signals }: Detail) {
  return <div className="grid gap-6 sm:grid-cols-2">
    <section>
      <h4 className="mb-2 font-semibold">점수와 이유</h4>
      <ul className="space-y-3 text-sm">
        {candidate.score.components.map(({ item, points, maximum, reason }) => (
          <li key={item}>
            <div className="flex justify-between gap-2 font-medium">
              <span>{names[item]}</span><span className="tabular-nums">{points === null ? '미확인' : `${points} / ${maximum}점`}</span>
            </div>
            {points !== null && <div className="my-1 h-1 rounded-full bg-surface-strong">
              <div className="h-full rounded-full bg-accent" style={{ width: `${100 * points / maximum}%` }} />
            </div>}
            <p className="text-muted">{reason}</p>
          </li>
        ))}
      </ul>
    </section>
    <section>
      <h4 className="font-semibold">출처 {signals.length > 1 && <span className={badge}>같은 후보에 묶인 기록 {signals.length}건</span>}</h4>
      <p className="mt-1 text-sm text-muted">관심을 보여 주는 기록입니다. 사실 확인은 따로 필요합니다.</p>
      {!signals.length && <p className="mt-3">출처 기록이 없습니다.</p>}
      <ul className="mt-3 max-h-80 space-y-4 overflow-y-auto text-sm">
        {signals.map(signal => {
          const url = safeLink(signal.link);
          return <li key={signal.signalId} className="space-y-1">
            <p className="font-medium">{kinds[signal.kind]} {signal.source?.name}</p>
            <p>{signal.title}</p>
            {url && <a href={url.href} rel="noopener noreferrer" target="_blank"
              className="inline-flex min-h-11 max-w-full items-center text-accent underline">{url.host} ↗</a>}
            <p className="text-muted">수집 {localTime(signal.observedAt)}</p>
          </li>;
        })}
      </ul>
    </section>
  </div>;
}
