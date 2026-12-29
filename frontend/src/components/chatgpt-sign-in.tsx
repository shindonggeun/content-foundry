'use client';

import { useQueryClient } from '@tanstack/react-query';
import { useEffect, useRef, useState, type RefObject } from 'react';
import {
  completeChatGptSignIn,
  startChatGptSignIn,
  type ApiError,
  type ProviderConnection,
  type StartedSignIn,
} from '@/api/client';
import { useSession } from '@/session/auth-gate';
import { recheckSession } from '@/session/session';
import { ErrorNotice } from './error-notice';
import { recoverFocus, StepHeading, useForgetOnLeave } from './focus';
import { SecretForm } from './secret-form';
import { button, primaryButton } from './styles';
import { useNow } from './use-now';

type Props = {
  connected: boolean;
  onSuccess: (next: ProviderConnection) => void;
  /** 연결 상태만 다시 읽는다. */
  reload: () => Promise<void>;
  /** 연결되면 누른 버튼이 사라진다. 그때 초점을 받을 상태 문장. */
  statusText: RefObject<HTMLElement | null>;
};

/** 서버가 이 로그인을 끝내지 않은 거절. 그 밖에는 같은 주소를 다시 보내도 받지 않는다. */
const canPasteAgain = ({ code, details }: ApiError) =>
  code === 'VALIDATION_FAILED' ||
  code === 'CSRF_TOKEN_INVALID' ||
  code === 'AUTHENTICATION_REQUIRED' ||
  code === 'MFA_REQUIRED' ||
  (code === 'UNPROCESSABLE_REQUEST' && details.length > 0 && details.every(({ path }) => path === '/callbackUrl'));

/**
 * 로그인 페이지를 열고, 끝난 뒤 주소창에 남은 주소를 받아 연결한다. 로그인 주소와 붙여넣은 주소에는 일회용 값이 있어
 * 이 컴포넌트의 메모리에만 둔다. 연결된 뒤에도 그려 두어야 실패한 이유가 화면에 남는다
 */
