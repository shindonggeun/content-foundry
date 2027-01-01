import { useQuery } from '@tanstack/react-query';
import Link from 'next/link';
import { useEffect, useEffectEvent } from 'react';
import type { ApiError } from '@/api/client';
import { denied } from '@/api/jobs';
import { Meta } from '@/components/meta';
import { openFile } from '@/components/sound-parts';
import { row, rows } from '@/components/styles';
import { useSession } from '@/session/auth-gate';
import { isEnded, isStuck, readProduction, scenesOf, sceneNames, standingOf, stepOf, type MadeScene, type Read } from './first-review-data';
import { statuses } from './progress';
import { HELD, RENDER_REASONS } from './render-progress';

const AGAIN = '다시 접수해 새로 만들어야 합니다.';
const CLIP = '그대로 다시 접수하면 거절됩니다. 이 장면에 영상을 직접 연결한 뒤 다시 접수하세요.';
const REPORT = '서버 관리자에게 작업 ID와 오류 코드를 알려 주세요.';

const BUDGET: Record<string, string> = {
  ACCOUNT_MISMATCH: '접수할 때 정한 공급사 계정이 이 요청과 맞지 않습니다.',
  ACCOUNT_DISABLED: '공급사 계정이 꺼져 있습니다.',
  PRICE_UNKNOWN: '지금 쓸 가격이 등록돼 있지 않습니다.',
  CASH_NOT_ALLOWED: '돈으로 치르는 가격이라 쓰지 않습니다.',
  NO_POOL: '지금 기간에 쓸 한도가 없습니다.',
  POOL_BLOCKED: '이 한도를 쓰지 못하게 막아 두었습니다.',
  OBSERVATION_MISSING: '남은 한도를 확인한 기록이 없습니다.',
  OBSERVATION_STALE: '남은 한도를 확인한 기록이 오래됐습니다.',
  EXHAUSTED: '남은 한도가 모자랍니다.',
};

/** 장면 작업의 오류 코드와 할 일. 뜻은 서버의 SceneAssetHandler, ProviderCalls, BudgetLedger, ProductionStop 과 작업의 공통 코드에서 왔다. */
export const SCENE_REASONS: Record<string, [why: string, todo: string]> = {
  SCENE_GENERATION_FAILED: ['공급사가 만들기를 실패로 끝냈습니다.', AGAIN],
  SCENE_RESULT_UNUSABLE: [
    '공급사가 준 결과의 형식이 다르거나 영상이 장면보다 짧아 저장하지 않았습니다.', `${AGAIN} 같은 이유로 또 멈추면 영상을 직접 연결하세요.`,
  ],
  SCENE_NOT_SAVED: ['만든 파일은 저장했지만 결과를 적지 못했습니다.', '다시 접수하면 저장한 파일을 먼저 찾습니다.'],
  SCENE_FILE_UNREADABLE: ['저장된 파일을 쓸 수 없고, 같은 자리에 다시 저장할 수도 없습니다.', CLIP],
  SCENE_IMAGE_MISSING: ['영상을 만들 때 쓸 그림을 저장소에서 찾지 못했습니다.', CLIP],
  SCENE_INPUT_INVALID: ['작업이 가리키는 제작이나 장면을 찾지 못했습니다. 앱의 결함일 수 있습니다.', REPORT],
  SCENE_PROMPT_MISSING: ['이미지나 영상 프롬프트가 비어 있습니다.', '대본에 프롬프트를 적거나 이 장면에 영상을 직접 연결한 뒤 다시 접수하세요.'],
  SCENE_PROVIDER_MISMATCH: ['공급사가 이 장면의 입력을 받지 않거나 시험용 공급사가 아니어서 보내지 않았습니다.', REPORT],
  SCENE_UNAVAILABLE: [
    '데이터베이스나 파일 저장소를 쓸 수 없었습니다.', '서버 관리자에게 데이터베이스와 파일 저장소를 확인해 달라고 한 뒤 다시 접수하세요.',
  ],
  PROVIDER_REJECTED: ['공급사가 요청을 받지 않았습니다.', '잠시 뒤 다시 접수하세요. 되풀이되면 서버 관리자에게 알려 주세요.'],
  PRODUCTION_PAUSED: ['제작이나 공급사를 정지해 요청을 보내지 않았습니다.', '관리자가 정지를 푼 뒤 다시 접수하세요.'],
  ...Object.fromEntries(Object.entries(BUDGET).map(([name, why]) => (
    [`BUDGET_${name}`, [why, '관리자에게 공급사의 계정, 가격과 한도를 확인해 달라고 한 뒤 다시 접수하세요.']]))),
  APPROVAL_STALE: [RENDER_REASONS.APPROVAL_STALE!.why, '지금 내용을 확인하고 다시 접수하세요.'],
  PRODUCTION_SUPERSEDED: [RENDER_REASONS.PRODUCTION_SUPERSEDED!.why, '지금 내용을 확인하고 다시 접수하세요.'],
  LEASE_EXPIRED: [RENDER_REASONS.LEASE_EXPIRED!.why, REPORT],
  CANCEL_REQUESTED: ['실행하는 도중에 취소해 공급사에 보낸 요청의 결과를 모릅니다.', REPORT],
  UNCLASSIFIED_ERROR: ['공급사에 보낸 요청의 결과를 확인하지 못했거나, 서버가 분류하지 못한 오류로 멈췄습니다.', REPORT],
};

