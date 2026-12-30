'use client';

import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import Link from 'next/link';
import { useSearchParams } from 'next/navigation';
import { useEffect, useRef, useState } from 'react';
import type { Revision } from '@/api/contents';
import { denied } from '@/api/jobs';
import { editContent, readScript, type Edit } from '@/api/revisions';
import { UUID } from '@/components/asset-view';
import { ErrorNotice } from '@/components/error-notice';
import { button, heading, input, primaryButton, section, sectionHeading } from '@/components/styles';
import { useSession } from '@/session/auth-gate';
import { currentCsrfToken } from '@/session/session';
import { SentenceReview } from './sentence-review';
import { Changes, History } from './revision-history';
import { blankScene, editPolicy, fields, normalized, scriptOf, validation } from './revisions';
import { STATES } from './states';

type Snapshot = Awaited<ReturnType<typeof readScript>>;
const discard = () => window.confirm('저장하지 않은 변경 사항을 버릴까요?');

function useLeaveWarning(dirty: boolean) {
  useEffect(() => {
    if (!dirty) return;
    const unload = (event: BeforeUnloadEvent) => event.preventDefault();
    // Next의 내부 링크와 로그아웃은 문서를 떠나지 않는다.
    function check(event: MouseEvent) {
      if (event.metaKey || event.ctrlKey || event.shiftKey || event.altKey) return;
      if (event.target instanceof Element && event.target.closest('a[href], header button') && !discard()) {
        event.preventDefault();
        event.stopPropagation();
      }
    }
    window.addEventListener('beforeunload', unload);
    document.addEventListener('click', check, true);
    return () => {
      window.removeEventListener('beforeunload', unload);
      document.removeEventListener('click', check, true);
    };
  }, [dirty]);
}

export function RevisionEditor() {
  const id = useSearchParams()?.get('id') ?? '';
  return UUID.test(id) ? <Load key={id} id={id} /> : <p role="alert">콘텐츠 주소를 확인하세요.</p>;
}

function Load({ id }: { id: string }) {
  const { user } = useSession();
  const query = useQuery({
    queryKey: ['edit-script', user.userId, id],
    queryFn: ({ signal }) => readScript(id, signal),
    gcTime: 0,
    staleTime: Infinity,
  });
  if (query.error && (!query.data || denied(query.error))) return <ErrorNotice error={query.error}>
    {!denied(query.error) && <button className={button} onClick={() => void query.refetch()}>다시 시도</button>}
  </ErrorNotice>;
  if (!query.data) return <p role="status">대본을 불러오는 중입니다.</p>;
  return <>
    {query.error && <ErrorNotice error={query.error}>다시 읽지 못했습니다. 입력은 유지했습니다.</ErrorNotice>}
    <Editor initial={query.data} />
  </>;
}

