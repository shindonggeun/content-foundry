'use client';

import { useQueryClient } from '@tanstack/react-query';
import Link from 'next/link';
import { useEffect, useRef, useState, type RefObject } from 'react';
import { newKey, type ApiError, type ErrorCode } from '@/api/client';
import { previewGenerationPlans, type GenerationPlanOption, type GenerationPlanPreview } from '@/api/generation-plans';
import { settle } from '@/components/confirm-step';
import { ErrorNotice } from '@/components/error-notice';
import { localTime } from '@/components/file-parts';
import { recoverFocus } from '@/components/focus';
import { Facts } from '@/components/sound-parts';
import { alertBox, badge, button, dangerBadge, section, sectionHeading } from '@/components/styles';
import { useNow } from '@/components/use-now';
import { useSession } from '@/session/auth-gate';
import { recheckSession } from '@/session/session';
import { modes } from './approval-context';

type Refusal = NonNullable<GenerationPlanOption['refusal']>;
type Reason = { kind: string; why: string; todo: string; quotas?: true };

const SERVER = '서버 관리자가 서버 설정을 확인해야 합니다.';

/** 한도를 모르는 것과 모자란 것은 다르다. quotas 는 관리자가 한도 화면에서 볼 것이 있는 사유다. */
const REASONS: Record<Refusal, Reason> = {
  CONFIGURATION_MISSING: {
    kind: '서버 설정 필요', why: '이 안에 쓸 한도나 최대 차감량이 서버에 없거나 쓸 수 없는 값이라 계산하지 못했습니다.', todo: SERVER,
  },
  PRICE_UNAVAILABLE: {
    kind: '가격 확인 안 됨', why: '가격이 서버에 지정되지 않았거나 지금 유효한 무료 가격과 일치하지 않습니다.', todo: SERVER,
  },
  INVALID_DEMAND: {
    kind: '계산할 수 없음', why: '계산한 사용량이 한도와 비교할 수 없는 값입니다.', todo: SERVER,
  },
  ACCOUNT_MISMATCH: {
    kind: '계정 설정 오류', why: '서버에 지정한 계정이 없거나 이 용도에 쓰는 공급사의 공식 API 계정이 아닙니다.', todo: SERVER,
  },
  ACCOUNT_DISABLED: {
    kind: '계정 꺼짐', why: '이 안에 쓰는 공급사 계정이 꺼져 있습니다.', todo: '서버 관리자가 계정을 다시 켤지 정해야 합니다.',
  },
  POOL_MISMATCH: {
    kind: '한도 설정 오류', why: '서버에 지정한 한도가 지금 쓰는 한도와 다릅니다. 새 기간의 한도로 바뀌었을 수 있습니다.', todo: SERVER,
  },
  POOL_INACTIVE: {
    kind: '한도 기간 아님', why: '한도의 기간이 아직 시작하지 않았거나 끝났습니다.',
    todo: '기간이 끝났으면 관리자가 ‘한도’ 화면에서 남은 양을 입력해 새 기간을 여세요. 서버에 지정한 한도도 새 기간의 것으로 바꿔야 합니다.', quotas: true,
  },
  POOL_BLOCKED: {
    kind: '한도 차단됨', why: '이 안에 쓰는 한도가 막혀 있습니다.',
    todo: '관리자가 ‘한도’ 화면에서 막힌 이유를 확인하고 풀지 정해야 합니다.', quotas: true,
  },
  OBSERVATION_MISSING: {
    kind: '한도를 모름', why: '이번 기간에 남은 양을 입력한 기록이 없어 한도에 맞는지 알 수 없습니다.',
    todo: '관리자가 공급사 화면에서 남은 양을 보고 ‘한도’ 화면에 입력하세요.', quotas: true,
  },
  OBSERVATION_STALE: {
    kind: '한도를 모름', why: '남은 양을 확인한 지 24시간이 지났거나 이번 기간에 확인한 기록이 아니어서 한도에 맞는지 알 수 없습니다.',
    todo: '관리자가 ‘한도’ 화면에서 남은 양을 다시 입력하세요.', quotas: true,
  },
  OBSERVATION_FUTURE: {
    kind: '한도를 모름', why: '남은 양을 확인한 시각이 서버의 지금 시각보다 뒤라서 한도에 맞는지 알 수 없습니다.',
    todo: '관리자가 ‘한도’ 화면에서 확인한 시각을 보고, 그 시각이 지난 뒤 남은 양을 다시 입력하세요.', quotas: true,
  },
  EXHAUSTED: {
    kind: '한도 부족', why: '예상 사용량이 남은 한도보다 많습니다.',
    todo: '관리자가 ‘한도’ 화면에서 남은 양과 앱의 상한을 확인하세요. 대본을 줄이면 새 버전으로 다시 승인받아야 합니다.', quotas: true,
  },
};

