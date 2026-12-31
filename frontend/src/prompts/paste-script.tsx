'use client';

import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import Link from 'next/link';
import { useMemo, useRef, useState, type ReactNode } from 'react';
import { ApiError } from '@/api/client';
import type { Content } from '@/api/conversations';
import { denied } from '@/api/jobs';
import { editContent, readScript, type Edit } from '@/api/revisions';
import { ErrorNotice } from '@/components/error-notice';
import { secondsToMs, useSecondsText } from '@/components/seconds-text';
import { button, input, primaryButton, section, sectionHeading } from '@/components/styles';
import { Changes } from '@/contents/revision-history';
import { blankScene, editPolicy, fields, normalized, scriptOf, validation } from '@/contents/revisions';
import { readDraft, useDraft, writeDraft } from '@/conversations/drafts';
import { useSession } from '@/session/auth-gate';
import { currentCsrfToken, currentUserId } from '@/session/session';
import { RenderLimitNotice } from '@/video-tools/render-limit';
import { nextStep } from './next-step';
import { addHandoff, handoffKey } from './outline-handoff';
import { parseProductionOutline } from './production-outline';
import { ProductionOutlinePreview } from './production-outline-preview';
import { readingTenths, spliceFrame, suggestedDurationMs, suggestedOffset, type Marker } from './scene-splitting';
import { ScenePreview } from './scene-preview';
import { ScriptReferences } from './script-source-chooser';
import {
  changeFrame, frameOf, keepSourceNewlines, mergeScenes, preparePaste, readPasteReceipt, readPasteTitle, readPasteWork, replaceSource,
  scriptFingerprint, sourceForDisplay, splitFrame, splitSuggested, type PasteReceipt, type PasteWork,
} from './paste-script-draft';

type SaveAttempt = Pick<PasteReceipt, 'version' | 'fingerprint'> & { sent: Edit; previousHandoffs?: string };

export const pasteHeadingId = 'paste-script';
export const pasteSourceKey = (contentId: string) => 'script-paste-source-' + contentId;
export const pasteWorkKey = (contentId: string) => 'script-paste-work-' + contentId;

