import { useQuery } from '@tanstack/react-query';
import { useDeferredValue, useMemo, useState } from 'react';
import { readSourcePages, type PageRead, type Revision, type RevisionSource } from '@/api/contents';
import type { Edit } from '@/api/revisions';
import { button, input, rows } from '@/components/styles';
import { useSession } from '@/session/auth-gate';

type Script = Pick<Edit, 'title' | 'scenes'>;
type Line = { label: string; text: string; seq: number | null };

// 화면에서 검토할 위치다. 문장 번호를 서버의 주장 ID로 쓰지 않는다.
function sentences(script: Script) {
  const segmenter = typeof Intl.Segmenter === 'function' ? new Intl.Segmenter('ko', { granularity: 'sentence' }) : null;
  const result: Line[] = [];
  function add(label: string, text: string, seq: number | null) {
    let n = 0;
    const parts = segmenter ? segmenter.segment(text) : text.split(/\n|(?<=[.!?])\s+/).map(segment => ({ segment }));
    for (const { segment } of parts) {
      if (segment.trim()) result.push({ label: `${label} · ${++n}번 문장`, text: segment.trim(), seq });
    }
  }
  add('제목', script.title, null);
  script.scenes.forEach((scene, i) => {
    const seq = i + 1;
    add(`장면 ${seq} 내레이션`, scene.narration, seq);
    add(`장면 ${seq} 자막`, scene.caption, seq);
  });
  return result;
}

function hostOf(address: string) {
  try {
    const url = new URL(address);
    if (url.protocol === 'https:' || url.protocol === 'http:') return url.hostname;
  } catch {
    return null;
  }
}

function candidates(reads: PageRead[]) {
  const pages = new Map<string, string>();
  for (const read of reads) {
    const { version } = read;
    if (read.reason !== null || read.provider !== 'HTTP' || version?.provider !== 'HTTP' || !version.versionId) continue;
    if (pages.has(version.versionId)) continue;
    // 주소의 검색어와 접근 값은 노출하지 않고 외부 문서를 자동으로 열지 않는다.
    const host = hostOf(read.finalUrl ?? read.url);
    if (!host) continue;
    pages.set(version.versionId,
      `${pages.size + 1}. ${read.title || '제목 없음'} · ${host} · 원문 버전 ${version.versionNo}${version.truncated ? ' (일부만 저장)' : ''}`);
  }
  return pages;
}

export function SentenceReview({ revision, draft }: { revision?: Revision | null; draft?: Edit }) {
  const [open, setOpen] = useState(false);
  const script = draft ?? revision;
  if (!script) return null;
  return <section aria-label="문장별 근거" className="flex min-w-0 flex-col gap-3">
    <button type="button" className={button} aria-expanded={open} onClick={() => setOpen(!open)}>
      {open ? '문장별 근거 닫기' : '문장별 근거 살펴보기'}
    </button>
    {open && <Review key={draft ? 'draft' : revision?.revisionId} script={script}
      revision={draft ? null : revision} />}
  </section>;
}

function Review({ script, revision }: { script: Script; revision?: Revision | null }) {
  const { user } = useSession();
  const source = revision?.source;
  const deferred = useDeferredValue(script);
  const lines = useMemo(() => {
    // 입력 도중 저장 한도를 크게 벗어난 붙여넣기로 편집기를 멈추지 않는다. 한 글자는 최대 두 코드 단위다.
    if (deferred.title.length > 200 || deferred.scenes.some(s => s.narration.length > 2000 || s.caption.length > 1000)) return null;
    return sentences(deferred);
  }, [deferred]);
  const pages = useQuery({
    queryKey: ['sentence-review', user.userId, revision?.revisionId, source?.conversationId, source?.messageId],
    queryFn: ({ signal }) => readSourcePages(source!, signal),
    enabled: !!source,
    gcTime: 0,
    retry: false,
  });
  const choices = useMemo(() => candidates(pages.error ? [] : pages.data ?? []), [pages.data, pages.error]);

  if (!lines) return <p>제목이나 장면을 저장 가능한 길이로 줄이면 문장별로 확인할 수 있습니다.</p>;
  return <>
    <p className="font-semibold">{revision ? `버전 ${revision.revisionNo}` : '편집 중'} · 검토할 문장 {lines.length}개</p>
    <p className="text-sm text-muted">문장별 검증 결과는 아직 조회할 수 없습니다. 대화 답변과 검색 결과만으로는 사실을 확인할 수 없습니다.</p>
    {!revision ? <p>편집 중인 내용에는 저장된 버전의 원문 후보를 적용하지 않습니다.</p>
      : !source ? <p>이 버전에 연결된 대화 답변이 없습니다.</p>
      : <SourceStatus source={source} pending={pages.isPending} failed={!!pages.error} count={choices.size}
          retry={() => void pages.refetch()} />}
    <SentenceList lines={lines} choices={choices} source={source} />
  </>;
}

