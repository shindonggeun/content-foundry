'use client';

import { useQuery, useQueryClient } from '@tanstack/react-query';
import { useRef, useState } from 'react';
import { disconnectChatGpt, setScheduledUse, type ApiError, type ProviderConnection } from '@/api/client';
import { useSession } from '@/session/auth-gate';
import { ChatGptSignIn } from './chatgpt-sign-in';
import { ConfirmedAction } from './confirmed-action';
import { ErrorNotice } from './error-notice';
import { localTime } from './file-parts';
import { SetupReadiness } from './setup-readiness';
import { button, heading, section, sectionHeading } from './styles';
import { chatGptQuery } from './use-chatgpt';

const LOGIN_COMMAND = 'java -jar api.jar chatgpt login --login-id <관리자 로그인 ID>';

export function ConnectionScreen() {
  const { user } = useSession();
  return (
    <>
      <h1 className={heading}>계정 연결</h1>
      {/* 화면 안내일 뿐이다. 권한은 서버가 403 으로 판단한다 */}
      {user.admin ? <ChatGpt userId={user.userId} /> : <p>관리자만 계정 연결을 볼 수 있습니다</p>}
    </>
  );
}

function ChatGpt({ userId }: { userId: string }) {
  const query = chatGptQuery(userId);
  const { queryKey } = query;
  const client = useQueryClient();
  const connection = useQuery(query);
  // 저장된 연결의 것이 아닌 토큰을 해지하지 못한 것은 해제한 응답에만 있고 다시 읽으면 사라진다. 새로 연결할 때까지 알린다
  const [unconfirmedFor, setUnconfirmedFor] = useState<string | null>(null);

  const save = (next: ProviderConnection) => {
    if (next.remoteRevocation === 'UNCONFIRMED') setUnconfirmedFor(next.connectedAt);
    // 바꾸기 전에 보낸 조회의 늦은 응답이 새 상태를 덮지 않게 한다
    void client.cancelQueries({ queryKey });
    client.setQueryData(queryKey, next);
  };
  const reload = () => client.invalidateQueries({ queryKey });

  const readTarget = async () => targetOf(await client.fetchQuery(query));

  return (
    <>
      <SetupReadiness connection={connection.error ? undefined : connection.data} failed={!!connection.error} />
      <section aria-labelledby="chatgpt" className={section}>
        <h2 id="chatgpt" tabIndex={-1} className={sectionHeading}>
          ChatGPT
        </h2>
        {connection.isPending && <p role="status">연결 상태를 불러오는 중입니다</p>}
        {connection.data?.status === 'DISCONNECTED' && (
          connection.data.remoteRevocation === 'UNCONFIRMED' ||
          (unconfirmedFor !== null && unconfirmedFor === connection.data.connectedAt)
        ) && (
          <p role="alert" className="rounded-lg bg-danger-soft p-4">
            ChatGPT 쪽의 해지를 확인하지 못했습니다. ChatGPT 설정에서 이 앱의 연결을 직접 끊으세요.
          </p>
        )}
        {!connection.error && connection.data && (
          <ChatGptState connection={connection.data} save={save} reload={reload} readTarget={readTarget} />
        )}
        {connection.error && (
          <ErrorNotice error={connection.error}>
            <button type="button" className={button} onClick={() => void connection.refetch()}>
              다시 시도
            </button>
          </ErrorNotice>
        )}
      </section>
    </>
  );
}

/** 다시 로그인하면 connectedAt 이 바뀐다. 앞 연결에 대한 확인을 새 연결에 쓰지 않는다. */
const targetOf = ({ status, connectedAt, scheduledUseConsentedAt }: ProviderConnection) =>
  [status, connectedAt, scheduledUseConsentedAt].join(' ');

type StateProps = {
  connection: ProviderConnection;
  save: (next: ProviderConnection) => void;
  reload: () => Promise<void>;
  readTarget: () => Promise<string>;
};

