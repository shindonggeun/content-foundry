import { useMutation, useQueryClient } from '@tanstack/react-query';
import { useId, useRef, useState } from 'react';
import { ApiError } from '@/api/client';
import { getContent } from '@/api/conversations';
import { editContent, readScript } from '@/api/revisions';
import { alertBox, button, input, primaryButton, section, sectionHeading } from '@/components/styles';
import { editPolicy, normalized, scriptOf, validation } from '@/contents/revisions';
import { readDraft, useDraft, writeDraft } from '@/conversations/drafts';
import { addHandoff, handoffKey, type LinkedOutline } from '@/prompts/outline-handoff';
import { scriptFingerprint } from '@/prompts/paste-script-draft';
import { currentCsrfToken, currentUserId } from '@/session/session';
import type { GuideData } from './guide-data';
import {
  commonLines, describeScenes, descriptionKey, descriptionProblems, oneLine, readDescriptions, spokenProblem,
} from './outline-descriptions';

type Props = {
  userId: string;
  guide: GuideData;
  outline: LinkedOutline;
  /** 화면이 보여 준 영상 연결. 상태를 모르면 undefined 다. etag 는 그때의 콘텐츠 버전이다. */
  links: { count: number; etag: string } | undefined;
  /** 다른 저장이나 조회가 끝나지 않았다. */
  disabled: boolean;
  onSaving: (saving: boolean) => void;
  /** 저장했거나 콘텐츠가 없어졌다. 대본을 다시 읽는다. */
  onChanged: (saved?: { revisionId: string; count: number }) => Promise<unknown>;
};

function failureMessage({ status, code, outcomeUnknown, message }: ApiError) {
  if (code === 'CSRF_TOKEN_INVALID') return '로그인 정보가 바뀌었습니다. 다시 누르세요.';
  if (status === 401) return '로그인 세션을 확인하세요.';
  if (status === 403) return '채널 편집 권한을 확인하세요.';
  if (status === 404) return '콘텐츠를 찾을 수 없습니다. 최신 상태를 불러오세요.';
  if (code === 'VERSION_CONFLICT') return '다른 곳에서 콘텐츠를 먼저 바꿔 저장하지 않았습니다. 최신 상태를 불러와 확인하고 다시 저장하세요. 고친 설명은 이 기기에 남아 있습니다.';
  if (outcomeUnknown) return '저장 결과를 확인하지 못했습니다. 최신 상태를 불러와 설명이 저장됐는지 확인하세요.';
  return message;
}

