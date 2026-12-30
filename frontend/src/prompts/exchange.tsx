import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { useState } from 'react';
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
import { draftKey, useDraft, writeDraft } from '@/conversations/drafts';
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
};

export function PromptExchange({ conversation, busy, method, alreadyImported, rewrite, onAnswer, onClear }: Props) {
  const { channelId, conversationId: id } = conversation;
  const { user } = useSession();
  const client = useQueryClient();
  const { send, activityOf } = useAnswers();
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
  const [copy, setCopy] = useState<{ text: string; status: string }>();
  const importKey = useRequestKey();
  const activity = activityOf(id);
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
    mutationFn: () => {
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

  return (
    <>
      {method ? <details>
        <summary className="min-h-11 cursor-pointer underline">템플릿으로 요청 작성</summary>
        <PromptWorkspace channelId={channelId} onPreview={value => {
          if (value) writeDraft(user.userId, requestKey, value.text);
        }} />
        <p>미리 본 글을 직접 쓴 요청에 복사합니다. 전송 전에 수정할 수 있습니다.</p>
      </details> : <PromptWorkspace channelId={channelId} onPreview={setPreview} />}
      <section id="exchange" className={section}>
        <h2 className={sectionHeading}>요청 미리보기</h2>
        {method ? null : rewrite ? <button className={button} onClick={onClear}>장면 요청 닫기</button> :
          <label>답변 형식
            <select className={input} value={kind} onChange={e => setKind(e.target.value as AnswerFormat)}>
              <option value="SCRIPT_DRAFT">대본 초안</option>
              <option value="SCENE_DRAFT">장면 초안</option>
              <option value="JSON">JSON</option>
              <option value="TEXT">일반 글</option>
            </select>
          </label>}
        {!rewrite && !preview && <label>직접 쓴 요청
          <textarea className={input} rows={3} value={manual} onChange={e => method ? writeDraft(user.userId, requestKey, e.target.value) : setManual(e.target.value)} />
        </label>}
        {method === 'direct' && exported.error && <ErrorNotice error={exported.error} />}
        {!externalOnly && <>
          {text && <p className="whitespace-pre-wrap break-words">{direct}</p>}
          {template && <p className="text-sm text-muted">템플릿은 미리 본 그대로 보냅니다. 필요한 출력 형식도 본문에 적어 주세요.</p>}
          <button className={primaryButton} disabled={disabled || (!!conflict && conflict.textHash === template?.textHash) || !text.trim() || (!template && !prompt?.outputRule)}
            onClick={() => {
              onAnswer?.('');
              // 서버 접수 후 연결이 끊기면 대화의 메시지 수는 이미 늘었을 수 있다.
              const retry = failed?.error?.outcomeUnknown && failed.text === direct &&
                JSON.stringify(failed.template) === JSON.stringify(template);
              send(id, direct, retry ? failed.key : newKey(), template);
            }}>GPT로 보내기</button>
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
        {exported.error && <ErrorNotice error={exported.error} />}
        {prompt && <>
          <p>앞 대화가 포함됩니다. 제외한 메시지 {prompt.omittedMessages}개</p>
          {prompt.question !== null && <p className="break-words">마지막에 답을 받지 못한 요청을 사용합니다. {prompt.question}</p>}
          <label>복사할 프롬프트<textarea readOnly className={input} rows={5} value={external} /></label>
          <button className={button} disabled={disabled || exported.isFetching || !question.trim()} onClick={async () => {
            try {
              await navigator.clipboard.writeText(external);
              if (externalOnly) window.open('https://chatgpt.com/', '_blank', 'noopener,noreferrer');
              setCopy({ text: external, status: '복사했습니다' });
            } catch {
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
        <button className={button} disabled={alreadyImported || typeof result === 'string' || disabled || !prompt || exported.isFetching || !question.trim() || !answer.trim() || imported.isSuccess}
          onClick={() => imported.mutate()}>대화에 가져오기</button>
        {imported.error && <ErrorNotice error={imported.error} />}
        {(alreadyImported || imported.isSuccess) && <p role="status">대화에 가져왔습니다. 아래에서 초안으로 저장하세요.</p>}
      </section>}
    </>
  );
}