const NO_VIDEO_SCENE: Reason = {
  kind: '영상 장면 확인 필요',
  why: '영상 프롬프트가 있는 장면이 없거나, 그런 장면의 목표 길이가 3~15초를 벗어났습니다.',
  todo: '영상 장면을 넣으려면 대본을 고쳐 새 버전으로 다시 승인받으세요.',
};

const expired = ({ expiresAt }: GenerationPlanOption, now: number) => !(Date.parse(expiresAt ?? '') > now);

/** 충족안이면 null 이다. 해시나 만료가 빠진 안은 거절 사유가 없어도 충족으로 보이지 않는다. */
function reasonOf({ mode, refusal, planHash, expiresAt, videoSeconds, videoCreditsUsd }: GenerationPlanOption): Reason | null {
  if (refusal === null) {
    return planHash !== null && expiresAt !== null ? null : {
      kind: '확인할 수 없음', why: '응답에 만료 시각이 없어 한도에 맞는지 알 수 없습니다.', todo: '다시 확인하세요.',
    };
  }
  if (refusal === 'INVALID_DEMAND' && mode === 'AI_VIDEO_INCLUDED' && (videoSeconds === 0 || videoCreditsUsd === null)) {
    return NO_VIDEO_SCENE;
  }
  return Object.hasOwn(REASONS, refusal) ? REASONS[refusal] : {
    kind: '만들 수 없음', why: `이 화면이 모르는 사유입니다: ${refusal}`, todo: '관리자에게 이 값을 알려 주세요.',
  };
}

// 이 거절은 보고 있는 콘텐츠가 최신이 아니라는 뜻이라 다시 읽는다
const REREAD: (ErrorCode | null)[] = ['VERSION_CONFLICT', 'APPROVAL_STALE', 'CONTENT_STATE_CONFLICT'];

type Outcome = { at: string; replayed: boolean; preview: GenerationPlanPreview | null; error: ApiError | null };

type Props = {
  /** 볼 수 있는 상태가 아니면 null 이다. */
  target: { revisionId: string; version: number } | null;
  /** 콘텐츠를 다시 읽게 한 거절. 구역이 사라져도 이유가 남게 위 화면이 갖는다. */
  refused: ApiError | null;
  onRefused: (error: ApiError | null) => void;
  onDenied: () => void;
  /** 이 구역에서 누른 버튼. 콘텐츠를 다시 읽는 사이 이 구역이 새로 생겨도 남게 위 화면이 갖는다. */
  pressedRef: RefObject<HTMLButtonElement | null>;
};

