import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { useEffect, useRef, useState } from 'react';
import { newKey } from '@/api/client';
import { exportPrompt, importAnswer, type AnswerFormat, type Conversation, type ImportedFrom } from '@/api/conversations';
import { previewTemplate, type Preview } from '@/api/prompts';
import { ErrorNotice } from '@/components/error-notice';
import { PromptWorkspace } from '@/components/prompt-workspace';
import { button, input, primaryButton, section, sectionHeading } from '@/components/styles';
import { threadQuery, useAnswers } from '@/conversations/answers';
import { addMessages } from '@/conversations/thread';
import { useSession } from '@/session/auth-gate';
import { currentCsrfToken } from '@/session/session';
import { draftKey, dropSent, useDraft, writeDraft } from '@/conversations/drafts';
import { nextStep } from './next-step';
import { readScript, ScenePreview } from './scene-preview';
import type { Method } from './script-progress';
import { useRequestKey } from './request-key';

type Props = {
  conversation: Conversation;
  busy: boolean;
  method?: Method;
  alreadyImported?: boolean;
  rewrite?: string;
  onAnswer?: (id: string) => void;
  onClear?: () => void;
  pasteHint?: string;
  onPaste?: () => void;
  /** 붙여넣은 답변을 대본 붙여넣기의 원문으로 옮긴다. */
  onEdit?: () => void;
};