/** 제작안의 영상 지시를 장면 설명으로 저장한다. 저장한 설명이 있어야 서버가 내레이션을 읽는 프롬프트를 만든다. */
export function DescribeScenes({ userId, guide, outline, links, disabled, onSaving, onChanged }: Props) {
  const client = useQueryClient();
  const scope = useId();
  const sending = useRef(false);
  const { revision, tools, state } = guide;
  const { contentId, revisionId } = revision;
  const stored = descriptionKey(contentId);
  const edits = readDescriptions(useDraft(userId, stored).text);
  const [open, setOpen] = useState(Object.keys(edits).length > 0);
  const drafts = describeScenes(revision.scenes, outline).map(draft => {
    const text = edits[draft.key] ?? draft.text;
    return { ...draft, text, problems: descriptionProblems(text), later: spokenProblem(draft.scene, tools) };
  });
  const { omitted } = commonLines(outline.guidance);
  const chosen = drafts.filter(({ text }) => oneLine(text));
  const wrong = drafts.filter(({ problems }) => problems.length).length;
  const picked = guide.scenes.some(item => !!item.video?.prompt.selection.version);

  const save = useMutation<{ revisionId: string }, ApiError, typeof chosen>({
    mutationFn: async targets => {
      const texts = new Map(targets.map(({ scene, text }) => [scene.sceneId, oneLine(text)]));
      const current = scriptOf(revision);
      const sent = normalized({
        ...current,
        scenes: current.scenes.map((scene, index) => {
          const text = texts.get(revision.scenes[index].sceneId);
          return text ? { ...scene, videoPrompt: text } : scene;
        }),
      });
      const reject = (message: string) => new ApiError(422, { code: 'UNPROCESSABLE_REQUEST', message, traceId: '', details: [] });
      const [problem] = validation(sent);
      if (problem) throw reject(problem);
      const content = await getContent(contentId, new AbortController().signal).catch((error: ApiError) => {
        throw error.outcomeUnknown ? reject('콘텐츠 상태를 읽지 못해 저장하지 않았습니다. 다시 누르세요.') : error;
      });
      // 저장하면 연결이 풀리고 승인이 무효가 된다. 화면이 보여 준 뒤 연결이나 승인이 생겼으면 다시 보게 한다.
      if (content.currentRevision?.revisionId !== revisionId || (links && links.etag !== `"${content.version}"`)) {
        throw new ApiError(409, { code: 'VERSION_CONFLICT', message: '', traceId: '', details: [] });
      }
      if (editPolicy(content.state) === 'readonly') throw reject('현재 콘텐츠 상태에서는 대본을 저장할 수 없습니다.');
      const csrf = currentCsrfToken(client);
      if (!csrf || currentUserId(client) !== userId) throw new ApiError(401, null);
      // 응답을 잃어도 새 대본에 제작안이 이어지게 먼저 적는다.
      const key = handoffKey(contentId);
      const previous = readDraft(userId, key).text;
      writeDraft(userId, key, addHandoff(previous, outline.source, sent, outline.scenes.map(({ from }) => ({ outline: from }))));
      let saved;
      try {
        saved = await editContent(content, sent, csrf);
      } catch (failure) {
        const error = failure as ApiError;
        if (!error.outcomeUnknown) {
          // 저장되지 않은 것이 확실하면 지금 대본과 맞는 기록을 되돌린다.
          writeDraft(userId, key, previous);
          throw error;
        }
        // 응답만 잃었을 수 있다. 다시 보내지 않고 서버의 대본이 보낸 것과 같은지 본다.
        const latest = await readScript(contentId, new AbortController().signal).catch(() => { throw error; });
        if (!latest.revision || scriptFingerprint(scriptOf(latest.revision)) !== scriptFingerprint(sent)) throw error;
        saved = latest.content;
      }
      if (!saved.currentRevision) throw new ApiError(200, null);
      writeDraft(userId, stored, '');
      void client.invalidateQueries({ queryKey: ['content', userId, contentId] });
      void client.invalidateQueries({ queryKey: ['contents', userId, saved.channelId] });
      return saved.currentRevision;
    },
    onSuccess: ({ revisionId }, targets) => onChanged({ revisionId, count: targets.length }),
    onError: error => error.status === 404 ? onChanged() : undefined,
    onSettled: () => {
      sending.current = false;
      onSaving(false);
    },
  });

  if (!drafts.length) return null;
  const heading = <h2 className={sectionHeading} id={`${scope}-heading`}>제작안 지시를 장면 설명으로 저장</h2>;
  if (editPolicy(state) === 'readonly') return <section className={section} aria-labelledby={`${scope}-heading`}>
    {heading}
    <p>현재 콘텐츠 상태에서는 대본을 저장할 수 없습니다.</p>
  </section>;

  const unlink = links ? links.count > 0 && `연결한 영상 ${links.count}개의 연결이 풀립니다. 파일은 채널에 남아 다시 연결할 수 있습니다.`
    : '영상 연결을 확인하지 못했습니다. 연결한 영상이 있으면 모두 풀립니다. 파일은 채널에 남습니다.';
  function submit() {
    if (sending.current || disabled || wrong || !chosen.length) return;
    if (unlink && !window.confirm(`${unlink} 새 대본 버전으로 저장할까요?`)) return;
    sending.current = true;
    onSaving(true);
    save.mutate(chosen);
  }

  return <section className={section} aria-labelledby={`${scope}-heading`}>
    {heading}
    <p>장면 {drafts.length}개에 저장한 설명이 없어 내레이션을 읽는 프롬프트를 만들지 못했습니다. 제작안의 영상 지시로 설명을 채웠습니다. 검토하고 저장하면 Muse 프롬프트에 들어갑니다.</p>
    <button type="button" className={open ? button : primaryButton} aria-expanded={open} aria-controls={`${scope}-list`}
      onClick={() => setOpen(!open)}>{open ? '장면 설명 접기' : `장면 설명 ${drafts.length}개 검토하기`}</button>
    {wrong > 0 && <p role="status">고쳐야 저장할 수 있는 장면이 {wrong}개 있습니다.</p>}
    <div id={`${scope}-list`} hidden={!open} className={open ? 'flex min-w-0 flex-col gap-4' : undefined}>
      {omitted.length > 0 && <div className="min-w-0 rounded-lg bg-surface p-4 text-sm wrap-anywhere">
        <p>공통 지침에서 아래 줄은 뺐습니다. 필요한 내용은 장면 설명에 풀어 적으세요. 화면비와 해상도는 프롬프트에 따로 들어갑니다.</p>
        <ul className="list-disc pl-5">{omitted.map(({ line, reason }, index) => (
          <li key={index}>{line}<span className="block text-muted">{reason}</span></li>
        ))}</ul>
      </div>}
      <fieldset disabled={save.isPending} className="flex min-w-0 flex-col gap-4">
        {drafts.map(({ scene: { sceneId, seq }, key, text, problems, later, split }) => <div key={sceneId} className="flex min-w-0 flex-col gap-1">
          <label className="flex min-w-0 flex-col gap-1">장면 {seq} 설명
            <textarea className={`${input} py-2`} rows={4} value={text} aria-label={`장면 ${seq} 설명`} aria-invalid={problems.length > 0}
              aria-describedby={`${scope}-${seq}`}
              onChange={event => {
                save.reset();
                writeDraft(userId, stored, JSON.stringify({ ...edits, [key]: event.target.value }));
              }} />
          </label>
          <div id={`${scope}-${seq}`} className="flex min-w-0 flex-col gap-1 text-sm wrap-anywhere">
            {problems.length > 0 && <ul className="list-disc pl-5 text-danger">
              {problems.map(problem => <li key={problem}>{problem}</li>)}
            </ul>}
            {split && <p>나눈 장면이 같은 지시를 함께 씁니다. 필요한 부분만 남기세요.</p>}
            {later && <p>설명을 저장해도 이 장면의 프롬프트는 나오지 않습니다. {later} 대본에서 먼저 고치면 새 버전을 한 번만 만듭니다.</p>}
            {!oneLine(text) && <p className="text-muted">비워 둔 장면은 저장하지 않습니다.</p>}
          </div>
        </div>)}
      </fieldset>
      <p>새 대본 버전으로 저장합니다. 내레이션과 자막은 그대로입니다. 대본과 장면을 이미 승인했다면 다시 승인해야 하고, 기존 렌더와 최종 영상 승인은 무효가 됩니다.</p>
      {unlink && <p>{unlink}</p>}
      {picked && <p>장면에서 고른 영상 도구는 채널 기본값으로 돌아갑니다. 기본값이 Muse가 아니면 저장한 뒤 Muse를 다시 적용하세요.</p>}
      <p>아래 영상 파일 고르기에서 고른 파일은 다시 골라야 하고, 올리던 파일은 멈춥니다. 올리는 중이면 끝난 뒤에 저장하세요.</p>
      <button type="button" className={primaryButton} disabled={disabled || save.isPending || wrong > 0 || !chosen.length} onClick={submit}>
        {save.isPending ? '저장하는 중…' : `장면 설명 ${chosen.length}개 저장`}
      </button>
    </div>
    {save.error && <p role="alert" className={alertBox}>{failureMessage(save.error)}</p>}
  </section>;
}
