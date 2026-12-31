'use client';

import { useQuery, useQueryClient } from '@tanstack/react-query';
import Link from 'next/link';
import { useEffect, useState } from 'react';
import { newKey, postJson, request } from '@/api/client';
import { getRevision, type Revision, type Scene } from '@/api/contents';
import type { Content } from '@/api/conversations';
import { denied } from '@/api/jobs';
import type { components } from '@/api/schema.gen';
import { ConfirmedAction } from '@/components/confirmed-action';
import { ErrorNotice } from '@/components/error-notice';
import { useSettings, VOICES } from '@/components/setup-readiness';
import { button, section, sectionHeading } from '@/components/styles';
import { useSession } from '@/session/auth-gate';
import { ApprovalContext } from './approval-context';

type Props = {
  revision: Revision;
  canApprove: boolean;
  compareFrom?: number;
  onRefresh: (conflict?: { code: string; revisionNo: number; message: string }) => void;
  onDenied: () => void;
};

const newAttempt = (hash: string, changed: boolean) =>
  ({ hash, changed, key: newKey(), finished: false, rejected: false });

export function ScriptReview({ revision, canApprove, compareFrom, onRefresh, onDenied }: Props) {
  const { user } = useSession();
  const client = useQueryClient();
  const { contentId, revisionId, revisionNo, scriptSubjectHash } = revision;
  const base = compareFrom && compareFrom < revisionNo ? compareFrom : revisionNo - 1;
  const previous = useQuery({
    queryKey: ['content-revision', user.userId, contentId, base],
    queryFn: ({ signal }) => getRevision(contentId, base, signal),
    enabled: revisionNo > 1,
    staleTime: Infinity,
  });

  // 버전의 글은 바뀌지 않지만 승인 해시는 주장 연결이 바뀌면 달라진다.
  // 위 화면이 보여 주는 캐시를 여기서 새로 읽어, 새 해시가 revision 으로 다시 내려온다.
  const latest = {
    queryKey: ['content-revision', user.userId, contentId, revisionNo],
    queryFn: ({ signal }: { signal: AbortSignal }) => getRevision(contentId, revisionNo, signal),
  };
  const current = useQuery({ ...latest, enabled: canApprove, staleTime: 5_000 });

  /** 다시 시도하면 탭을 떠난 동안 멈췄다가 돌아온 뒤 사람이 모르게 승인을 보낸다. 앞선 조회에 합류해도 그렇다. */
  async function readHash() {
    await client.cancelQueries({ queryKey: latest.queryKey, exact: true });
    return (await client.fetchQuery({ ...latest, staleTime: 0, retry: false })).scriptSubjectHash;
  }

  // 멱등 키와 끝났는지는 승인 해시마다 따로다. 해시가 바뀌면 다른 승인이므로 새 키로 다시 확인받는다.
  // 거절된 뒤에는 해시가 그대로여도 대상을 새로 읽어야 다시 승인할 수 있다.
  const [attempt, setAttempt] = useState(() => newAttempt(scriptSubjectHash, false));
  if (attempt.hash !== scriptSubjectHash) setAttempt(newAttempt(scriptSubjectHash, true));
  const { key, finished, rejected, changed } = attempt;
  const settle = (result: Partial<typeof attempt>) => setAttempt((now) => (now.key === key ? { ...now, ...result } : now));
  async function reread() {
    if (!(await current.refetch()).error) settle(newAttempt(scriptSubjectHash, changed));
  }

  useEffect(() => {
    if (denied(previous.error)) onDenied();
  }, [previous.error, onDenied]);

  const body = {
    decision: 'APPROVE',
    subjectVersion: revisionNo,
    subjectHash: scriptSubjectHash,
  } satisfies components['schemas']['ApprovalRequest'];

  return (
    <section className={section}>
      <h3 className={sectionHeading}>버전 {revisionNo} 검수</h3>
      {revisionNo === 1 ? (
        <p>첫 버전입니다. 위 대본과 모든 장면을 확인하세요.</p>
      ) : previous.error ? (
        <ErrorNotice error={previous.error}>
          <button type="button" className={button} onClick={() => void previous.refetch()}>
            이전 버전 다시 읽기
          </button>
        </ErrorNotice>
      ) : previous.data ? (
        <Changes before={previous.data} after={revision} />
      ) : (
        <p role="status">이전 버전과 비교하고 있습니다</p>
      )}
      <ApprovalContext revision={revision} />
      <p className="text-sm break-all text-muted">승인 해시 <code>{scriptSubjectHash}</code></p>
      {changed && canApprove && (
        <p role="status" className="rounded-lg bg-surface p-4">
          대본의 글은 그대로지만 승인할 대상이 바뀌었습니다. 주장 연결이 달라졌을 수 있으니 다시 확인한 뒤 승인하세요.
        </p>
      )}
      <ConfirmedAction
        label="대본과 장면 승인"
        target={scriptSubjectHash}
        alwaysRead
        readTarget={readHash}
        available={canApprove && !finished && !rejected && !previous.error && (revisionNo === 1 || !!previous.data)}
        send={(token) =>
          request<components['schemas']['Approval']>(
            `/api/v1/revisions/${revisionId}/script-approvals`,
            postJson(body, { 'X-CSRF-Token': token, 'Idempotency-Key': key }),
          )
        }
        hint={({ code, details }) =>
          code === 'UNPROCESSABLE_REQUEST' && details.some(({ path }) => path === 'revisionId') && <VoiceMissing contentId={contentId} />
        }
        onSuccess={() => {
          settle({ finished: true });
          onRefresh();
        }}
        onError={(error) => {
          if (error.status === 409) {
            settle({ rejected: true });
            void reread();
            onRefresh({ code: error.code ?? '409', revisionNo, message: error.message });
          } else if (error.code === 'CHANNEL_ACCESS_DENIED') {
            settle({ finished: true });
            onRefresh();
          } else if (denied(error)) {
            onDenied();
          } else if (error.outcomeUnknown) {
            onRefresh();
          }
        }}
      >
        <p>버전 {revisionNo}의 대본과 장면 {revision.sceneCount}개를 승인하면 에셋 준비 단계로 넘어갑니다.</p>
        <ApprovedVoice contentId={contentId} />
      </ConfirmedAction>
      {canApprove && rejected && !current.isFetching && (
        <>
          {current.error && <ErrorNotice error={current.error} />}
          <button type="button" className={button} onClick={() => void reread()}>
            승인 대상 다시 읽기
          </button>
        </>
      )}
    </section>
  );
}