/** 사람이 결과를 대조할 때까지 서버가 다시 보내지 않는 작업의 할 일. */
const RECONCILE = '다시 접수해도 이 작업은 풀리지 않습니다. 채널의 OWNER가 요청의 결과를 확인하고 이 작업을 다시 내야 이어집니다. 이 관리 화면에는 그 버튼이 아직 없어 API로 해야 합니다.';

/** 걸린 단계의 이유와 할 일. 작업의 상태는 결과가 아니라서 만들지 못했다고 말하지 않는다. act 가 false 면 잇지 않을 제작이라 할 일을 말하지 않는다. */
function explain(scene: MadeScene, act: boolean): (string | false)[] {
  const step = stepOf(scene);
  if (!step) return ['영상 작업이 보이지 않아 어디까지 됐는지 알 수 없습니다.'];
  const { status, lastErrorCode: code } = step;
  const [why, todo] = code && Object.hasOwn(SCENE_REASONS, code) ? SCENE_REASONS[code]!
    : [code ? `이 화면이 모르는 이유입니다: ${code}` : '멈춘 이유가 적혀 있지 않습니다.', `무엇을 해야 하는지는 알 수 없습니다. ${REPORT}`];
  switch (status) {
    case 'RETRY_WAIT': return code === HELD ? ['자동 제작을 정지해 기다립니다. 정지를 풀면 1분쯤 안에 이어서 실행합니다.'] : [`직전 시도가 멈췄습니다. ${why}`, '자동으로 다시 실행합니다.'];
    case 'FAILED': case 'BLOCKED': return [why, act && todo];
    case 'CANCELLED': return ['사람이 취소했거나 다시 접수하면서 취소됐습니다.', act && AGAIN];
    case 'NEEDS_RECONCILIATION': return [why, act && RECONCILE];
    // 실행 중이거나 기다리는 작업의 코드는 앞 시도의 것이다
    case 'WAITING_DEPENDENCY': case 'READY': case 'RUNNING': case 'SUCCEEDED': return [];
    default: return [`장면 작업에서 쓰지 않는 상태라 이어지는지 알 수 없습니다. ${REPORT}`];
  }
}

const STEPS: Record<string, string> = { IMAGE: '그림', VIDEO: '영상' };
const isMade = ({ steps }: MadeScene) => steps.some(({ step, status }) => step === 'VIDEO' && status === 'SUCCEEDED');
const isUnknown = (scene: MadeScene) => stepOf(scene)?.status === 'NEEDS_RECONCILIATION';

/** 앱이 만드는 장면마다 그림과 영상 작업의 상태, 멈춘 이유와 할 일. 완성본이 있으면 볼 것이 없다. */
export function SceneProgress({ read }: { read: Read }) {
  const current = read.target?.review.currentProduction;
  if (!current || current.finished) return null;
  const scenes = scenesOf(current);
  if (!scenes) return <p>앱이 만드는 장면의 진행을 보일 수 없습니다. 서버의 응답이 이 화면이 아는 모양과 다릅니다.</p>;
  if (scenes.length === 0) return null;
  const standing = standingOf(read);
  const act = standing === 'MOVING' || standing === 'STOPPED';
  const ended = scenes.filter(isEnded);
  const unknown = scenes.filter(isUnknown);
  return (
    <div className="flex flex-col gap-3 wrap-anywhere">
      {/* 글이 바뀔 때만 낭독된다. 다시 읽을 때마다 달라지는 값을 넣지 않는다 */}
      <p role="status" className="font-medium">
        {['STALE', 'RETURNED', 'REVOICED'].includes(standing!) && '앞의 제작에서 '}앱이 만드는 장면 {scenes.length}개 가운데 {scenes.filter(isMade).length}개의 작업이 끝났습니다.
        {ended.length > 0 && ` ${sceneNames(ended)}의 작업은 멈췄습니다.`}
        {unknown.length > 0 && ` ${sceneNames(unknown)}의 작업은 결과를 대조해야 합니다.`}
      </p>
      <ol aria-label="앱이 만드는 장면" className={rows}>
        {scenes.map((scene) => {
          const step = stepOf(scene);
          const shown = step && (isEnded(scene) || isUnknown(scene) || step.status === 'RETRY_WAIT') && step.lastErrorCode !== HELD;
          return (
            <li key={scene.sceneNo} className={row}>
              <div className="flex flex-wrap items-center gap-x-4">
                <span className="font-medium">장면 {scene.sceneNo}</span>
                {scene.steps.map(({ step: name, jobId, status }) => {
                  const label = `${STEPS[name] ?? `모르는 단계(${name})`} · ${name === 'VIDEO' && step?.step === 'IMAGE' ? '그림을 기다림' : statuses[status] ?? `모르는 상태(${status})`}`;
                  return <Link key={name} href={`/jobs/view?id=${jobId}`} aria-label={`장면 ${scene.sceneNo} ${label}`} className={openFile}>{label}</Link>;
                })}
              </div>
              {explain(scene, act).map((line) => line && <p key={line}>{line}</p>)}
              {scene.regenerated && !isMade(scene) && <p>공급사가 실패로 끝내 스스로 다시 만드는 한 번을 이미 썼습니다. 또 실패로 끝내면 바로 멈춥니다.</p>}
              {shown && <Meta items={[step.status !== 'CANCELLED' && step.lastErrorCode && `오류 코드 ${step.lastErrorCode}`, `작업 ID ${step.jobId}`]} />}
            </li>
          );
        })}
      </ol>
      {act && ended.length > 0 && (
        <>
          <p>
            다시 접수한 뒤에도 멈춘 장면의 작업이 그대로면, 앞의 요청에서 받을 수 있는 결과가 남아 새로 만들지 않은 것입니다. 그때는 채널의 OWNER가 그 작업을
            다시 내야 하고, 이 관리 화면에는 그 버튼이 아직 없습니다.
          </p>
          <p>영상을 직접 연결하거나 대본을 고치면 새 제작이 됩니다. 앱이 앞에서 만든 그림과 영상은 쓰지 않습니다.</p>
        </>
      )}
    </div>
  );
}

