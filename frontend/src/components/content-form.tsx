'use client';

import { useQueryClient } from '@tanstack/react-query';
import Link from 'next/link';
import { useRouter, useSearchParams } from 'next/navigation';
import { useEffect, useEffectEvent, useId, useRef, useState, type FormEvent } from 'react';
import { flushSync } from 'react-dom';
import type { Content } from '@/api/conversations';
import { dropAttempt, editAttempt, sendAttempt, useAttempt, useMissed, whenCreated, type Attempt } from '@/contents/attempts';
import { useSession } from '@/session/auth-gate';
import { textErrors } from '@/sounds/track';
import { UUID } from './asset-view';
import { ErrorNotice } from './error-notice';
import { StepHeading } from './focus';
import { button, heading, input, primaryButton } from './styles';
import { TextField } from './text-field';
import { useChannelName } from './use-channels';

const NO_ERRORS: Attempt['errors'] = { title: [], brief: [] };

export function ContentForm() {
  const channelId = useSearchParams()?.get('channel') ?? '';
  return UUID.test(channelId) ? (
    <>
      <Form key={channelId} channelId={channelId} />
      <Link href={`/channels/contents?id=${channelId}`} className={button}>
        이 채널의 콘텐츠
      </Link>
    </>
  ) : (
    <>
      <h1 className={heading}>콘텐츠 만들기</h1>
      <p>채널을 찾을 수 없습니다. 주소를 확인하세요</p>
      <Link href="/channels" className={button}>
        채널 목록
      </Link>
    </>
  );
}

