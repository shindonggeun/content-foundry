import type { ApiError } from '@/api/client';
import { getRevision, type ContentState, type Revision } from '@/api/contents';
import { getContent, getScriptDecisions, type Content } from '@/api/conversations';
import { getFirstReview, type FirstReview, type ScriptDecision } from '@/api/first-review';
import { getJob, latestRender, type Job } from '@/api/jobs';
import { getNarrationPlan, type NarrationPlan } from '@/api/revisions';
import { UUID } from '@/components/asset-view';
import { settle } from '@/components/confirm-step';
import { statuses } from './progress';

export type Target = {
  review: FirstReview;
  revision: Revision;
  /** 접수하면서 대본도 승인할 때 사람이 먼저 볼 마지막 결정. 없거나 대본이 이미 승인됐으면 null, 읽지 못했으면 undefined 다. */
  decision: ScriptDecision | null | undefined;
  /** 앱 음성을 쓰는 제작에서 들려줄 줄 계획. 저장한 계획이 없거나 장면 영상의 목소리를 쓰면 null, 읽지 못했으면 undefined 다. */
  plan: NarrationPlan | null | undefined;
};
export type Read = {
  content: Content;
  /** 서버가 확인할 대상을 주지 않은 이유(409). */
  refusal: ApiError | null;
  /** refusal 도 없이 null 이면 응답의 모양이 다르거나 대본이 맞지 않아 승인할 수 있는지 모른다. */
  target: Target | null;
  /** 마지막 합성 작업. 멈춘 이유와 재시도는 여기에만 있다. 없으면 null, 읽지 못했으면 undefined 다. */
  render: Job | null | undefined;
};

const HASH = /^[0-9a-f]{64}$/;
const nullOr = (type: string, value: unknown) => value === null || typeof value === type;

/** 배포하는 동안 앞의 버전이 답하면 필드가 없다. 모르는 것을 문제가 없는 것으로 보지 않는다. */
function readable({
  topic, evidence, script, production, productionSettingsVersion, voiceSource, captionPresetId, scenes, problems, currentProduction: current, acceptanceEnabled,
  lastScriptDecisionId, narrationTrackId,
}: FirstReview) {
  return [topic, evidence, script, production].every((target) => target && UUID.test(target.subjectId) &&
      Number.isInteger(target.subjectVersion) && HASH.test(target.subjectHash) && nullOr('string', target.approvalId)) &&
    typeof topic.title === 'string' && nullOr('string', topic.brief) &&
    evidence.approvalId !== null && Number.isInteger(productionSettingsVersion) && !!voiceSource && !!captionPresetId &&
    Array.isArray(scenes) && scenes.every((scene) => scene && Number.isInteger(scene.sceneNo) &&
      (scene.assetId === null || UUID.test(scene.assetId)) && typeof scene.voiceChecked === 'boolean' &&
      nullOr('string', scene.tool) && nullOr('boolean', scene.visibleWatermark) && ['boolean', 'undefined'].includes(typeof scene.willGenerate)) &&
    Array.isArray(problems) && problems.every((problem) => problem && nullOr('number', problem.sceneNo) && typeof problem.reason === 'string') &&
    (current === null || (!!current && typeof current.valid === 'boolean' && typeof current.finished === 'boolean' &&
      UUID.test(current.jobId) && Object.hasOwn(statuses, current.jobStatus))) &&
    typeof acceptanceEnabled === 'boolean' && (lastScriptDecisionId === null || UUID.test(lastScriptDecisionId)) &&
    (voiceSource !== 'APP_SPEECH' || narrationTrackId === null || UUID.test(narrationTrackId));
}

/** 보이는 대본이 승인할 그 대본인지. */
const matches = ({ currentRevision }: Content, { script, scenes }: FirstReview, revision: Revision) =>
  currentRevision?.revisionId === script.subjectId && revision.revisionId === script.subjectId &&
  revision.scriptSubjectHash === script.subjectHash && revision.scenes.length === scenes.length &&
  revision.scenes.every(({ sceneId }, index) => sceneId === scenes[index]!.sceneId);