type Current = Awaited<ReturnType<typeof readProduction>>;

/** 이 값이 다르면 할 일이 달라질 수 있어 전체를 다시 읽는다. 장면 하나가 나아간 것은 들지 않는다. */
const turnOf = (current: Current) => current && JSON.stringify([current.jobId, current.jobStatus, current.valid, isStuck(current)]);

/** 합성이 장면을 기다리고, 스스로 바뀔 것이 남았는지. 멈춘 장면이 있어도 다른 장면은 이어서 만든다. */
const isGoing = (current: Current) => current?.jobStatus === 'WAITING_DEPENDENCY' && !!scenesOf(current)?.length &&
  (!isStuck(current) || scenesOf(current)!.some((scene) => ['READY', 'RUNNING', 'RETRY_WAIT'].includes(stepOf(scene)?.status ?? '')));

/** 더 물을 수 없다. 409 면 확인할 대상이 없어졌다. */
const isGone = (error: ApiError | null) => denied(error) || error?.status === 409;

/**
 * 합성이 장면을 기다리는 동안 1차 확인의 조회 하나로 장면의 진행만 다시 읽는다. 멈추거나 이어지거나 제작이 바뀌면 refresh 로 전체를 한 번 읽는다.
 * 돌려주는 read 는 진행을 보일 때만 쓴다. 장면의 진행만 새것이고, 사람이 확인할 값은 전체를 읽은 그대로다.
 * @param readAt 전체를 읽은 시각. 다시 읽으면 그때부터 센다
 */
export function useLiveScenes<T extends Read | null | undefined>(read: T, readAt: number, paused: boolean, refresh: () => void) {
  const { user } = useSession();
  const contentId = read?.content.contentId;
  const current = read?.target?.review.currentProduction ?? null;
  const waits = isGoing(current);
  const isMoved = (next: Current | undefined) => next !== undefined && turnOf(next) !== turnOf(current);
  const { data, error } = useQuery({
    queryKey: ['scene-progress', user.userId, contentId, readAt],
    queryFn: ({ signal }) => readProduction(contentId!, signal),
    enabled: ({ state }) => waits && !paused && !isGone(state.error),
    gcTime: 0,
    // 방금 전체를 읽었으므로 한 간격 뒤에 처음 묻는다
    initialData: current,
    staleTime: 5000,
    refetchOnWindowFocus: false,
    refetchInterval: ({ state }) => (isMoved(state.data) || !isGoing(state.data ?? null) ? false : 5000),
  });
  const moved = waits && isMoved(data);
  const gone = waits && isGone(error);
  const reread = useEffectEvent(refresh);
  useEffect(() => {
    if (moved || gone) reread();
  }, [moved, gone]);
  // 그 사이 다시 접수했으면 다른 작업이 기다리는 장면이다
  const latest = waits && data?.jobId === current!.jobId ? data : null;
  const review = read?.target?.review;
  return {
    read: latest && review ? { ...read, target: { ...read.target, review: { ...review, currentProduction: { ...current!, scenes: latest.scenes } } } } as T : read,
    /** 합성이 장면을 기다려, 합성 작업만 따로 물을 까닭이 없다. */
    waits: current?.jobStatus === 'WAITING_DEPENDENCY' && !!scenesOf(current)?.length,
    moved: moved || gone,
    unread: waits && error !== null,
  };
}