function Form({ channelId }: { channelId: string }) {
  const id = useId();
  const client = useQueryClient();
  const router = useRouter();
  const { userId } = useSession().user;
  const nameOfChannel = useChannelName(channelId);
  const attempt = useAttempt(userId, channelId);
  const missed = useMissed(userId, channelId);
  const [created, setCreated] = useState<Content | null>(null);
  const form = useRef<HTMLFormElement>(null);

  const { title = '', brief = '', errors = NO_ERRORS, error = null, sending = false } = attempt ?? {};
  const conflict = error?.code === 'IDEMPOTENCY_CONFLICT';
  /** 이미 처리됐을 수 있는 글이다. 고치면 다른 요청이 되므로 보낸 그대로만 다시 보낸다. */
  const locked = attempt !== undefined && (attempt.unsettled || attempt.topicId !== null);

  const show = useEffectEvent((content: Content) => {
    setCreated(content);
    // 뒤로 갔을 때 빈 폼이 다시 열리지 않게 한다
    router.replace(`/contents/view?id=${content.contentId}`);
  });
  useEffect(() => whenCreated(client, userId, channelId, (content) => show(content)), [client, userId, channelId]);

  const written = title !== '' || brief !== '';
  // 새로고침하면 쓰던 글과 보낸 요청의 키가 사라진다
  useEffect(() => {
    if (!written) return;
    const confirmLeave = (event: BeforeUnloadEvent) => event.preventDefault();
    window.addEventListener('beforeunload', confirmLeave);
    return () => window.removeEventListener('beforeunload', confirmLeave);
  }, [written]);

  const edit = (change: Partial<Attempt>) => editAttempt(client, userId, channelId, change);

  function submit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    if (sending || conflict) return;
    const wrong = { title: textErrors(title, 200), brief: textErrors(brief, 4000) };
    if (wrong.title.length > 0 || wrong.brief.length > 0) {
      flushSync(() => edit({ errors: wrong }));
      return form.current?.querySelector<HTMLElement>('[aria-invalid=true]')?.focus();
    }
    void sendAttempt(client, userId, channelId);
  }

  function startOver() {
    dropAttempt(client, userId, channelId);
    form.current?.querySelector('input')?.focus();
  }

  if (created) {
    return (
      <>
        <StepHeading as="h1" className={heading}>
          콘텐츠를 만들었습니다
        </StepHeading>
        <p role="status">상세 화면을 여는 중입니다</p>
        <Link href={`/contents/view?id=${created.contentId}`} className={`${primaryButton} break-words`}>
          {created.topic.title} 상세
        </Link>
      </>
    );
  }
  return (
    <>
      <h1 className={heading}>
        콘텐츠 만들기 <span className="font-normal wrap-anywhere text-muted">{nameOfChannel}</span>
      </h1>
      <p className="text-sm text-muted">
        제목만 입력하면 주제를 저장하고 대본 작업으로 넘어갈 수 있습니다. ChatGPT 연결과 제작 설정은 나중에 해도 됩니다.
      </p>
      {missed && (
        <p role="status">
          앞에서 보낸 글로 콘텐츠를 만들었습니다.{' '}
          <Link href={`/contents/view?id=${missed.contentId}`} className="break-words underline decoration-line underline-offset-4 hover:decoration-ink">
            {missed.topic.title} 상세
          </Link>
        </p>
      )}
      {attempt && error && (
        <ErrorNotice error={error}>
          <p>{outcome(attempt)}</p>
          {error.code === 'CHANNEL_ACCESS_DENIED' && <>
            <p>콘텐츠는 이 채널의 EDITOR 이상만 만들 수 있습니다.</p>
            <p>채널 관리자에게 편집 권한을 요청하세요.</p>
          </>}
        </ErrorNotice>
      )}
      {attempt && !error && locked && !sending && <p role="status">{outcome(attempt)}</p>}
      <form ref={form} method="post" onSubmit={submit} className="flex flex-col gap-4">
        <TextField
          label="제목"
          name="title"
          hint="필수 · 예시 — 훈민정음은 왜 필요했을까? (200자까지)"
          title="공백이 아닌 글자"
          pattern=".*\S.*"
          required
          value={title}
          errors={errors.title}
          readOnly={sending || locked}
          onChange={({ target }) => edit({ title: target.value, errors: { ...errors, title: [] } })}
        />
        <div className="flex flex-col gap-1">
          <label htmlFor={id} className="font-medium">
            설명
          </label>
          <textarea
            id={id}
            name="brief"
            rows={6}
            className={`${input} py-2`}
            value={brief}
            readOnly={sending || locked}
            onChange={({ target }) => edit({ brief: target.value, errors: { ...errors, brief: [] } })}
            aria-invalid={errors.brief.length > 0}
            aria-describedby={`${id}-hint ${id}-errors`}
          />
          <p id={`${id}-hint`} className="text-sm text-muted">
            선택 · 예시 — 초등학생도 이해할 수 있게 1분으로 설명해 주세요. (4000자까지)
          </p>
          <p id={`${id}-errors`} className="text-sm break-words text-danger empty:hidden">
            {errors.brief.join(' ')}
          </p>
        </div>
        {/* disabled 로 두면 누른 뒤 초점을 잃는다 */}
        <button type="submit" className={`${primaryButton} aria-disabled:opacity-60`} aria-disabled={sending || conflict}>
          {sending ? '만드는 중' : locked ? '그대로 다시 보내기' : '만들기'}
        </button>
      </form>
      {locked && !sending && (
        <section aria-label="새로 쓰기" className="flex flex-col items-start gap-2 rounded-lg border border-line p-4">
          <p>
            이미 보낸 글이라 고칠 수 없습니다. 새로 쓰면 이 글을 버리고 다른 콘텐츠를 만듭니다. 앞에서 보낸 주제나 콘텐츠가
            이미 만들어졌을 수 있으니 먼저{' '}
            <Link href={`/channels/contents?id=${channelId}`} className="underline decoration-line underline-offset-4 hover:decoration-ink">
              콘텐츠 목록
            </Link>
            에서 확인하세요.
          </p>
          <p className="text-sm text-muted">주제만 등록됐으면 목록에 없습니다. 그 주제를 다시 찾는 화면은 아직 없습니다.</p>
          <button type="button" className={button} onClick={startOver}>
            새로 쓰기
          </button>
        </section>
      )}
    </>
  );
}

function outcome({ error, topicId, unsettled }: Attempt): string {
  if (error?.code === 'IDEMPOTENCY_CONFLICT') return '앞에서 보낸 주제나 콘텐츠가 이미 만들어졌을 수 있습니다. 콘텐츠 목록에서 확인하세요.';
  if (topicId === null) {
    return unsettled
      ? '주제가 등록됐는지 확인하지 못했습니다. 그대로 다시 보내도 주제와 콘텐츠는 하나만 만들어집니다.'
      : '아무것도 만들지 않았습니다. 입력은 그대로 있습니다.';
  }
  return unsettled
    ? '주제는 등록됐고, 콘텐츠가 만들어졌는지는 확인하지 못했습니다. 그대로 다시 보내도 콘텐츠는 하나만 만들어집니다.'
    : '주제는 등록됐고, 콘텐츠는 만들지 못했습니다. 그대로 다시 보내면 콘텐츠만 만듭니다.';
}