async function readRender({ channelId, contentId }: Content, review: FirstReview | null, signal: AbortSignal) {
  // 1차 확인을 읽을 수 없으면 지금 제작을 모른다. 작업 목록에서 찾는다
  if (!review) return latestRender(channelId, contentId, signal);
  return review.currentProduction && getJob(review.currentProduction.jobId, signal);
}

/** 접수하면서 대본도 승인하면 덮을 결정이 있는지. 유효한 대본 승인은 그대로 묶어 덮지 않는다. */
const covers = ({ script, lastScriptDecisionId }: FirstReview) => script.approvalId === null && lastScriptDecisionId !== null;

async function readDecision(review: FirstReview, signal: AbortSignal) {
  if (!covers(review)) return null;
  const { items: [last = null] } = await getScriptDecisions(review.script.subjectId, signal);
  // 반려를 승인으로 보이지 않게, 모르는 답은 읽지 못한 것으로 본다
  if (last && !(['APPROVE', 'REJECT'].includes(last.decision) && nullOr('string', last.notes))) throw new Error('모르는 대본 결정');
  return last;
}

/** 접수하면 앱이 그림과 영상을 만들 장면. 이미 접수했으면 그 제작이 앞서 만든 장면도 든다. */
export const generatedOf = ({ scenes }: FirstReview) => scenes.filter(({ willGenerate }) => willGenerate);

/** 저장한 줄 계획의 앱 음성을 쓰는지. */
const speaks = ({ voiceSource, narrationTrackId }: FirstReview) => voiceSource === 'APP_SPEECH' && narrationTrackId !== null;

/** 승인이 묶을 그 줄 계획이고 모두 들려줄 수 있는지. 음성이 없는 줄은 서버가 승인할 수 없는 이유로 알렸을 때만 있을 수 있다. */
const fits = ({ trackId, lines }: NarrationPlan, { narrationTrackId, problems, scenes }: FirstReview) =>
  trackId === narrationTrackId && Array.isArray(lines) && lines.length > 0 && lines.every((line) => line && Number.isInteger(line.lineNo) &&
    scenes.some(({ sceneId }) => sceneId === line.sceneId) && typeof line.displayText === 'string' && typeof line.spokenText === 'string' &&
    (line.audio === null ? problems.length > 0 : !!line.audio && UUID.test(line.audio.assetId) && Number.isInteger(line.audio.durationMs)));

/** 승인이 덮을 결정이나 묶을 음성을 사람에게 보이지 못한 까닭. 못 본 반려를 덮거나 못 들은 음성을 승인하지 않게 그동안 승인을 막는다. */
export function doubtOf({ review, decision, plan }: Target) {
  if (decision === undefined) return 'UNREAD';
  if (covers(review) && decision?.approvalId !== review.lastScriptDecisionId) return 'MISMATCH';
  if (plan === undefined) return 'PLAN_UNREAD';
  const known = plan ? fits(plan, review) : review.voiceSource !== 'APP_SPEECH' || review.problems.length > 0;
  return known ? null : 'PLAN_MISMATCH';
}

export type Voice = NarrationPlan['lines'][number] & { key: string; name: string };
/** 들려줄 줄. key 는 줄의 자리와 글, 음성이라, 같으면 줄 계획이 바뀌어도 이미 들은 줄이다. */
export function voicesOf(target: Target): Voice[] {
  const { plan, review } = target;
  if (!plan || doubtOf(target)) return [];
  return review.scenes.flatMap(({ sceneId, sceneNo }) => plan.lines.filter((line) => line.sceneId === sceneId)
    .map((line, index) => ({ ...line, key: JSON.stringify(line), name: `장면 ${sceneNo}의 ${index + 1}번째 줄` })));
}

async function readOnce(contentId: string, signal: AbortSignal): Promise<Read> {
  const [content, { value, error }] = await Promise.all([getContent(contentId, signal), settle(getFirstReview(contentId, signal))]);
  if (error && error.status !== 409) throw error;
  const review = value && readable(value) ? value : null;
  const [revision, render, decision, plan] = await Promise.all([
    review && getRevision(contentId, review.script.subjectVersion, signal),
    readRender(content, review, signal).catch(() => undefined),
    review && readDecision(review, signal).catch(() => undefined),
    review && speaks(review) ? getNarrationPlan(review.script.subjectId, signal).catch(() => undefined) : null,
  ]);
  return { content, refusal: error, target: review && revision && matches(content, review, revision) ? { review, revision, decision, plan } : null, render };
}