export function PromptExchange({ conversation, busy, method, alreadyImported, rewrite, onAnswer, onClear, pasteHint, onPaste, onEdit }: Props) {
  const { channelId, conversationId: id } = conversation;
  const { user } = useSession();
  const client = useQueryClient();
  const { send, activityOf } = useAnswers();
  const [showWorkspace, setShowWorkspace] = useState(false);
  const [preview, setPreview] = useState<Preview | null>(null);
  const [manualInput, setManual] = useState('');
  const requestKey = 'script-request-' + id;
  const answerKey = 'script-answer-' + id;
  const requestDraft = useDraft(user.userId, requestKey);
  const answerDraft = useDraft(user.userId, answerKey);
  const manual = method ? requestDraft.text : manualInput;
  const externalOnly = method === 'external';
  const [source, setSource] = useState<ImportedFrom>('OTHER');
  const [answerInput, setAnswer] = useState('');
  const answer = externalOnly ? answerDraft.text : answerInput;
  const result = externalOnly && answer.trim() ? readScript(answer) : null;
  const [kind, setKind] = useState<AnswerFormat>('SCRIPT_DRAFT');
  const format = rewrite ? 'SCENE_DRAFT' : kind;
  const requestPreview = useRef<HTMLDetailsElement>(null);
  const [copy, setCopy] = useState<{ text: string; status: string }>();
  const importKey = useRequestKey();
  const activity = activityOf(id);
  // 접수 여부를 모른 채 화면을 떠나도 같은 요청을 다시 확인할 수 있게 한다.
  const sendKey = 'script-send-' + id;
  const sending = useRef<string | null>(null);
  useEffect(() => {
    if (method !== 'direct') return;
    if (activity?.step === 'sending') return;
    if (activity?.step === 'failed' && activity.error?.outcomeUnknown) return;
    const confirmed = activity?.key ?? sending.current;
    if (confirmed) dropSent(user.userId, sendKey, confirmed);
    sending.current = null;
  }, [activity, method, sendKey, user.userId]);
  const exported = useQuery({
    queryKey: ['prompt-export', user.userId, id, format, conversation.messageCount],
    queryFn: ({ signal }) => exportPrompt(id, format, signal),
    enabled: !busy,
    staleTime: 0,
    refetchOnWindowFocus: false,
  });
  const prompt = exported.error ? undefined : exported.data;
  const text = rewrite || preview?.text || manual;
  const question = prompt?.question ?? text;
  const external = prompt ? prompt.text + (prompt.question === null ? text : '') : '';
  const direct = preview && !rewrite ? text : [text, prompt?.outputRule].filter(Boolean).join('\n\n');
  const imported = useMutation({
    mutationFn: (format: AnswerFormat) => {
      const body = { question, answer, importedFrom: externalOnly ? ('CHATGPT' as const) : source, format };
      const key = externalOnly ? draftKey(user.userId, 'script-import-' + id, JSON.stringify(body)) : importKey(body);
      return importAnswer(id, body, currentCsrfToken(client), key);
    },
    onSuccess: turn => {
      const { queryKey } = threadQuery(user.userId, id);
      client.setQueryData(queryKey, before => before && addMessages(before, [turn.userMessage, turn.answer]));
      void client.invalidateQueries({ queryKey });
      void client.invalidateQueries({ queryKey: ['conversations', user.userId, channelId] });
      void exported.refetch();
      onAnswer?.(turn.answer.messageId);
    },
  });
  const disabled = busy || imported.isPending;
  const template = rewrite ? undefined : preview?.template;
  const failed = activity?.step === 'failed' ? activity : null;
  const conflict = failed?.error?.code === 'VERSION_CONFLICT' ? failed.template : undefined;
  const latest = useQuery({
    queryKey: ['latest-preview', user.userId, id, failed?.key],
    queryFn: () => previewTemplate(conflict!, conflict!.variables, currentCsrfToken(client)),
    enabled: !!conflict,
    retry: false,
  });

  const copyField = <label>복사할 프롬프트<textarea readOnly className={input} rows={5} value={external} /></label>;
  return (
    <>
      {!method && <PromptWorkspace channelId={channelId} onPreview={setPreview} />}
      <section id="exchange" className={section}>
        <h2 className={sectionHeading}>{method ? '새 요청 작성' : '요청 미리보기'}</h2>
        {method && <details onToggle={event => { if (event.currentTarget.open) setShowWorkspace(true); }}>
          <summary className="min-h-11 cursor-pointer underline">템플릿으로 요청 작성</summary>
          {showWorkspace && <PromptWorkspace channelId={channelId} onPreview={value => {
            if (value) writeDraft(user.userId, requestKey, value.text);
          }} />}
          <p>미리 본 글을 직접 쓴 요청에 복사합니다. 전송 전에 수정할 수 있습니다.</p>
        </details>}
        {method ? null : rewrite ? <button className={button} onClick={onClear}>장면 요청 닫기</button> :
          <label>답변 형식
            <select className={input} value={kind} onChange={e => setKind(e.target.value as AnswerFormat)}>
              <option value="SCRIPT_DRAFT">대본 초안</option>
              <option value="SCENE_DRAFT">장면 초안</option>
              <option value="RESEARCH_DRAFT">조사한 주장과 근거</option>
              <option value="JSON">JSON</option>
              <option value="TEXT">일반 글</option>
            </select>
          </label>}
        {!rewrite && !preview && <label>직접 쓴 요청
          <textarea className={input} rows={3} value={manual} onChange={e => method ? writeDraft(user.userId, requestKey, e.target.value) : setManual(e.target.value)} />
        </label>}
        {method === 'direct' && exported.error && <ErrorNotice error={exported.error} />}
        {method && <details ref={requestPreview}>
          <summary className="min-h-11 cursor-pointer underline">요청 미리보기</summary>
          {externalOnly ? copyField : <p className="whitespace-pre-wrap wrap-anywhere">
            {text.trim() ? direct : '요청을 입력해 주세요.'}
          </p>}
        </details>}
        {!externalOnly && <>
          {!method && text && <p className="whitespace-pre-wrap break-words">{direct}</p>}
          {template && <p className="text-sm text-muted">템플릿은 미리 본 그대로 보냅니다. 필요한 출력 형식도 본문에 적어 주세요.</p>}
          <button className={primaryButton} disabled={disabled || (!!conflict && conflict.textHash === template?.textHash) || !text.trim() || (!template && !prompt?.outputRule)}
            onClick={() => {
              onAnswer?.('');
              // 서버 접수 후 연결이 끊기면 대화의 메시지 수는 이미 늘었을 수 있다.
              const retry = failed?.error?.outcomeUnknown && failed.text === direct &&
                JSON.stringify(failed.template) === JSON.stringify(template);
              const key = method === 'direct' ? draftKey(user.userId, sendKey, direct) : retry ? failed.key : newKey();
              if (method === 'direct') sending.current = key;
              send(id, direct, key, template);
            }}>GPT로 보내기</button>
          {method === 'direct' && onPaste && !busy && <div className="grid gap-2">
            <p>{pasteHint ?? '연결이나 한도 문제로 보내기 어려운가요?'} 요청을 남겨 두고 외부에서 받은 대본을 붙여넣을 수 있습니다. 편집 중인 원문은 바뀌지 않습니다.</p>
            <button type="button" className={button} onClick={onPaste}>요청 유지하고 붙여넣기로 계속</button>
          </div>}
          {failed?.error && <ErrorNotice error={failed.error}>
            {failed.error.status === 409 && <p className="whitespace-pre-wrap">보내려던 내용 · {failed.text}</p>}
            {latest.data && <p className="whitespace-pre-wrap">현재 내용 · {latest.data.text}</p>}
            {conflict && <p>다시 미리 본 뒤 보내세요.</p>}
            {latest.error && <ErrorNotice error={latest.error} />}
          </ErrorNotice>}
        </>}
      </section>
      {method !== 'direct' && <section className={section}>
        <h2 className={sectionHeading}>외부 답변 가져오기</h2>
        {!method && format === 'RESEARCH_DRAFT' && <p>다른 서비스가 찾은 원문은 이 대화에서 GPT가 먼저 읽은 것만 조사 회차에 저장됩니다.</p>}
        {exported.error && <ErrorNotice error={exported.error} />}
        {prompt && <>
          <p>앞 대화가 포함됩니다. 제외한 메시지 {prompt.omittedMessages}개</p>
          {prompt.question !== null && <p className="break-words">마지막에 답을 받지 못한 요청을 사용합니다. {prompt.question}</p>}
          {!externalOnly && copyField}
          <button className={button} disabled={disabled || exported.isFetching || !question.trim()} onClick={async () => {
            try {
              await navigator.clipboard.writeText(external);
              if (externalOnly) window.open('https://chatgpt.com/', '_blank', 'noopener,noreferrer');
              setCopy({ text: external, status: '복사했습니다' });
            } catch {
              if (requestPreview.current) requestPreview.current.open = true;
              setCopy({ text: external, status: '위 글을 선택해 직접 복사하세요' });
            }
          }}>{externalOnly ? '프롬프트 복사하고 ChatGPT 열기' : '프롬프트 복사'}</button>
          {externalOnly && <a className="underline" href="https://chatgpt.com/" target="_blank" rel="noreferrer">새 창이 안 열리면 ChatGPT 직접 열기</a>}
          {copy && copy.text === external && <p role="status">{copy.status}</p>}
        </>}
        {!externalOnly && <label>답변 출처
          <select className={input} value={source} onChange={e => setSource(e.target.value as ImportedFrom)}>
            <option value="OTHER">기타</option><option value="CHATGPT">ChatGPT</option><option value="GEMINI">Gemini</option>
          </select>
        </label>}
        <label>외부 답변 붙여넣기
          <textarea className={input} rows={6} disabled={imported.isPending} value={answer} onChange={e => {
            if (externalOnly) writeDraft(user.userId, answerKey, e.target.value);
            else setAnswer(e.target.value);
            imported.reset();
          }} />
        </label>
        {result && <ScenePreview result={result} />}
        {onEdit && answer.trim() && (typeof result === 'string' || imported.error?.status === 422 || imported.error?.status === 400) && <div className="grid gap-2">
          <p>형식을 고치지 않아도 이 글을 대본 붙여넣기로 옮겨 장면을 직접 나눌 수 있습니다. 여기에 붙여넣은 답변도 그대로 남습니다.
            옮겨서 저장하면 이 대화는 대본의 출처로 기록되지 않습니다.</p>
          <button type="button" className={button} disabled={imported.isPending} onClick={onEdit}>붙여넣은 글을 편집해서 저장</button>
        </div>}
        <button className={button} disabled={alreadyImported || typeof result === 'string' || disabled || !prompt || exported.isFetching || !question.trim() || !answer.trim() || imported.isSuccess}
          onClick={() => imported.mutate(format)}>대화에 가져오기</button>
        {externalOnly && imported.error && <p role="status">붙여넣은 답변은 그대로 있습니다. {nextStep(imported.error, '가져오세요')}</p>}
        {imported.error && <ErrorNotice error={imported.error} />}
        {(alreadyImported || imported.isSuccess) && <p role="status">대화에 가져왔습니다. 아래에서 {imported.variables === 'RESEARCH_DRAFT'
          ? '조사 회차로 저장하세요. 이 대화에서 GPT가 먼저 읽은 원문의 인용만 저장됩니다.' : '초안으로 저장하세요.'}</p>}
      </section>}
    </>
  );
}