/** 승인한 대본의 두 제작안을 견줘 본다. 승인도 예약도 하지 않는다. */
export function GenerationPlan({ target, refused, onRefused, onDenied, pressedRef }: Props) {
  const { csrfToken } = useSession();
  const client = useQueryClient();
  const id = target && `${target.revisionId}/${target.version}`;
  // 어느 콘텐츠 버전에 보낸 것인지 함께 둔다. 버전이 바뀌면 앞의 결과와 늦은 응답은 보이지 않는다
  const [attempt, setAttempt] = useState<{ id: string; outcome: Outcome | null } | null>(null);
  const shown = attempt?.id === id ? attempt : null;
  const pending = shown !== null && shown.outcome === null;
  const { preview, error } = shown?.outcome ?? { preview: null, error: null };

  const latest = useRef<string | null>(null);
  const sending = useRef<string | null>(null);
  /** 아직 응답을 받지 못한 마지막 요청. 응답을 잃은 뒤 다시 누르면 같은 키로 그 결과를 묻는다. */
  const lost = useRef<{ id: string; key: string } | null>(null);
  useEffect(() => {
    latest.current = id;
    return () => void (latest.current = null);
  }, [id]);

  const root = useRef<HTMLElement>(null);
  const opener = useRef<HTMLButtonElement>(null);
  useEffect(() => {
    // 누른 버튼이 사라졌을 때만 옮긴다. 읽기만 하던 사람의 초점은 건드리지 않는다
    if (!pressedRef.current || pressedRef.current.isConnected) return;
    recoverFocus(opener.current ?? root.current ?? document.getElementById('script'), null, { preventScroll: true });
    pressedRef.current = opener.current;
  }, [id, pressedRef]);

  async function check() {
    // pending 은 다음 렌더에야 바뀌어 연달아 누른 두 번째를 막지 못한다
    if (!target || !id || sending.current === id) return;
    sending.current = id;
    const replayed = lost.current?.id === id;
    // 같은 키는 처음 결과를 돌려준다. 응답을 받았으면 새 키로 지금 잔액을 묻는다
    const key = replayed ? lost.current!.key : newKey();
    lost.current = { id, key };
    onRefused(null);
    setAttempt({ id, outcome: null });
    const { value, error } = await settle(previewGenerationPlans(target.revisionId, target.version, csrfToken, key));
    if (sending.current === id) sending.current = null;
    if (!error?.outcomeUnknown && lost.current?.key === key) lost.current = null;
    const reread = error !== null && REREAD.includes(error.code);
    const preview = value?.revisionId === target.revisionId && value.contentVersion === target.version ? value : null;
    const outcome = { at: new Date().toISOString(), replayed, preview, error };
    // 구역이 잠깐 가려졌다 같은 버전으로 돌아와도 결과를 잇는다. 그사이 새 버전에 보낸 것은 덮지 않는다
    setAttempt((now) => (now?.id !== id ? now : reread ? null : { id, outcome }));
    if (reread && latest.current === id) onRefused(error);
    if (!error) return;
    if (error.status === 404) onDenied();
    await recheckSession(client, error);
  }

  if (!target && !refused) return null;
  return (
    <section ref={root} tabIndex={-1} aria-labelledby="generation-plan" className={section}>
      <h2 id="generation-plan" className={sectionHeading}>제작 계획 미리보기</h2>
      {refused && (
        <ErrorNotice error={refused}>
          <p>예상 사용량을 계산하지 않았습니다. 콘텐츠를 다시 읽으니 지금 상태와 버전을 확인하세요.</p>
          {refused.code === 'APPROVAL_STALE' && (
            <p>
              유효한 대본 승인이 없거나 승인할 때의 제작 설정이 남아 있지 않습니다. 이 위에 ‘대본 다시 승인’이 보이면 대본을 고치지 않고
              그곳에서 다시 승인할 수 있습니다.
            </p>
          )}
        </ErrorNotice>
      )}
      {target && (
        <>
          <p>승인한 대본으로 만들 때의 예상 사용량을 두 제작안으로 견줘 봅니다.</p>
          <p className="font-medium">이 결과는 제작 승인이나 한도 예약이 아니며, 제작을 시작하지 않습니다.</p>
          {/* disabled 로 두면 누른 뒤 초점을 잃는다 */}
          <button
            ref={opener}
            type="button"
            className={`${button} aria-disabled:opacity-60`}
            aria-disabled={pending}
            onClick={(event) => {
              pressedRef.current = event.currentTarget;
              void check();
            }}
            onBlur={(event) => {
              // 창만 떠난 것이면 초점은 버튼에 남아 있다
              if (document.activeElement !== event.currentTarget) pressedRef.current = null;
            }}
          >
            {pending ? '확인하는 중' : shown ? '다시 확인' : '예상 사용량 확인'}
          </button>
          {error && (
            <ErrorNotice error={error}>
              {error.outcomeUnknown && <p>결과를 받지 못했습니다. 다시 누르면 앞서 보낸 요청의 결과를 확인합니다.</p>}
              {error.code === 'CHANNEL_ACCESS_DENIED' && <p>예상 사용량은 이 채널의 EDITOR 이상만 확인할 수 있습니다. 채널 관리자에게 권한을 요청하세요.</p>}
            </ErrorNotice>
          )}
          {shown?.outcome && !error && !preview && (
            <p role="alert" className={alertBox}>응답이 지금 콘텐츠의 버전과 달라 쓰지 않았습니다. 다시 확인하세요.</p>
          )}
          <Comparison pending={pending} outcome={shown?.outcome ?? null} />
        </>
      )}
    </section>
  );
}