function useChannelId(contentId: string) {
  const { user } = useSession();
  return useQueryClient().getQueryData<Content>(['content', user.userId, contentId])?.channelId;
}

/** 승인은 그때의 음성 방식과 음색을 고정한다. 알리기만 하고 승인할 수 있는지는 서버가 정한다. */
function ApprovedVoice({ contentId }: { contentId: string }) {
  const channelId = useChannelId(contentId);
  return (
    <div className="text-sm">
      <p role="status">이 승인에 함께 고정될 음성: {channelId ? <CurrentVoice channelId={channelId} /> : '확인할 수 없음'}</p>
      <p className="text-muted">승인한 뒤 제작 설정을 바꿔도 이 승인에는 적용되지 않습니다. 바꾸려면 새로 승인해야 합니다.</p>
    </div>
  );
}

function CurrentVoice({ channelId }: { channelId: string }) {
  const { data, error, isFetching } = useSettings(channelId, true);
  // 새 창에서 바꾸고 돌아오면 다시 읽는다. 그동안 앞의 값을 보이지 않는다
  if (isFetching) return '확인 중';
  const { voiceSource, voiceId } = data?.settings ?? {};
  if (error || !voiceSource) return '확인할 수 없음';
  return (
    <strong className="wrap-anywhere">
      {VOICES[voiceSource]}
      {voiceSource === 'APP_SPEECH' && ` · 음색 ${voiceId ?? '없음'}`}
      {!data?.voiceSourceChosen && ` (고르지 않음, 음색이 ${voiceId ? '있어' : '없어'} 적용)`}
    </strong>
  );
}

/** 승인은 저장되지 않았다. 새 창으로 열어 이 화면의 멱등 키와 확인을 남겨 두고, 고친 뒤 같은 요청을 다시 보내게 한다. */
function VoiceMissing({ contentId }: { contentId: string }) {
  const channelId = useChannelId(contentId);
  return (
    <>
      <p>
        이 채널은 앱이 만드는 음성을 쓰는데 등록된 음색이 없어 승인하지 못했습니다. 제작 설정에서 음색을 정하거나 음성 방식을 바꾼 뒤, 이 화면에서
        다시 승인하세요. 제작 설정은 이 채널의 OWNER 만 바꿀 수 있습니다.
      </p>
      {channelId && (
        <Link href={`/channels/settings?id=${channelId}`} target="_blank" rel="noopener" className={button}>
          제작 설정 열기 (새 창)
        </Link>
      )}
    </>
  );
}

const fields = [
  ['durationMs', '목표 길이(ms)'],
  ['narration', '내레이션'],
  ['caption', '자막'],
  ['imagePrompt', '이미지 프롬프트'],
  ['videoPrompt', '영상 프롬프트'],
] as const satisfies readonly [keyof Scene, string][];

// 장면 ID는 버전마다 바뀐다. 서버의 diff와 같이 순서로 비교하고 삭제된 장면의 글도 남긴다.
function Changes({ before, after }: { before: Revision; after: Revision }) {
  const changes: [string, string | number | null, string | number | null][] = [];
  if (before.title !== after.title) changes.push(['제목', before.title, after.title]);
  for (let i = 0; i < Math.max(before.scenes.length, after.scenes.length); i++) {
    const left = before.scenes[i];
    const right = after.scenes[i];
    const prefix = `장면 ${i + 1}${!left ? ' 추가' : !right ? ' 삭제' : ''}`;
    for (const [field, label] of fields) {
      const oldValue = left?.[field] ?? null;
      const newValue = right?.[field] ?? null;
      if (oldValue !== newValue) changes.push([`${prefix} · ${label}`, oldValue, newValue]);
    }
  }
  return (
    <div className="flex flex-col gap-3 break-words">
      <p>버전 {before.revisionNo} 이후 변경 사항{changes.length === 0 && '이 없습니다'}</p>
      {changes.map(([label, from, to]) => (
        <div key={label} className="rounded-lg bg-surface p-3 whitespace-pre-wrap">
          <p className="font-semibold">{label}</p>
          <p className="text-muted">이전 · {from ?? '없음'}</p>
          <p>현재 · {to ?? '없음'}</p>
        </div>
      ))}
    </div>
  );
}
