import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { useState } from 'react';
import { getRevision, type Scene } from '@/api/contents';
import { compareRevisions, getContent, getScriptDecisions, saveDraft, type Content } from '@/api/conversations';
import { ErrorNotice } from '@/components/error-notice';
import { button, input, primaryButton, sectionHeading } from '@/components/styles';
import { useSession } from '@/session/auth-gate';
import { currentCsrfToken } from '@/session/session';
import { nextStep } from './next-step';
import { useRequestKey } from './request-key';

type Props = {
  contentId: string;
  conversationId: string;
  messageId?: string;
  onSaved?: () => void;
  onRewrite?: (text: string) => void;
};

export function DraftEditor(props: Props) {
  const { user } = useSession();
  const content = useQuery({
    queryKey: ['content', user.userId, props.contentId],
    queryFn: ({ signal }) => getContent(props.contentId, signal),
  });
  return (
    <>
      {content.error && <ErrorNotice error={content.error} />}
      {content.data && <Save {...props} latest={content.data} reload={content.refetch} />}
    </>
  );
}

function Save({ contentId, conversationId, messageId, onRewrite, onSaved, latest, reload }: Props & {
  latest: Content; reload: () => Promise<unknown>;
}) {
  const client = useQueryClient();
  const { user } = useSession();
  // 재조회만으로 저장 기준을 바꾸면 다른 사람이 쓴 글을 덮어쓸 수 있다.
  const [base, setBase] = useState(latest);
  const [sceneId, setSceneId] = useState('');
  const keyFor = useRequestKey();
  const no = base.currentRevision?.revisionNo ?? 0;
  const next = latest.currentRevision?.revisionNo ?? 0;
  const revision = useRevision(contentId, no);
  const revisionId = base.currentRevision?.revisionId;
  const decisions = useQuery({
    queryKey: ['script-decisions', user.userId, revisionId, base.version],
    queryFn: ({ signal }) => getScriptDecisions(revisionId!, signal),
    enabled: !!revisionId,
  });
  const last = decisions.data?.items[0];
  const scene = revision.data?.scenes.find(s => s.sceneId === sceneId);
  const save = useMutation({
    mutationFn: () => {
      const body = { contentId, messageId: messageId!, ...(sceneId && { sceneId }) };
      return saveDraft(conversationId, body, base.version, currentCsrfToken(client), keyFor([body, base.version]));
    },
    onError: async error => {
      if (error.status === 409) await reload();
    },
    onSuccess: async saved => {
      if (sceneId) onRewrite?.('');
      setSceneId('');
      void client.invalidateQueries({ queryKey: ['contents', user.userId, base.channelId] });
      // 저장은 성공했다. 이후 조회가 실패해도 저장 결과를 실패로 바꾸지 않는다.
      await reload();
      const fresh = client.getQueryData<Content>(['content', user.userId, contentId]);
      if (fresh?.version === saved.version) setBase(fresh);
    },
  });
  const conflict = latest.version !== base.version;
  return (
    <>
      <h2 className={sectionHeading}>{base.topic.title} · {no ? `대본 버전 ${no}` : '첫 대본'}</h2>
      {decisions.error && <ErrorNotice error={decisions.error} />}
      {last?.decision === 'REJECT' && <p className="whitespace-pre-wrap break-words">반려 · {last.notes}</p>}
      {revision.error && <ErrorNotice error={revision.error} />}
      {!onSaved && no > 0 && <label>저장 범위
        <select className={input} disabled={save.isPending} value={sceneId} onChange={e => {
          onRewrite?.('');
          setSceneId(e.target.value);
          save.reset();
        }}>
          <option value="">대본 전체</option>
          {revision.data?.scenes.map(s => <option key={s.sceneId} value={s.sceneId}>장면 {s.seq} · {s.caption}</option>)}
        </select>
      </label>}
      {scene && <>
        <p className="break-words">{scene.narration}</p>
        {onRewrite && <button className={button} onClick={() => {
          const { narration, caption, durationMs, imagePrompt, videoPrompt } = scene;
          onRewrite('이 부분만 다시 써줘.\n' + JSON.stringify({ narration, caption, durationMs, imagePrompt, videoPrompt }));
        }}>이 부분만 다시 써줘</button>}
      </>}
      <p className="text-sm text-muted">새 초안은 승인되지 않은 대본입니다. 내용이 달라지면 이전 승인은 무효가 됩니다.</p>
      <button className={primaryButton} disabled={!messageId || conflict || save.isPending || (!!sceneId && !scene)}
        onClick={() => save.mutate(undefined, { onSuccess: onSaved })}>{sceneId ? '이 장면만 초안으로 저장' : '답변을 초안으로 저장'}</button>
      {save.error && !conflict && save.error.code !== 'VERSION_CONFLICT' && <p role="status">가져온 답변은 그대로 있습니다. {nextStep(save.error, '저장하세요')}</p>}
      {save.error && <ErrorNotice error={save.error} />}
      {save.data && <p role="status">버전 {save.data.revisionNo} · {save.data.created ? '초안 저장 완료' : '내용이 같아 기존 버전을 유지했습니다'} · {save.data.state}</p>}
      {conflict && <div role="alert" className="flex flex-col gap-3">
        <p>콘텐츠가 변경됐습니다. 기준 {base.version} ({base.state}) → 서버 {latest.version} ({latest.state})</p>
        {next > 0 && no !== next && <Compare id={contentId} from={no} to={next} />}
        <button className={button} onClick={() => {
          onRewrite?.('');
          setBase(latest);
          setSceneId('');
          save.reset();
        }}>최신 버전으로 다시 검토</button>
      </div>}
      {!conflict && no > 1 && <Compare id={contentId} from={no - 1} to={no} />}
    </>
  );
}