export function ChatGptSignIn({ connected, onSuccess, reload, statusText }: Props) {
  const client = useQueryClient();
  const { csrfToken } = useSession();
  /** null 이면 닫힘. 다녀오는 사이 화면을 다시 불러왔으면 로그인 주소 없이 붙여넣는 칸만 연다. */
  const [step, setStep] = useState<{ signIn: StartedSignIn | null } | null>(null);
  const [busy, setBusy] = useState<'start' | 'complete' | null>(null);
  const [startError, setStartError] = useState<ApiError | null>(null);
  /** 새 로그인이 시작될 때까지 둔다. ChatGPT 쪽에 남은 연결을 끊으라는 안내일 수 있다. */
  const [completeError, setCompleteError] = useState<ApiError | null>(null);
  const [wasConnected, setWasConnected] = useState(connected);
  const sending = useRef(false);

  const lost = completeError?.outcomeUnknown === true;
  // 다른 곳에서 연결을 마쳤을 수도 있다. 남겨 두면 해제했을 때 앞의 단계가 다시 열린다
  if (connected && step) setStep(null);
  if (connected && lost) setCompleteError(null);
  if (connected && startError?.outcomeUnknown) setStartError(null);
  if (connected !== wasConnected) {
    setWasConnected(connected);
    // 해제한 뒤의 화면에 앞 로그인이 실패한 이유를 남기지 않는다
    if (!connected) {
      setStartError(null);
      setCompleteError(null);
    }
  }

  useForgetOnLeave(() => setStep((opened) => opened && { signIn: null }));

  const view = connected ? 'connected' : step ? 'step' : lost ? 'lost' : 'closed';
  const shown = useRef(view);
  const root = useRef<HTMLDivElement>(null);
  const opener = useRef<HTMLButtonElement>(null);
  useEffect(() => {
    const before = shown.current;
    shown.current = view;
    // 해제해서 나타난 버튼은 초점을 받지 않는다. 해제한 쪽이 옮긴다
    if (before === view || before === 'connected') return;
    // 로그인하던 중이 아니면 다른 곳에서 연결된 것이다. 초점을 옮기면 화면이 움직인다
    if (view === 'connected' && before !== 'closed') recoverFocus(statusText.current, root.current);
    if (view !== 'connected' && before === 'step') recoverFocus(opener.current, root.current);
  }, [view, statusText]);

  async function run(during: 'start' | 'complete', send: () => Promise<void>) {
    if (sending.current) return;
    sending.current = true;
    setBusy(during);
    setStartError(null);
    try {
      await send();
    } catch (reason) {
      const error = reason as ApiError;
      if (during === 'complete' && canPasteAgain(error)) throw error;
      setStep(null);
      (during === 'start' ? setStartError : setCompleteError)(error);
      void reload();
      await recheckSession(client, error);
    } finally {
      sending.current = false;
      setBusy(null);
    }
  }

  const start = () =>
    void run('start', async () => {
      setStep(null);
      // 기다린 뒤에 여는 새 창은 iOS 가 막는다. 주소를 링크로 두고 사람이 누르게 한다
      setStep({ signIn: await startChatGptSignIn(csrfToken) });
      setCompleteError(null);
    });

  const complete = (callbackUrl: string) =>
    run('complete', async () => {
      const next = await completeChatGptSignIn(callbackUrl, csrfToken);
      onSuccess(next);
      // 연결됐으면 위에서 닫는다. 여기서 먼저 닫으면 곧 사라질 버튼이 초점을 받는다
      if (next.status !== 'CONNECTED') setStep(null);
    });

  return (
    <div ref={root} className="flex flex-col gap-4 empty:hidden">
      {!connected && !step && (
        <div className="flex flex-col gap-2 sm:flex-row">
          {/* disabled 로 두면 누른 뒤 초점을 잃는다. 겹친 누름은 run 이 막는다 */}
          <button
            ref={opener}
            type="button"
            className={`${primaryButton} aria-disabled:opacity-60`}
            aria-disabled={busy === 'start'}
            onClick={start}
          >
            {busy === 'start' ? '준비하는 중' : 'ChatGPT 연결'}
          </button>
          {/* 마치기를 이미 보낸 주소는 다시 쓸 수 없다 */}
          {!completeError && (
            <button
              type="button"
              className={button}
              disabled={busy === 'start'}
              onClick={() => {
                setStartError(null);
                setStep({ signIn: null });
              }}
            >
              이미 로그인했으면 주소 붙여넣기
            </button>
          )}
        </div>
      )}

      {view === 'step' && (
        <div className="flex flex-col gap-4 rounded-lg border border-line p-4">
          <StepHeading>{step?.signIn ? 'ChatGPT 로그인' : '로그인 주소 붙여넣기'}</StepHeading>
          <p className="rounded-lg bg-surface p-4 font-semibold">
            로그인이 끝나면 마지막 페이지는 열리지 않습니다. 정상입니다. 그 페이지의 주소가 필요합니다.
          </p>
          {step?.signIn ? (
            <>
              <ol className="flex list-decimal flex-col gap-3 pl-5">
                <li>
                  <p>로그인 페이지를 새 탭에서 열어, 본인의 ChatGPT 계정으로 로그인하고 연결을 허용하세요.</p>
                  <a href={step.signIn.signInUrl} target="_blank" rel="noopener noreferrer" className={`${primaryButton} mt-2`}>
                    로그인 페이지 열기
                  </a>
                </li>
                <li>
                  페이지가 열리지 않으면 주소창을 눌러 주소 전체를 복사하세요. <CallbackStart />
                </li>
                <li>이 화면으로 돌아와 아래 칸에 붙여넣고 연결을 마치세요.</li>
              </ol>
              <p className="text-sm text-muted">
                iPhone 홈 화면에 추가한 앱에서는 주소를 복사하기 어려울 수 있습니다. 그러면 Safari 에서 이 사이트에 로그인해
                처음부터 다시 하세요. 앱에서 시작한 로그인은 Safari 에서 마칠 수 없습니다.
              </p>
              <Remaining expiresAt={step.signIn.expiresAt} />
            </>
          ) : (
            <p>
              열리지 않은 페이지의 주소창을 눌러 주소 전체를 복사하세요. <CallbackStart /> 로그인을 시작한 지 5분이 지났으면
              처음부터 다시 하세요.
            </p>
          )}
          <SecretForm
            field="callbackUrl"
            submitLabel="연결 마치기"
            send={complete}
            lostHint=""
            hint={({ code }) => (
              <p>
                주소를 다시 붙여넣으세요.
                {code === 'UNPROCESSABLE_REQUEST' &&
                  ' 가장 나중에 시작한 로그인의 주소만 쓸 수 있습니다. 그 주소가 없으면 처음부터 다시 하세요.'}
              </p>
            )}
            onCancel={() => setStep(null)}
          />
          <button type="button" className={button} disabled={busy !== null} onClick={start}>
            처음부터 다시
          </button>
        </div>
      )}

      {startError && (
        <ErrorNotice error={startError}>
          {startError.outcomeUnknown && <p>로그인을 시작하지 못했습니다. ChatGPT 연결을 다시 누르세요.</p>}
        </ErrorNotice>
      )}
      {completeError && (
        <ErrorNotice error={completeError}>
          {completeError.details.some(({ path }) => path === '/remoteConnection') && (
            <p className="font-semibold text-danger">
              {connected
                ? '지금 연결은 쓸 수 있습니다. ChatGPT 설정에서 끊으면 이 연결도 끊길 수 있습니다.'
                : '다시 로그인하기 전에 ChatGPT 설정에서 이 앱의 연결부터 끊으세요.'}
            </p>
          )}
          {lost && (
            <>
              <p>연결됐는지 아직 알 수 없습니다. 서버가 처리하고 있을 수 있으니 40초쯤 뒤에 다시 확인하세요.</p>
              <p>그래도 연결되지 않았으면 ChatGPT 설정에 남아 있는 이 앱의 연결을 끊고 처음부터 다시 하세요.</p>
              <Recheck reload={reload} />
            </>
          )}
        </ErrorNotice>
      )}
    </div>
  );
}