export function PasteScript({ target }: { target: Content }) {
  const client = useQueryClient();
  const { user } = useSession();
  const { channelId, contentId } = target;
  const sourceKey = pasteSourceKey(contentId);
  const workKey = pasteWorkKey(contentId);
  const titleKey = 'script-paste-title-' + contentId;
  const receiptKey = 'script-paste-receipt-' + contentId;
  const source = useDraft(user.userId, sourceKey).text;
  const outline = useMemo(() => parseProductionOutline(source), [source]);
  const prepared = useMemo(() => preparePaste(source, target.topic.title), [source, target.topic.title]);
  const reviewHeading = useRef<HTMLHeadingElement>(null);
  const editor = useRef<HTMLFormElement>(null);
  const titleField = useRef<HTMLInputElement>(null);
  const work = readPasteWork(useDraft(user.userId, workKey).text);
  // 제작안의 제목 후보는 사용자가 고를 때만 쓴다.
  const foundTitle = outline ? target.topic.title : prepared.edit.title;
  const typedTitle = readPasteTitle(useDraft(user.userId, titleKey).text);
  const title = work ? work.edit.title : typedTitle ?? foundTitle;
  const storedReceipt = readPasteReceipt(useDraft(user.userId, receiptKey).text);
  const receipt = storedReceipt?.version === work?.version ? storedReceipt : null;
  const [errors, setErrors] = useState<string[]>([]);
  const submitting = useRef(false);
  const contentKey = ['content', user.userId, contentId];
  const policy = editPolicy(target.state);
  const writeSource = (text: string) => writeDraft(user.userId, sourceKey, text);
  const writeWork = (value: PasteWork) => writeDraft(user.userId, workKey, JSON.stringify(value));
  // 비운 칸도 남도록 JSON 문자열로 감싼다.
  const writeTitle = (value: string) => writeDraft(user.userId, titleKey, JSON.stringify(value));
  const writeReceipt = (value: PasteReceipt | null) =>
    writeDraft(user.userId, receiptKey, value === null ? '' : JSON.stringify(value));

  const latest = useQuery({
    queryKey: ['paste-script-review', user.userId, contentId],
    queryFn: ({ signal }) => readScript(contentId, signal),
    enabled: false,
    retry: false,
    gcTime: 0,
  });
  const latestTarget = latest.data?.content;
  const reviewed = !latest.error && !latest.isFetching && latestTarget?.contentId === contentId &&
    latestTarget.channelId === channelId && latestTarget.version >= target.version ? latest.data : undefined;
  const saved = receipt?.kind === 'saved' && work && scriptFingerprint(work.edit) === receipt.fingerprint ? receipt : null;
  const needsReview = work && !saved && (target.version !== work.version || receipt?.kind === 'conflict' || receipt?.kind === 'unknown');

  function publish(content: Content) {
    client.setQueryData<Content>(contentKey, prior => prior && prior.version > content.version ? prior : content);
  }

  const save = useMutation({
    retry: false,
    networkMode: 'always',
    mutationFn: ({ version, sent }: SaveAttempt) => {
      if (currentUserId(client) !== user.userId) throw new ApiError(401, null);
      return editContent({ contentId, version }, sent, currentCsrfToken(client));
    },
    onError: (error, { version, fingerprint, previousHandoffs }) => {
      if (currentUserId(client) !== user.userId) return;
      // 저장되지 않은 것이 확실하면 서버의 대본과 맞는 이전 기록을 되돌린다.
      if (!error.outcomeUnknown && previousHandoffs !== undefined) writeDraft(user.userId, handoffKey(contentId), previousHandoffs);
      if (error.code === 'VERSION_CONFLICT') writeReceipt({ version, fingerprint, kind: 'conflict' });
      else if (!error.outcomeUnknown) writeReceipt(null);
    },
    onSuccess: (content, { version, fingerprint }) => {
      if (currentUserId(client) !== user.userId) return;
      writeReceipt({
        version, fingerprint, kind: 'saved', savedVersion: content.version, revisionNo: content.currentRevision?.revisionNo,
      });
      publish(content);
      void client.invalidateQueries({ queryKey: ['contents', user.userId, channelId] });
    },
    onSettled: () => { submitting.current = false; },
  });

  const original = work?.outlineSource;
  // 장면 연결이 없던 예전 초안은 같은 원문으로도 다시 만들 수 있어야 장면 영상 화면으로 이어진다.
  const resume = original === source && !!work?.markers?.some(marker => marker.outline?.length);
  function focusEditor() {
    const missing = editor.current?.querySelector<HTMLElement>('[data-repair]');
    (missing ?? reviewHeading.current ?? titleField.current)?.focus();
  }

  function changeTitle(value: string) {
    if (!work) {
      writeTitle(value);
      return;
    }
    writeWork({ ...work, edit: { ...work.edit, title: value } });
    setErrors([]);
  }

  function seed() {
    if (!source.trim() || needsReview || save.isPending || submitting.current) return;
    if (resume) {
      focusEditor();
      return;
    }
    if (work && !window.confirm('현재 편집 내용을 지우고 원문으로 새 초안을 만들까요?')) return;
    // 이 제작안에서 고른 제목 후보는 다시 만들어도 소재 제목으로 되돌리지 않는다.
    const seedTitle = work && !outline?.titles.includes(title) ? foundTitle : title;
    const initial = outline ? {
      outlineSource: source,
      markers: outline.scenes.map((scene, index) => ({ label: 'SCENE ' + scene.number, autoCaption: true, outline: [index] })),
      edit: {
        title: seedTitle,
        scenes: outline.scenes.map(({ narration, durationMs }) => {
          const text = sourceForDisplay(narration);
          return { ...blankScene(), narration: text, caption: text, durationMs: durationMs ?? 0 };
        }),
      },
    } : { edit: { ...prepared.edit, title: seedTitle }, markers: prepared.markers, structured: prepared.structured };
    writeWork({ version: target.version, ...initial });
    writeDraft(user.userId, titleKey, '');
    requestAnimationFrame(focusEditor);
    writeReceipt(null);
    save.reset();
    setErrors([]);
  }

  function submit() {
    if (!work || policy === 'readonly' || needsReview || saved || submitting.current || latest.isFetching ||
        currentUserId(client) !== user.userId) return;
    const sent = normalized(work.edit);
    const problems = validation(sent);
    if (sent.title.includes('\n')) problems.push('대본 제목은 한 줄로 입력하세요.');
    setErrors(problems);
    if (problems.length) return;
    submitting.current = true;
    const { version } = work;
    const fingerprint = scriptFingerprint(sent);
    // 응답을 받기 전에 창을 닫아도 먼저 서버에서 결과를 확인한다.
    writeReceipt({ version, fingerprint, kind: 'unknown' });
    // 서버에는 제작 정보를 보내지 않는다. 응답을 잃어도 장면 영상 화면에서 저장된 대본과 맞춰 볼 수 있다.
    let previousHandoffs: string | undefined;
    if (work.outlineSource && work.markers?.some(marker => marker.outline?.length)) {
      const key = handoffKey(contentId);
      previousHandoffs = readDraft(user.userId, key).text;
      writeDraft(user.userId, key, addHandoff(previousHandoffs, work.outlineSource, sent, work.markers));
    }
    void client.resetQueries({ queryKey: ['paste-script-review', user.userId, contentId], exact: true });
    save.mutate({ version, fingerprint, sent, previousHandoffs });
  }

  function acceptLatest() {
    if (!work || !reviewed || editPolicy(reviewed.content.state) === 'readonly') return;
    writeWork({ ...work, version: reviewed.content.version });
    writeReceipt(null);
    publish(reviewed.content);
    save.reset();
    setErrors([]);
  }

  const serverScript = reviewed?.revision ? scriptOf(reviewed.revision) : null;
  const foundSaved = receipt?.kind === 'unknown' && serverScript && scriptFingerprint(serverScript) === receipt.fingerprint;
  const reviewHref = `/contents/view?id=${contentId}`;

  return <section className={section}>
    <h2 id={pasteHeadingId} tabIndex={-1} className={sectionHeading}>3. 대본 붙여넣고 편집</h2>
    <p>글이나 대본 JSON을 붙여넣으세요. 입력한 내용은 이 기기에 보관됩니다.</p>
    {!work && <label className="flex flex-col gap-2">대본 제목
      <input className={input} value={title} onChange={event => changeTitle(event.target.value)} />
    </label>}
    <label className="flex flex-col gap-2">대본 원문
      <textarea className={`${input} py-2`} rows={7} value={sourceForDisplay(source)}
        onChange={event => writeSource(keepSourceNewlines(source, event.target.value))}
        onPaste={event => {
          const pasted = event.clipboardData.getData('text/plain');
          if (!pasted) return;
          event.preventDefault();
          const field = event.currentTarget;
          writeSource(replaceSource(source, field.selectionStart, field.selectionEnd, pasted));
        }} />
    </label>
    {original && !resume && <button type="button" className={button} onClick={() => {
      if (!source || window.confirm('현재 원문을 처음 가져온 제작안으로 바꿀까요? 장면 편집값은 유지됩니다.')) {
        writeSource(original);
      }
    }}>가져온 제작안 원문 복원</button>}
    {outline
      ? <ProductionOutlinePreview outline={outline} resume={resume} disabled={!!needsReview || save.isPending || (resume && !!saved)} onReview={seed}
        title={title} titleLocked={!!needsReview || save.isPending || !!saved} onTitle={changeTitle} />
      : <>
        {prepared.problem && <p role="status">{prepared.problem} 원문을 고치거나 그대로 편집을 시작하세요.</p>}
        {prepared.structured && <p>대본에서 장면 {prepared.edit.scenes.length}개를 찾았습니다. 검토한 뒤 초안으로 저장하세요.</p>}
        <button type="button" className={prepared.problem ? button : primaryButton}
          disabled={!source.trim() || !!needsReview || save.isPending} onClick={seed}>
          {prepared.problem ? '붙여넣은 글을 편집해서 저장' : '다음 · 장면 검토하기'}
        </button>
      </>}
    {work && <section aria-label={work.structured ? '답변 검토' : undefined} className="flex min-w-0 flex-col gap-4">
      {work.structured && <>
        <h2 ref={reviewHeading} tabIndex={-1} className={sectionHeading}>답변 검토</h2>
        <ScenePreview result={work.edit} />
      </>}
      <ScriptReferences target={target} />
      <form ref={editor} className="flex min-w-0 flex-col gap-4" noValidate onSubmit={event => { event.preventDefault(); submit(); }}>
        <p>초안에서 제목과 장면을 확인하세요. 저장하면 이 제목과 장면이 콘텐츠에 반영됩니다.</p>
        <fieldset className="flex min-w-0 flex-col gap-4" disabled={save.isPending || !!saved}>
          <label>대본 제목
            <input ref={titleField} className={input} value={title} onChange={event => changeTitle(event.target.value)} />
          </label>
          <PasteScenes work={work} onEdit={next => {
            writeWork(next);
            setErrors([]);
          }} />
        </fieldset>
        {!work.structured && <details className="rounded-lg bg-surface p-4">
          <summary className="cursor-pointer font-medium">대본 미리보기</summary>
          <div className="mt-3"><ScenePreview result={work.edit} labels={work.markers?.map(marker => marker.label)} /></div>
        </details>}
        {policy === 'review' && <p>변경한 대본과 장면을 다시 승인해야 합니다.</p>}
        {policy === 'readonly' && <p role="status">현재 상태에서는 대본을 저장할 수 없습니다. 이 기기의 초안은 유지됩니다.</p>}
        {errors.length > 0 && <ul role="alert" className="list-disc pl-5 text-danger">{errors.map(error => <li key={error}>{error}</li>)}</ul>}
        {save.error && !needsReview &&
          <p role="status">원문과 편집한 내용은 그대로 있습니다. {nextStep(save.error, '저장하세요')}</p>}
        {needsReview && !save.isPending && <div className={section}>
          <p role="status">{receipt?.kind === 'unknown' ? '저장 결과를 확인하지 못했습니다.' : '편집 기준이 최신 콘텐츠와 다릅니다.'}
            {' '}원문과 편집 내용은 유지했습니다.</p>
          <button type="button" className={button} disabled={latest.isFetching}
            onClick={() => void latest.refetch()}>최신 대본 확인</button>
          {latest.isFetching && <p role="status">서버에서 최신 대본을 불러오는 중입니다.</p>}
          {latest.error && <ErrorNotice error={latest.error} />}
          {reviewed && <>
            <p>편집 기준 {work.version} · 서버 {reviewed.content.version}</p>
            {serverScript ? <Changes before={normalized(work.edit)} after={normalized(serverScript)} left="내 편집" right="서버 최신 대본" />
              : <p>서버에 저장된 대본이 아직 없습니다.</p>}
            {foundSaved && <p role="status">서버에서 마지막으로 보낸 대본과 같은 내용을 확인했습니다.</p>}
            {editPolicy(reviewed.content.state) === 'readonly' ? <p>서버의 현재 상태에서는 대본을 저장할 수 없습니다.</p>
              : <button type="button" className={button} onClick={acceptLatest}>최신 버전을 기준으로 편집 계속</button>}
            {foundSaved && <Link href={reviewHref} className={primaryButton}>저장한 대본 검수하기</Link>}
          </>}
        </div>}
        {save.error && <ErrorNotice error={save.error} />}
        {saved ? <>
          <p role="status">{saved.revisionNo !== undefined && `대본 버전 ${saved.revisionNo} · `}저장했습니다.</p>
          <Link href={reviewHref} className={primaryButton}>저장한 대본 검수하기</Link>
          <button type="button" className={button} onClick={() => {
            writeWork({ ...work, version: saved.savedVersion });
            writeReceipt(null);
            save.reset();
          }}>계속 편집</button>
        </> : <button className={primaryButton} disabled={policy === 'readonly' || !!needsReview || save.isPending || denied(latest.error)}>
          {save.isPending ? '저장 중' : work.structured ? '답변을 초안으로 저장' : '새 버전으로 저장'}
        </button>}
      </form>
    </section>}
  </section>;
}