/** 따로 읽는 사이 접수되거나 작업이 끝나거나 대본을 결정하거나 음성이 바뀌어 서로 맞지 않는다. 영상을 바꿨다가 되돌려 접수 전으로 돌아온 것도 이렇게 보이지만, 한 번 더 읽어도 같다. */
function crossed({ content: { state }, target, render }: Read) {
  if (!target) return false;
  if (['MISMATCH', 'PLAN_MISMATCH'].includes(doubtOf(target) ?? '')) return true;
  const current = target.review.currentProduction;
  if (!current) return ACCEPTED.includes(state);
  return (current.valid && !ACCEPTED.includes(state)) || (!!render && MOVING.includes(render.status) !== MOVING.includes(current.jobStatus));
}

/** 한 번에 읽는 조회가 없어 그 사이 대본이 바뀌거나 접수되면 서로 맞지 않는다. 그때는 한 번 더 읽는다. */
export async function readFirstReview(contentId: string, signal: AbortSignal) {
  const read = await readOnce(contentId, signal);
  return (read.target || read.refusal) && !crossed(read) ? read : readOnce(contentId, signal);
}

type Production = NonNullable<FirstReview['currentProduction']>;
export type MadeScene = Production['scenes'][number];

/** 지금 제작만 읽는다. 진행을 보일 때만 쓰고, 사람이 확인한 값으로 쓰지 않는다. */
export async function readProduction(contentId: string, signal: AbortSignal) {
  const review = await getFirstReview(contentId, signal);
  if (!readable(review)) throw new Error('모르는 1차 확인');
  return review.currentProduction;
}

/** 그 제작에서 앱이 만드는 장면. 앞의 버전이 답하면 없으므로 비우고, 모양이 다르면 모르므로 null 이다. */
export function scenesOf({ scenes }: Production): MadeScene[] | null {
  if (scenes === undefined) return [];
  return Array.isArray(scenes) && scenes.every((scene) => scene && Number.isInteger(scene.sceneNo) && Array.isArray(scene.steps) && scene.steps.every(Boolean)) ? scenes : null;
}

/** 장면이 지금 걸린 단계. 영상이 그림을 기다리면 그림이다. 그 밖에는 그림을 이미 만들었으므로 그림 작업의 상태를 보지 않는다. */
export function stepOf({ steps }: MadeScene) {
  const video = steps.find(({ step }) => step === 'VIDEO');
  return video?.status === 'WAITING_DEPENDENCY' ? steps.find(({ step }) => step === 'IMAGE') ?? video : video;
}

export const isMade = ({ steps }: MadeScene) => steps.some(({ step, status }) => step === 'VIDEO' && status === 'SUCCEEDED');

/** 스스로 이어지지 않는 상태. 대조할 작업은 다시 접수해도 새로 만들지 않아 들지 않는다. */
const ENDED: Job['status'][] = ['FAILED', 'CANCELLED', 'BLOCKED'];
export const isEnded = (scene: MadeScene) => ENDED.includes(stepOf(scene)?.status as Job['status']);
/** 만든 파일을 쓸 수 없어, 다시 접수해도 서버가 새로 만들지 않고 거절하는 장면. */
export const needsClip = (scene: MadeScene) => isEnded(scene) && ['SCENE_FILE_UNREADABLE', 'SCENE_IMAGE_MISSING'].includes(stepOf(scene)!.lastErrorCode ?? '');
/** 다시 접수해도 서버가 그대로 둘 수 있는 장면. 실패한 작업에 받을 결과가 남았으면 그렇다. 취소된 작업은 결과가 없으면 새로 만들거나 거절하므로 들지 않는다. */
export const mayBeHeld = (scene: MadeScene) => isEnded(scene) && stepOf(scene)!.status !== 'CANCELLED' && !needsClip(scene);
export const sceneNames = (scenes: { sceneNo: number }[]) => `장면 ${scenes.map(({ sceneNo }) => sceneNo).join(', ')}`;