function Editor({ initial }: { initial: Snapshot }) {
  const client = useQueryClient();
  const { user } = useSession();
  // 포커스·다른 탭의 변경으로 기준 버전을 자동 교체하지 않는다.
  const [base] = useState(initial);
  const { content, revision } = base;
  const { contentId, channelId, state } = content;
  const [original] = useState<Edit>(() => revision ? scriptOf(revision) : {
    title: [...content.topic.title].slice(0, 100).join(''), scenes: [blankScene()],
  });
  const [draft, setDraft] = useState(original);
  const [history, showHistory] = useState(false);
  const [copied, setCopied] = useState<number>();
  const [errors, setErrors] = useState<string[]>([]);
  const sending = useRef(false);
  const policy = editPolicy(state);
  const detail = `/contents/view?id=${contentId}`;
  const save = useMutation({
    mutationFn: (body: Edit) => editContent(content, body, currentCsrfToken(client)),
    onError: () => { sending.current = false; },
    onSuccess: () => {
      void client.invalidateQueries({ queryKey: ['contents', user.userId, channelId] });
      void client.invalidateQueries({ queryKey: ['content', user.userId, contentId] });
    },
  });
  const conflict = save.error?.code === 'VERSION_CONFLICT' || !!save.error?.outcomeUnknown;
  const latest = useQuery({
    queryKey: ['script-conflict', user.userId, contentId, save.failureCount, save.submittedAt],
    queryFn: ({ signal }) => readScript(contentId, signal),
    enabled: conflict,
    gcTime: 0,
  });
  const changed = latest.data && latest.data.content.version !== content.version;
  const dirty = JSON.stringify(draft) !== JSON.stringify(original);
  const [blocked, setBlocked] = useState(false);
  const hidden = blocked || denied(latest.error) || save.error?.status === 404;
  useLeaveWarning(!hidden && !save.isSuccess && (dirty || save.isPending));

  if (hidden) return <p role="alert">콘텐츠를 볼 수 없습니다.</p>;
  if (save.data) return <>
    <h1 className={heading}>대본 편집</h1>
    <p role="status">버전 {save.data.currentRevision?.revisionNo} · {save.data.version === content.version ? '내용이 같아 기존 버전을 유지했습니다.' : '저장했습니다.'}</p>
    <Link href={detail} replace className={primaryButton}>저장한 대본 보기</Link>
  </>;

  function update(change: Partial<Edit>) {
    setDraft({ ...draft, ...change });
    setErrors([]);
    if (!conflict) save.reset();
  }

  function copy(old: Revision) {
    if (dirty && !discard()) return;
    update(scriptOf(old));
    setCopied(old.revisionNo);
    showHistory(false);
  }

  const canSave = dirty && !save.isPending && !changed && (!conflict || (!!latest.data && !latest.error && !latest.isFetching && save.error?.code !== 'VERSION_CONFLICT'));
  function submit() {
    if (sending.current || policy === 'readonly' || !canSave) return;
    const body = normalized(draft);
    const problems = validation(body);
    setErrors(problems);
    if (problems.length) return;
    sending.current = true;
    save.mutate(body);
  }

  const readonly = policy === 'readonly';
  return <>
    <div className="flex flex-col gap-2">
      <p className="text-sm wrap-anywhere text-muted">{content.topic.title} · {STATES[state].name}</p>
      <h1 className={heading}>{readonly ? '버전 이력' : '대본과 장면 편집'}</h1>
      <p>{revision ? `현재 버전 ${revision.revisionNo}` : '첫 대본'}{dirty && ' · 저장하지 않은 변경 사항'}</p>
    </div>
    {revision && <>
      {!readonly && <button className={button} aria-expanded={history} onClick={() => showHistory(!history)}>버전 이력</button>}
      {(readonly || history) && <History current={revision} onDenied={() => setBlocked(true)} onCopy={readonly || save.isPending || conflict ? undefined : copy} />}
    </>}
    <SentenceReview revision={revision} draft={dirty || !revision ? draft : undefined} />
    {readonly ? <p>현재 상태에서는 대본을 편집할 수 없습니다.</p> : <>
      {copied && <p role="status">버전 {copied}을 불러왔습니다. 저장하면 현재 버전 뒤에 새 버전이 추가됩니다. 내용이 같으면 기존 버전을 유지합니다.</p>}
      <form className="flex min-w-0 flex-col gap-4" onSubmit={e => { e.preventDefault(); submit(); }}>
        <fieldset className="flex min-w-0 flex-col gap-4" disabled={save.isPending}>
          {!revision && [...content.topic.title].length > 100 && <p className="text-sm text-muted">주제에서 앞 100자만 가져왔습니다. 대본 제목을 확인하세요.</p>}
          <label>대본 제목<input className={input} value={draft.title} required onChange={e => update({ title: e.target.value })} /></label>
          <Scenes scenes={draft.scenes} update={scenes => update({ scenes })} />
        </fieldset>
        <div className={section}>
          <p className="font-medium">{policy === 'review'
            ? '내용을 변경하면 대본 준비됨으로 돌아갑니다. 대본과 장면을 다시 승인해야 합니다.'
            : '새 버전은 대본과 장면 승인을 받아야 합니다.'}</p>
          {['REVIEW_REQUIRED', 'APPROVED'].includes(state) && <p>영상도 다시 검수하고 최종 승인을 받아야 합니다.</p>}
          {errors.length > 0 && <ul role="alert" className="text-danger">{errors.map(error => <li key={error}>{error}</li>)}</ul>}
          {save.error && <ErrorNotice error={save.error} />}
          {conflict && <>
            <p role="alert">{save.error?.outcomeUnknown ? '저장 결과를 확인하지 못했습니다.' : '다른 곳에서 먼저 변경했습니다.'} 입력한 내용은 유지했습니다.</p>
            {latest.error && <ErrorNotice error={latest.error}><button type="button" className={button} onClick={() => void latest.refetch()}>최신 내용 다시 읽기</button></ErrorNotice>}
            {latest.isPending && <p role="status">최신 버전을 확인하는 중입니다.</p>}
            {latest.data && <>
              <p>편집 기준 {content.version} · 서버 {latest.data.content.version} ({STATES[latest.data.content.state].name})</p>
              {latest.data.revision && <Changes before={draft} after={scriptOf(latest.data.revision)} left="내 입력" right={`서버 버전 ${latest.data.revision.revisionNo}`} />}
              {changed && <p>필요한 내용을 복사한 뒤 최신 버전에서 다시 편집하세요.</p>}
              {(changed || save.error?.code === 'VERSION_CONFLICT') && <button type="button" className={button} onClick={() => window.location.reload()}>최신 버전 다시 열기</button>}
            </>}
          </>}
          <button className={primaryButton} disabled={!canSave}>
            {save.isPending ? '저장 중' : '새 버전으로 저장'}
          </button>
        </div>
      </form>
    </>}
    <Link href={detail} className={button}>콘텐츠로 돌아가기</Link>
  </>;
}