function ChatGptState({ connection, save, reload, readTarget }: StateProps) {
  const { status, connectedAt, lastRefreshedAt, scheduledUseConsentedAt: consentedAt } = connection;
  const disconnected = status === 'DISCONNECTED';
  const confirmation = { target: targetOf(connection), readTarget, onError: () => void reload() };
  const statusText = useRef<HTMLParagraphElement>(null);

  const labels: Record<ProviderConnection['status'], string> = {
    CONNECTED: '연결됨',
    RELOGIN_REQUIRED: '다시 로그인해야 합니다. 그때까지 구독을 쓰는 작업은 멈춥니다',
    DISCONNECTED: connectedAt ? '연결을 해제했습니다' : '연결한 적이 없습니다',
  };

  return (
    <>
      <p ref={statusText} tabIndex={-1} role="status" className="font-semibold">
        {labels[status]}
      </p>
      <dl className="grid grid-cols-[auto_1fr] gap-x-4 gap-y-1">
        <dt className="text-muted">마지막 로그인</dt>
        <dd>{connectedAt ? localTime(connectedAt) : '없음'}</dd>
        <dt className="text-muted">마지막 토큰 갱신</dt>
        <dd>{lastRefreshedAt ? localTime(lastRefreshedAt) : '없음'}</dd>
      </dl>
      <ChatGptSignIn connected={status === 'CONNECTED'} onSuccess={save} reload={reload} statusText={statusText} />
      {status !== 'CONNECTED' && (
        <details>
          <summary className="min-h-11 cursor-pointer py-2.5 font-medium">이 화면에서 안 되면 서버에서 로그인하기</summary>
          <div className="flex flex-col gap-2">
            <p>API 가 있는 서버에서 아래 명령을 실행하세요.</p>
            <code className="rounded-lg bg-surface p-3 break-all select-all">{LOGIN_COMMAND}</code>
            <p className="text-sm text-muted">SSH 터널과 컨테이너 절차는 저장소의 docs/chatgpt-connection.md 에 있습니다.</p>
          </div>
        </details>
      )}

      <div className="flex flex-col gap-2">
        <h3 id="scheduled-use" tabIndex={-1} className="font-semibold">예약 작업에 구독 사용</h3>
        <p role="status">{consentedAt ? `켜짐 (${localTime(consentedAt)}에 동의)` : '꺼짐'}</p>
        {!consentedAt && status !== 'CONNECTED' && <p>연결된 상태에서만 켤 수 있습니다.</p>}
        <ConfirmedAction
          label={consentedAt ? '예약 작업 동의 끄기' : '예약 작업 동의 켜기'}
          available={consentedAt !== null || status === 'CONNECTED'}
          {...confirmation}
          send={(csrfToken) => setScheduledUse(consentedAt ? 'DELETE' : 'PUT', csrfToken)}
          onSuccess={save}
          hint={consentHint}
        >
          {consentedAt ? (
            <p>이 구독을 쓰는 예약 자동화가 멈춥니다. 직접 시작한 작업과 대본 붙여넣기·직접 편집은 계속할 수 있습니다. 다시 켜려면 2단계 인증이 필요합니다.</p>
          ) : (
            <p>
              사람이 누르지 않아도 정해진 시각에 시작하는 작업이 연결한 사람의 ChatGPT 구독 사용량을 씁니다. 연결한
              본인만 켤 수 있고, 해제하거나 다시 로그인하면 꺼집니다.
            </p>
          )}
        </ConfirmedAction>
      </div>

      {/* 해제한 뒤에도 같은 자리에 두어, 토큰을 지우지 못한 이유가 화면에 남는다 */}
      <ConfirmedAction
        label={disconnected ? '남은 토큰 지우기' : 'ChatGPT 연결 해제'}
        available={!disconnected || connectedAt !== null}
        {...confirmation}
        send={disconnectChatGpt}
        onSuccess={save}
        hint={(error) =>
          error.outcomeUnknown && (
            <p>연결이 해제됐더라도 서버에 토큰이 남았을 수 있습니다. 다시 해제하면 남은 토큰을 지웁니다.</p>
          )
        }
      >
        {disconnected ? (
          <p>연결은 이미 해제됐습니다. 서버에 지우지 못한 토큰이 남아 있으면 해지를 요청하고 지웁니다.</p>
        ) : (
          <ul className="list-disc pl-5">
            <li>이 구독을 쓰는 GPT 대화와 예약 자동화가 멈춥니다.</li>
            <li>대본 붙여넣기와 직접 편집은 계속할 수 있습니다.</li>
            <li>예약 작업 동의가 꺼집니다.</li>
            <li>서버에 저장한 토큰을 지웁니다.</li>
            <li>다시 쓰려면 ChatGPT 에 다시 로그인해야 합니다.</li>
          </ul>
        )}
      </ConfirmedAction>
    </>
  );
}

function consentHint({ code }: ApiError) {
  if (code === 'CHANNEL_ACCESS_DENIED') return <p>ChatGPT 에 로그인해 연결한 본인만 켤 수 있습니다.</p>;
  if (code === 'UNPROCESSABLE_REQUEST') return <p>그사이 연결이 끊겨 상태를 다시 읽었습니다.</p>;
  return null;
}