function Comparison({ pending, outcome }: { pending: boolean; outcome: Outcome | null }) {
  const { user } = useSession();
  const preview = outcome?.preview;
  const ticking = useNow(preview ? 1000 : 60_000);
  // 받자마자 이미 만료된 결과를 다음 초까지 가능하다고 보이지 않는다
  const now = Math.max(ticking, Date.parse(outcome?.at ?? '') || 0);
  const refusals = preview?.plans.map(reasonOf) ?? [];
  return (
    <>
      <div role="status" className="font-medium">
        {pending ? '예상 사용량을 확인하고 있습니다' : preview && summary(preview, now)}
      </div>
      {preview && outcome && (
        <>
          <p className="text-sm text-muted">
            이 기기에서 결과를 받은 시각 {localTime(outcome.at)}
            . 그 뒤 다른 작업이 한도를 쓰면 달라질 수 있습니다.
            {outcome.replayed && ' 응답을 받지 못했던 요청을 다시 물은 결과라, 그 뒤에 바뀐 한도가 들어 있지 않을 수 있습니다. 최신 한도는 다시 확인하세요.'}
          </p>
          <ul className="grid gap-4 sm:grid-cols-2">
            {preview.plans.map((plan, index) => <Plan key={plan.mode} plan={plan} refusal={refusals[index]!} now={now} />)}
          </ul>
          {refusals.some(Boolean) && (
            <p className="text-sm">사유는 먼저 걸린 하나만 나옵니다. 해결한 뒤 다시 확인하면 다른 사유가 나올 수 있습니다.</p>
          )}
          {user.admin && refusals.some((refusal) => refusal?.quotas) && (
            <Link href="/quotas" className={button}>한도 화면 열기</Link>
          )}
          <p className="text-sm text-muted">
            두 안은 따로 계산한 대안입니다. 둘 다 한도에 맞아도 두 편을 함께 만들 수 있다는 뜻은 아닙니다. 영상 크레딧과 이미지 크레딧은 서로 다른
            계정에서 쓰므로 더하지 않습니다. 음성 글자 수는 상한이 아니라 어림값이고, 장면 영상의 목소리를 쓰는 채널도 음성 글자 수를 넣어 계산합니다.
          </p>
        </>
      )}
    </>
  );
}

function summary({ selectedMode, plans }: GenerationPlanPreview, now: number) {
  const fits = plans.filter((plan) => !reasonOf(plan));
  const live = fits.filter((plan) => !expired(plan, now));
  if (live.some(({ mode }) => mode === selectedMode)) {
    return `한도에 맞는 안 중 대본을 승인할 때의 우선순위가 가장 높은 안: ${modes[selectedMode!]}`;
  }
  if (live.length < fits.length) return '한도에 맞던 결과가 만료됐습니다. 다시 확인하세요.';
  if (live.length > 0) {
    return `한도에 맞는 안(${live.map(({ mode }) => modes[mode]).join(', ')})이 대본을 승인할 때의 채널 제작 우선순위에 없습니다. ` +
      '그 안으로 만들려면 채널 제작 설정에 넣고 대본을 고쳐 새 버전으로 승인받아야 합니다. 제작 우선순위만 바꾼 것은 고치지 않고 다시 승인할 수 없습니다. ' +
      '새 버전을 저장하면 이 화면의 대본 아래에서 검수를 요청할 수 있습니다.';
  }
  return '한도에 맞는다고 확인된 안이 없습니다. 안마다 이유를 확인하세요.';
}

const credits = (usd: string | null) => (usd === null ? '알 수 없음' : usd === '0' ? '쓰지 않음(0)' : `최대 ${usd} USD`);

function Plan({ plan, refusal, now }: { plan: GenerationPlanOption; refusal: Reason | null; now: number }) {
  const over = !refusal && expired(plan, now);
  return (
    <li className="flex min-w-0 flex-col gap-3 rounded-lg border border-line p-4 wrap-anywhere">
      <div className="flex flex-wrap items-center gap-2">
        <h3 className="font-semibold">{modes[plan.mode] ?? plan.mode}</h3>
        <span className={refusal || over ? dangerBadge : badge}>{refusal?.kind ?? (over ? '만료됨, 다시 확인' : '확인한 때 한도에 맞음')}</span>
      </div>
      {refusal && (
        <div>
          <p>{refusal.why}</p>
          <p className="mt-1 font-medium">{refusal.todo}</p>
        </div>
      )}
      <Facts
        facts={[
          ['AI 영상', `${plan.videoSeconds}초`],
          ['이미지', `${plan.imageCount}장`],
          ['음성', `약 ${plan.speechCharacters.toLocaleString('ko-KR')}자`],
          ['영상 크레딧 (Google)', credits(plan.videoCreditsUsd)],
          ['이미지 크레딧 (OpenAI)', credits(plan.imageCreditsUsd)],
          ...(refusal ? [] : [['만료', localTime(plan.expiresAt!)] as [string, string]]),
        ]}
      />
    </li>
  );
}