function CallbackStart() {
  return (
    <>
      <code className="inline-block break-all">http://127.0.0.1:1455/auth/callback</code> 으로 시작합니다.
    </>
  );
}

/** 매초 다시 그리는 것은 여기까지다. 이 기기의 시계가 틀릴 수 있어 시간이 지나도 보내는 것을 막지 않고 서버가 판단한다. */
function Remaining({ expiresAt }: { expiresAt: string }) {
  const now = useNow(1000);
  const seconds = Math.ceil((Date.parse(expiresAt) - now) / 1000);
  if (seconds <= 0) {
    return (
      <p role="alert" className="font-semibold text-danger">
        시간이 지났습니다. 처음부터 다시 하세요.
      </p>
    );
  }
  // timer 는 바뀔 때마다 읽어 주지 않는다
  return (
    <p role="timer" className="font-semibold">
      {Math.floor(seconds / 60)}분 {seconds % 60}초 남음
    </p>
  );
}

function Recheck({ reload }: { reload: () => Promise<void> }) {
  const [reading, setReading] = useState(false);
  return (
    <button
      type="button"
      className={`${button} aria-disabled:opacity-60`}
      aria-disabled={reading}
      onClick={() => {
        setReading(true);
        void reload().finally(() => setReading(false));
      }}
    >
      {reading ? '확인하는 중' : '연결 상태 다시 확인'}
    </button>
  );
}