/**
 * 합성이 기다리는 장면이 멈춰 스스로 시작할 수 없는지. 서버는 합성이 실제로 기다리는 작업만 보지만 응답으로는 가를 수 없어 모두 센다. 그래서
 * 받을 결과가 남아 서버가 새로 만들지 않을 작업과, 결과를 적은 뒤 취소되거나 실패해 다시 접수한 합성이 기다리지 않는 작업도 멈춘 것으로 본다.
 */
export const isStuck = (current: Production) => current.jobStatus === 'WAITING_DEPENDENCY' && !!scenesOf(current)?.some(isEnded);

/** 다시 접수하면 같은 제작을 이어 이미 만든 장면을 다시 만들지 않는지. 아니면 새 제작이라 앞에서 만든 것을 쓰지 않는다. */
export const continues = ({ currentProduction: current, production }: FirstReview) => !!current?.valid && !current.finished && production.approvalId !== null;

/**
 * 승인할 수 없는 이유가 모두 지금 제작에서 앱이 만드는 장면의 것인지. 접수한 뒤 서버가 장면 만들기를 끄면 그렇다. 새로 접수하는 것만 막히고 접수한
 * 제작은 끝까지 진행된다.
 */
export function blocksOnlyNew({ problems, currentProduction: current }: FirstReview) {
  const made = (current?.valid && scenesOf(current)) || [];
  return problems.every((problem) => made.some(({ sceneNo }) => sceneNo === problem.sceneNo));
}

/** 사람이 본 것. 이름마다 견줘 달라진 것을 그 이름으로 알린다. */
export type Seen = Record<string, unknown>;
const STATE = '콘텐츠의 상태';
const APPROVED = '이미 승인된 대상';
const SIZES = '연결한 영상의 크기나 길이';
const SPEECH = `앱 음성이나 ${SIZES}`;
/** 제작의 해시에 들지 않아 서버가 접수할 때 견주지 않는다. 사람이 보지 못한 장면을 만들게 하지 않게 화면이 견준다. */
export const GENERATED = '앱이 만들 장면';
/** 승인이 묶을 줄 계획. */
export const VOICE = '앱 음성';
export const TOPIC = '주제';
export const TITLE = '주제의 제목';
export const BRIEF = '주제의 설명';
export const EVIDENCE = '근거 회차';
export const SCRIPT = '대본';
/** SCRIPT 로 시작하면 대본이 바뀐 것으로 센다. */
export const DECISION = '마지막 대본 결정';
export const SETTINGS = '제작 설정';
const ofScene = (sceneNo: number) => `장면 ${sceneNo}의 `;
export const clipOf = (sceneNo: number) => `${ofScene(sceneNo)}영상`;
export const sceneChanged = (changes: string[], sceneNo: number) => changes.some((name) => name.startsWith(ofScene(sceneNo)));

export function seenOf({ state, archivedAt }: Content, { review }: Target): Seen {
  const { topic, evidence, script, production, productionSettingsVersion, voiceSource, captionPresetId, scenes, problems, lastScriptDecisionId, narrationTrackId } = review;
  return {
    // 합성이 시작되고 끝나는 것은 사람이 다시 볼 변경이 아니다
    [STATE]: [ACCEPTED.includes(state) ? 'RENDER_READY' : state, !!archivedAt],
    [TOPIC]: topic.subjectHash,
    [TITLE]: topic.title,
    [BRIEF]: topic.brief,
    [EVIDENCE]: [evidence.subjectVersion, evidence.subjectHash],
    [SCRIPT]: [script.subjectId, script.subjectVersion, script.subjectHash],
    [DECISION]: lastScriptDecisionId,
    [SETTINGS]: [productionSettingsVersion, voiceSource, captionPresetId],
    ...Object.fromEntries(scenes.flatMap(({ sceneNo, assetId, tool, visibleWatermark, voiceChecked }) => [
      [clipOf(sceneNo), assetId],
      [`${ofScene(sceneNo)}도구, 워터마크나 목소리 확인`, [tool, visibleWatermark, voiceChecked]],
    ])),
    [GENERATED]: generatedOf(review).map(({ sceneNo }) => sceneNo),
    ...(speaks(review) && { [VOICE]: narrationTrackId }),
    [voiceSource === 'APP_SPEECH' ? SPEECH : SIZES]: production.subjectHash,
    [APPROVED]: [topic, evidence, script, production].map(({ approvalId }) => approvalId !== null),
    '승인할 수 없는 이유': problems,
  };
}