function SourceStatus({ source, pending, failed, count, retry }: {
  source: RevisionSource; pending: boolean; failed: boolean; count: number; retry: () => void;
}) {
  if (failed) return <div role="alert">
    <p>답변의 원문 기록을 읽지 못했습니다. 접근 권한과 연결 상태를 확인하세요.</p>
    <button type="button" className={button} onClick={retry}>원문 기록 다시 읽기</button>
  </div>;
  if (pending) return <p role="status">답변에서 읽은 원문 기록을 불러오는 중입니다.</p>;
  return <div className="flex flex-col gap-1">
    <p>{source.sceneSeq === null ? '대본 전체' : `장면 ${source.sceneSeq}만`} · 답변에서 읽은 원문 후보 {count}개</p>
    {count > 0 ? <p className="text-sm text-muted">
      답변과 대본은 다를 수 있습니다. 대조할 원문을 문장마다 골라 보세요. 선택은 검증이나 승인에 쓰이지 않으며 닫거나 편집하면 사라집니다.
    </p> : <p>이 답변에서 대조할 수 있는 원문이 없습니다. 검색 목록, 시험 자료, 읽기에 실패한 자료는 제외합니다.</p>}
  </div>;
}

function SentenceList({ lines, choices, source }: {
  lines: Line[]; choices: Map<string, string>; source?: RevisionSource | null;
}) {
  const [selected, setSelected] = useState<Record<string, string>>({});
  const [page, setPage] = useState(0);
  const size = 20;
  const last = Math.max(0, Math.ceil(lines.length / size) - 1);
  const current = Math.min(last, page);
  return <>
    {last > 0 && <div className="flex flex-wrap items-center gap-2">
      <button type="button" className={button} disabled={!current} onClick={() => setPage(current - 1)}>이전 문장</button>
      <span aria-live="polite">{current + 1} / {last + 1}쪽</span>
      <button type="button" className={button} disabled={current === last} onClick={() => setPage(current + 1)}>다음 문장</button>
    </div>}
    <ol className={rows}>
      {lines.slice(current * size, (current + 1) * size).map(({ label, text, seq }) => {
        const inScope = source && (source.sceneSeq === null || source.sceneSeq === seq);
        const id = inScope && choices.has(selected[label]) ? selected[label] : '';
        return <li className="flex min-w-0 flex-col gap-2 py-3" key={label}>
          <div className="flex flex-wrap justify-between gap-1 text-sm">
            <strong>{label}</strong>
            <span className="text-muted">{id ? '임시 후보 선택 · 검증 미확인' : '근거 연결 미확인'}</span>
          </div>
          <p className="wrap-anywhere whitespace-pre-wrap">{text}</p>
          {source && !inScope && <p className="text-sm text-muted">이 답변의 적용 범위 밖입니다.</p>}
          {inScope && choices.size > 0 && <>
            <select className={input} aria-label={`${label} 원문 후보`} value={id}
              onChange={event => setSelected({ ...selected, [label]: event.target.value })}>
              <option value="">후보 선택 안 함</option>
              {[...choices].map(([value, title]) => <option key={value} value={value}>{title}</option>)}
            </select>
            {id && <p className="text-sm wrap-anywhere">{choices.get(id)}</p>}
          </>}
        </li>;
      })}
    </ol>
  </>;
}