function useRevision(id: string, no: number) {
  const { user } = useSession();
  return useQuery({
    queryKey: ['content-revision', user.userId, id, no],
    queryFn: ({ signal }) => getRevision(id, no, signal),
    enabled: no > 0,
  });
}

function Compare({ id, from, to }: { id: string; from: number; to: number }) {
  const { user } = useSession();
  const before = useRevision(id, from);
  const after = useRevision(id, to);
  const diff = useQuery({
    queryKey: ['revision-diff', user.userId, id, from, to],
    queryFn: ({ signal }) => compareRevisions(id, from, to, signal),
    enabled: from > 0,
  });
  const error = before.error ?? after.error ?? diff.error;
  if (error) return <ErrorNotice error={error} />;
  if (!after.data || (from && (!before.data || !diff.data))) return <p>비교 중입니다</p>;
  const changes = diff.data?.scenes.filter(s => s.change !== 'UNCHANGED') ?? after.data.scenes;
  return (
    <div className="flex flex-col gap-3 whitespace-pre-wrap break-words">
      <h3 className={sectionHeading}>{from ? `버전 ${from} → ${to} 비교` : '서버에 추가된 대본'}</h3>
      {diff.data?.identical && <p>내용이 같습니다.</p>}
      {(!from || diff.data?.titleChanged) && <p>{before.data?.title} → {after.data.title}</p>}
      {changes.map(({ seq }) => <div key={seq} className="rounded-lg bg-surface p-3">
        <strong>장면 {seq}</strong>
        <SceneText label="이전" scene={before.data?.scenes[seq - 1]} />
        <SceneText label="변경" scene={after.data?.scenes[seq - 1]} />
      </div>)}
    </div>
  );
}

function SceneText({ label, scene }: { label: string; scene?: Scene }) {
  return <div className="mt-2">
    <b>{label}</b>
    {scene ? <>
      <p>{scene.durationMs / 1000}초 · {scene.narration}</p>
      <p>자막 · {scene.caption}</p>
      {scene.imagePrompt && <p>이미지 · {scene.imagePrompt}</p>}
      {scene.videoPrompt && <p>영상 · {scene.videoPrompt}</p>}
    </> : ' 없음'}
  </div>;
}