export function changesOf(seen: Seen, now: Seen) {
  const names = Object.keys({ ...seen, ...now }).filter((name) => JSON.stringify(seen[name]) !== JSON.stringify(now[name]));
  // 주제의 해시는 제목과 설명을 묶는다. 제작의 해시는 대본, 설정, 영상, 줄 계획이 바뀌어도 달라지고, 크기와 길이, 빠졌던 음성이 생긴 것은 응답에서 견주지 않아 다른 까닭이 없을 때만 안다
  const known = (...causes: string[]) => names.some((name) => causes.some((cause) => name.startsWith(cause)));
  return names.filter((name) => (name !== TOPIC || !known(TITLE, BRIEF)) && (![SIZES, SPEECH].includes(name) || !(names.includes(VOICE) || known(SCRIPT, SETTINGS, '장면 '))));
}

/** 접수하면 콘텐츠의 상태와 승인된 대상도 바뀐다. 이것은 다시 확인받을 변경이 아니다. */
export const withAccepted = (seen: Seen, now: Seen): Seen => ({ ...seen, [STATE]: now[STATE], [APPROVED]: now[APPROVED] });
/** 대본이 승인돼 있으면 접수가 덮을 결정이 없어, 마지막 결정은 다시 확인받을 변경이 아니다. 그 뒤의 반려는 그렇지 않다. */
export const withDecision = (seen: Seen, now: Seen, { script }: FirstReview): Seen => (script.approvalId ? { ...seen, [DECISION]: now[DECISION] } : seen);

const ACCEPTED: ContentState[] = ['RENDER_READY', 'RENDERING', 'REVIEW_REQUIRED'];
/** 끝까지 갈 수 있는 작업의 상태. 서버도 이때만 앞의 작업을 잇는다. */
export const MOVING: Job['status'][] = ['WAITING_DEPENDENCY', 'READY', 'RUNNING', 'RETRY_WAIT'];

/** 마지막 합성 작업의 ID. 없으면 null, 모르면 undefined 다. */
export function lastJobOf({ target, render }: Read) {
  const last = target ? target.review.currentProduction : render;
  return last && last.jobId;
}

/**
 * 지금 제작을 그대로 쓸 수 있는지. 1차 확인을 읽을 수 없으면 모르므로 null 이다. FINISHED 와 MOVING 이면 서버가 새로 만들지 않고 그 제작을
 * 돌려주고, 나머지는 다시 접수할 때 새 작업이 생긴다. STALE 은 접수한 뒤 내용이나 승인이 바뀐 것, RETURNED 는 승인은 그대로지만 콘텐츠가
 * 제작 준비로 돌아온 것, REVOICED 는 앞의 제작이 유효해도 확인할 앱 음성이 바뀐 것, STOPPED 는 합성이나 합성이 기다리는 장면의 작업이 멈춘 것이다. BLOCKED 면 서버가 앞의 제작을 보기 전에 문제를 보고 접수를 거절한다.
 * 새로 접수하는 것만 막는 문제면 끝나거나 멈출 때까지 BLOCKED 가 아니다.
 */
export function standingOf({ content: { state }, target }: Read) {
  const current = target?.review.currentProduction;
  if (!current) return null;
  if (!current.valid) return 'STALE';
  if (state === 'ASSETS_PENDING') return 'RETURNED';
  if (target.review.production.approvalId === null) return 'REVOICED';
  const standing = current.finished ? 'FINISHED' : MOVING.includes(current.jobStatus) && !isStuck(current) ? 'MOVING' : 'STOPPED';
  return target.review.problems.length > 0 && (standing === 'STOPPED' || !blocksOnlyNew(target.review)) ? 'BLOCKED' : standing;
}

/** 다시 접수할 것이 없으면 그 제작의 상태. */
export function acceptedOf(read: Read) {
  const standing = standingOf(read);
  return standing === 'FINISHED' || standing === 'MOVING' ? standing : null;
}
