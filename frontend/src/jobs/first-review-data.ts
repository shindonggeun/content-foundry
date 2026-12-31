import type { ApiError } from '@/api/client';
import { getRevision, type ContentState, type Revision } from '@/api/contents';
import { getContent, type Content } from '@/api/conversations';
import { getFirstReview, type FirstReview } from '@/api/first-review';
import { latestRender, type Job } from '@/api/jobs';
import { UUID } from '@/components/asset-view';
import { settle } from '@/components/confirm-step';

export type Target = { review: FirstReview; revision: Revision };
export type Read = {
  content: Content;
  /** 서버가 확인할 대상을 주지 않은 이유(409). */
  refusal: ApiError | null;
  /** refusal 도 없이 null 이면 응답의 모양이 다르거나 대본이 맞지 않아 승인할 수 있는지 모른다. */
  target: Target | null;
  /** 가장 최근 합성 작업. 없으면 null, 읽지 못했으면 undefined 다. */
  render: Job | null | undefined;
};

const HASH = /^[0-9a-f]{64}$/;
const nullOr = (type: string, value: unknown) => value === null || typeof value === type;

/** 배포하는 동안 앞의 버전이 답하면 필드가 없다. 모르는 것을 문제가 없는 것으로 보지 않는다. */
function readable({ topic, evidence, script, production, productionSettingsVersion, voiceSource, captionPresetId, scenes, problems }: FirstReview) {
  return [topic, evidence, script, production].every((target) => target && UUID.test(target.subjectId) &&
      Number.isInteger(target.subjectVersion) && HASH.test(target.subjectHash) && nullOr('string', target.approvalId)) &&
    evidence.approvalId !== null && Number.isInteger(productionSettingsVersion) && !!voiceSource && !!captionPresetId &&
    Array.isArray(scenes) && scenes.every((scene) => scene && Number.isInteger(scene.sceneNo) &&
      (scene.assetId === null || UUID.test(scene.assetId)) && typeof scene.voiceChecked === 'boolean' &&
      nullOr('string', scene.tool) && nullOr('boolean', scene.visibleWatermark)) &&
    Array.isArray(problems) && problems.every((problem) => problem && nullOr('number', problem.sceneNo) && typeof problem.reason === 'string');
}

/** 보이는 대본이 승인할 그 대본인지. */
const matches = ({ currentRevision }: Content, { script, scenes }: FirstReview, revision: Revision) =>
  currentRevision?.revisionId === script.subjectId && revision.revisionId === script.subjectId &&
  revision.scriptSubjectHash === script.subjectHash && revision.scenes.length === scenes.length &&
  revision.scenes.every(({ sceneId }, index) => sceneId === scenes[index]!.sceneId);

async function readOnce(contentId: string, signal: AbortSignal): Promise<Read> {
  const [content, { value, error }] = await Promise.all([getContent(contentId, signal), settle(getFirstReview(contentId, signal))]);
  if (error && error.status !== 409) throw error;
  const review = value && readable(value) ? value : null;
  const [revision, render] = await Promise.all([
    review && getRevision(contentId, review.script.subjectVersion, signal),
    latestRender(content.channelId, contentId, signal).catch(() => undefined),
  ]);
  return { content, refusal: error, target: review && revision && matches(content, review, revision) ? { review, revision } : null, render };
}

/** 한 번에 읽는 조회가 없어 그 사이 대본이 바뀌면 서로 맞지 않는다. 그때는 한 번 더 읽는다. */
export async function readFirstReview(contentId: string, signal: AbortSignal) {
  const read = await readOnce(contentId, signal);
  return read.target || read.refusal ? read : readOnce(contentId, signal);
}

/** 사람이 본 것. 이름마다 견줘 달라진 것을 그 이름으로 알린다. */
export type Seen = Record<string, unknown>;
const STATE = '콘텐츠의 상태';
const APPROVED = '이미 승인된 대상';
const SIZES = '연결한 영상의 크기나 길이';
export const TOPIC = '주제';
export const EVIDENCE = '근거 회차';
export const SCRIPT = '대본';
export const SETTINGS = '제작 설정';
const ofScene = (sceneNo: number) => `장면 ${sceneNo}의 `;
export const clipOf = (sceneNo: number) => `${ofScene(sceneNo)}영상`;
export const sceneChanged = (changes: string[], sceneNo: number) => changes.some((name) => name.startsWith(ofScene(sceneNo)));

export function seenOf({ state, archivedAt, topic: { title } }: Content, { review }: Target): Seen {
  const { topic, evidence, script, production, productionSettingsVersion, voiceSource, captionPresetId, scenes, problems } = review;
  return {
    // 합성을 시작한 것은 사람이 다시 볼 변경이 아니다
    [STATE]: [state === 'RENDERING' ? 'RENDER_READY' : state, !!archivedAt],
    [TOPIC]: [title, topic.subjectHash],
    [EVIDENCE]: [evidence.subjectVersion, evidence.subjectHash],
    [SCRIPT]: [script.subjectId, script.subjectVersion, script.subjectHash],
    [SETTINGS]: [productionSettingsVersion, voiceSource, captionPresetId],
    ...Object.fromEntries(scenes.flatMap(({ sceneNo, assetId, tool, visibleWatermark, voiceChecked }) => [
      [clipOf(sceneNo), assetId],
      [`${ofScene(sceneNo)}도구, 워터마크나 목소리 확인`, [tool, visibleWatermark, voiceChecked]],
    ])),
    [SIZES]: production.subjectHash,
    [APPROVED]: [topic, evidence, script, production].map(({ approvalId }) => approvalId !== null),
    '승인할 수 없는 이유': problems,
  };
}

export function changesOf(seen: Seen, now: Seen) {
  const names = Object.keys({ ...seen, ...now }).filter((name) => JSON.stringify(seen[name]) !== JSON.stringify(now[name]));
  // 제작의 해시는 대본, 설정, 영상이 바뀌어도 달라진다. 크기와 길이는 응답에 없어 다른 까닭이 없을 때만 안다
  return names.filter((name) => name !== SIZES || !names.some((other) => other === SCRIPT || other === SETTINGS || other.startsWith('장면 ')));
}

/** 접수하면 콘텐츠의 상태와 승인된 대상도 바뀐다. 이것은 다시 확인받을 변경이 아니다. */
export const withAccepted = (seen: Seen, now: Seen): Seen => ({ ...seen, [STATE]: now[STATE], [APPROVED]: now[APPROVED] });

const RENDER_STATES: ContentState[] = ['RENDER_READY', 'RENDERING'];
const MOVING: Job['status'][] = ['WAITING_DEPENDENCY', 'READY', 'RUNNING', 'RETRY_WAIT'];

/** 지금 내용으로 이미 접수됐는지. 승인이 하나라도 빠졌으면 앞의 제작은 지금 내용의 것이 아니다. */
export function acceptedOf({ content: { state }, target, render }: Read): 'FINISHED' | 'MOVING' | null {
  if (!target) return null;
  const { topic, evidence, script, production } = target.review;
  if ([topic, evidence, script, production].some(({ approvalId }) => approvalId === null)) return null;
  if (state === 'REVIEW_REQUIRED') return 'FINISHED';
  if (!RENDER_STATES.includes(state) || render?.revisionId !== script.subjectId) return null;
  // 콘텐츠를 읽은 뒤 작업을 읽는 사이에 완성됐다
  return render.status === 'SUCCEEDED' ? 'FINISHED' : MOVING.includes(render.status) ? 'MOVING' : null;
}