const validLength = (ms: number) => Number.isInteger(ms) && ms >= 1 && ms <= 60_000;

/** 저장 전 검증과 같은 규칙으로 접힌 칸에 문제가 있는지 본다. 다른 칸은 통과하는 값으로 채운다. */
function hiddenProblems(scene: Edit['scenes'][number]) {
  const filled = { durationMs: 1000, narration: '-', caption: '-' };
  const { durationMs, caption, imagePrompt, videoPrompt } = scene;
  const invalid = (values: Partial<typeof scene>) =>
    validation(normalized({ title: '-', scenes: [{ ...filled, ...values }] })).length > 0;
  return { details: invalid({ durationMs, caption }), prompts: invalid({ imagePrompt, videoPrompt }) };
}

/** 문제가 생기면 열고, 고친 뒤에도 사용자가 닫을 때까지 열어 둔다. */
function Fold({ summary, problem, children }: { summary: ReactNode; problem: boolean; children: ReactNode }) {
  const [open, setOpen] = useState(problem);
  if (problem && !open) setOpen(true);
  return <details className="min-w-0 sm:col-span-2" open={open} onToggle={event => setOpen(event.currentTarget.open)}>
    <summary className="min-h-11 cursor-pointer py-2 font-medium" onClick={event => {
      if (problem && open) event.preventDefault();
    }}>{summary}</summary>
    <div className="grid min-w-0 gap-3 pt-1 sm:grid-cols-2">{children}</div>
  </details>;
}