function Scenes({ scenes, update }: { scenes: Edit['scenes']; update: (scenes: Edit['scenes']) => void }) {
  function move(index: number, step: number) {
    const next = scenes.slice();
    next.splice(index + step, 0, ...next.splice(index, 1));
    update(next);
  }

  return <>
    <h2 className={sectionHeading}>장면 {scenes.length}개 · 총 {scenes.reduce((n, scene) => n + scene.durationMs, 0) / 1000}초</h2>
    {scenes.map((scene, i) => {
      const patch = (values: Partial<typeof scene>) => update(scenes.map((s, j) => i === j ? { ...scene, ...values } : s));
      return (
        <fieldset key={i} className="grid min-w-0 gap-3 rounded-xl bg-surface p-4 sm:grid-cols-2">
          <legend className="sr-only">장면 {i + 1}</legend>
          <div className="flex flex-wrap items-center justify-between gap-2 sm:col-span-2">
            <h3 className="font-semibold">장면 {i + 1}</h3>
            <div className="flex flex-wrap gap-1">
              <button type="button" className={button} disabled={!i} onClick={() => move(i, -1)}>위로</button>
              <button type="button" className={button} disabled={i === scenes.length - 1} onClick={() => move(i, 1)}>아래로</button>
              <button type="button" className={button} disabled={scenes.length === 1} onClick={() => {
                if (window.confirm(`장면 ${i + 1}을 삭제할까요?`)) update(scenes.filter((_, j) => i !== j));
              }}>삭제</button>
            </div>
          </div>
          {fields.map(([key, label]) => (
            <label key={key} className="min-w-0">{label}
              <textarea className={`${input} block py-2`} rows={3} required={key === 'narration' || key === 'caption'}
                value={scene[key] ?? ''} onChange={e => patch({ [key]: e.target.value })} />
            </label>
          ))}
          <label>길이(ms)<input className={input} type="number" min={1} max={60000} required
            value={scene.durationMs || ''} onChange={e => patch({ durationMs: Number(e.target.value) })} /></label>
        </fieldset>
      );
    })}
    <button type="button" className={button} disabled={scenes.length >= 60} onClick={() => update([...scenes, blankScene()])}>장면 추가</button>
  </>;
}