function SecondsInput({ value, repair, onChange }: { value: number; repair?: true; onChange: (ms: number) => void }) {
  const [text, setText] = useSecondsText(value);
  return <input className={input} type="text" inputMode="decimal" value={text} data-repair={repair}
    aria-invalid={!validLength(value)} onChange={event => {
      const next = secondsToMs(event.target.value);
      setText(event.target.value);
      if (next !== value) onChange(next);
    }} />;
}

function PasteScenes({ work, onEdit }: { work: PasteWork; onEdit: (next: PasteWork) => void }) {
  const narration = useRef(new Map<number, HTMLTextAreaElement>());
  const countHeading = useRef<HTMLHeadingElement>(null);
  const [splitError, setSplitError] = useState<number>();
  const frame = frameOf(work);
  const { scenes, markers } = frame;
  const estimates = scenes.map(scene => readingTenths(scene.narration));
  const suggestions = scenes.map(scene => suggestedOffset(scene.narration));
  const planned = scenes.reduce((sum, scene) => sum + scene.durationMs, 0);
  const unset = scenes.filter(scene => !scene.durationMs).length;
  const undo = work.undo?.[0];
  const redo = work.redo?.[0];

  function replace(index: number, count: number, items: Edit['scenes'], labels: Marker[]) {
    onEdit(changeFrame(work, spliceFrame(frame, index, count, items, labels), 'structure'));
    setSplitError(undefined);
  }

  function failSplit(index: number) {
    setSplitError(index);
    narration.current.get(index)?.focus();
  }

  function split(index: number, offset: number) {
    const next = splitFrame(frame, index, offset);
    if (!next) {
      failSplit(index);
      return;
    }
    onEdit(changeFrame(work, next, 'structure'));
    setSplitError(undefined);
  }

  function splitAll() {
    const next = splitSuggested(frame);
    // 길이가 비어 나누지 못한 장면만 남으면 이유를 보인다.
    if (next === frame) {
      failSplit(suggestions.findIndex(offset => offset !== null));
      return;
    }
    onEdit(changeFrame(work, next, 'structure'));
    setSplitError(undefined);
    countHeading.current?.focus();
  }

  function merge(index: number) {
    const first = scenes[index];
    const next = scenes[index + 1];
    const combined = mergeScenes(first, next);
    const left = markers[index];
    const right = markers[index + 1];
    const drafts = first.caption === first.narration && next.caption === next.narration;
    // 커서로 나눈 조각 사이에는 새 줄을 추가하지 않는다.
    if (right.continuation) {
      combined.narration = first.narration + next.narration;
      if (right.captionJoin === 'direct' || drafts) combined.caption = first.caption + next.caption;
      else if (right.captionJoin === 'generated') combined.caption = first.caption;
    }
    const labels = [left.label, right.label].flatMap(value => value.split(' · ')).filter(Boolean);
    const label = [...new Set(labels)].join(' · ');
    // 갈라진 조각끼리 합친 초안만 앞의 따로 쓴 자막에 속한다. 다른 장면을 합쳤으면 그 자막을 버리지 않는다.
    const samePiece = right.continuation && right.captionJoin === 'generated' && drafts;
    const captionJoin = left.captionJoin === 'generated' && !samePiece ? undefined : left.captionJoin;
    // 한쪽이라도 따로 쓴 자막이면 합친 자막은 내레이션을 따라가지 않는다.
    const autoCaption = left.autoCaption && right.autoCaption && combined.caption === combined.narration;
    const outline = [...new Set([...left.outline ?? [], ...right.outline ?? []])];
    replace(index, 2, [combined], [{
      ...left, label, captionJoin, autoCaption, outline: outline.length ? outline : undefined,
    }]);
  }

  return <>
    <h3 ref={countHeading} tabIndex={-1} className={sectionHeading}>장면 {scenes.length}개</h3>
    <p>예상 낭독 시간 합계 {estimates.reduce((sum, time) => sum + time, 0) / 10}초 · {
      !unset ? `장면 길이 합계 ${planned / 1000}초` : planned ? `확인된 장면 길이 합계 ${planned / 1000}초 · 장면 ${unset}개 확인 필요` : '장면 길이 합계 확인 필요'}</p>
    <RenderLimitNotice plannedMs={planned} planned="편집 중인 장면 길이가" />
    <p className="text-sm text-muted">공백을 빼고 초당 5자, 문장부호마다 0.3초 쉬는 기준입니다. 일반 글은 이 시간을 장면 길이로 제안하며, 내레이션을 고쳐도 장면 길이는 바뀌지 않습니다.
      내레이션에 커서를 놓고 나누면 같은 자막도 나뉩니다. 별도 자막과 프롬프트는 앞 장면에 남고, 뒤 장면은 내레이션으로 자막을 채웁니다.</p>
    {(undo || redo) && <div className="flex flex-wrap gap-2">
      <button type="button" className={button} disabled={!undo} onClick={() => {
        if (undo) onEdit(changeFrame(work, undo, 'undo'));
        setSplitError(undefined);
      }}>장면 편집 실행 취소</button>
      <button type="button" className={button} disabled={!redo} onClick={() => {
        if (redo) onEdit(changeFrame(work, redo, 'redo'));
        setSplitError(undefined);
      }}>다시 실행</button>
    </div>}
    {suggestions.some(offset => offset !== null) && <button type="button" className={button} disabled={scenes.length >= 60}
      onClick={splitAll}>제안대로 모두 나누기</button>}
    {scenes.map((scene, index) => {
      const suggested = suggestions[index];
      const marker = markers[index];
      const reading = suggestedDurationMs(scene.narration);
      const problems = hiddenProblems(scene);
      const patch = (values: Partial<typeof scene>) => {
        const next = scenes.slice();
        next[index] = { ...scene, ...values };
        if (marker.autoCaption && values.narration !== undefined && scene.caption === scene.narration) {
          next[index].caption = values.narration;
        }
        const labels = markers.slice();
        if (values.caption !== undefined) {
          const { label, continuation, outline } = labels[index];
          labels[index] = { label, continuation, outline };
          if (labels[index + 1]?.captionJoin === 'direct') labels[index + 1] = { ...labels[index + 1], captionJoin: undefined };
        }
        onEdit(changeFrame(work, { scenes: next, markers: labels }, { field: index + ':' + Object.keys(values)[0] }));
        setSplitError(undefined);
      };
      const [narrationField, captionField, ...promptFields] = fields.map(([key, label]) => (
        <label key={key} className={key === 'narration' ? 'min-w-0 sm:col-span-2' : 'min-w-0'}>{label}
          <textarea className={`${input} block py-2`} rows={3} value={scene[key] ?? ''}
            data-repair={work.outlineSource && (key === 'narration' || key === 'caption') && !scene[key].trim() ? true : undefined}
            ref={key === 'narration' ? node => { if (node) narration.current.set(index, node); else narration.current.delete(index); } : undefined}
            onChange={event => patch({ [key]: event.target.value })} />
        </label>
      ));
      return <fieldset key={index} className="grid min-w-0 gap-3 rounded-xl bg-surface p-4 sm:grid-cols-2">
        <legend className="px-1 font-semibold">장면 {index + 1}</legend>
        <div className="flex flex-wrap items-center gap-2 wrap-anywhere sm:col-span-2">
          {marker.label && <strong>{marker.label}</strong>}
          <span className="text-sm text-muted">예상 낭독 {estimates[index] / 10}초 · 장면 길이 {scene.durationMs ? `${scene.durationMs / 1000}초` : '확인 필요'}</span>
        </div>
        {work.outlineSource && (!scene.narration.trim() || !scene.durationMs || !scene.caption.trim()) &&
          <p className="text-danger sm:col-span-2">보완 필요 · {[
            !scene.narration.trim() && '내레이션', !scene.caption.trim() && !marker.autoCaption && '자막',
            !scene.durationMs && '장면 길이(초)',
          ].filter(Boolean).join(', ')}</p>}
        {narrationField}
        <Fold summary="자막·길이 조정" problem={problems.details}>
          {captionField}
          <div className="flex min-w-0 flex-col items-start gap-2">
            <label className="w-full">장면 길이(초)
              <SecondsInput key={scenes.length} value={scene.durationMs} repair={work.outlineSource && !scene.durationMs ? true : undefined}
                onChange={durationMs => patch({ durationMs })} />
            </label>
            {scene.narration.trim() && scene.durationMs !== reading && <button type="button" className={button}
              onClick={event => {
                // 누르면 사라지는 버튼이라 초점을 길이 칸으로 옮긴다.
                event.currentTarget.parentElement?.querySelector('input')?.focus();
                replace(index, 1, [{ ...scene, durationMs: reading }], [marker]);
              }}>제안 길이 {reading / 1000}초에 맞추기</button>}
          </div>
        </Fold>
        <Fold problem={problems.prompts} summary={<>이미지·영상 프롬프트 (선택)
          {(scene.imagePrompt || scene.videoPrompt) && <span className="text-sm text-muted"> · 작성됨</span>}</>}>
          <p className="text-sm text-muted sm:col-span-2">비워 두고 저장해도 됩니다. 저장한 뒤 장면 영상 만들기에서 정할 수 있습니다.</p>
          {promptFields}
        </Fold>
        <div className="flex flex-wrap gap-2 sm:col-span-2">
          <button type="button" className={button} disabled={scenes.length >= 60}
            onClick={() => split(index, narration.current.get(index)?.selectionStart ?? 0)}>장면 나누기</button>
          {suggested !== null && <button type="button" className={button} disabled={scenes.length >= 60}
            onClick={() => split(index, suggested)}>문단·문장 경계에서 나누기</button>}
          <button type="button" className={button} disabled={index === scenes.length - 1}
            onClick={() => merge(index)}>다음 장면과 합치기</button>
          <button type="button" className={button} disabled={scenes.length === 1} onClick={() => {
            if (window.confirm(`장면 ${index + 1}을 삭제할까요?`)) replace(index, 1, [], []);
          }}>장면 삭제</button>
        </div>
        {splitError === index && <p role="alert" className="sm:col-span-2">내레이션 중간에 커서를 놓고 장면 길이를 0.002초 이상으로 입력하세요.</p>}
      </fieldset>;
    })}
    <button type="button" className={button} disabled={scenes.length >= 60}
      onClick={() => replace(scenes.length, 0, [blankScene()], [{ label: '', autoCaption: true }])}>장면 추가</button>
  </>;
}
