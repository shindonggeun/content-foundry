import { getContent, type Content } from '@/api/conversations';
import { getFinalReview, type FinalReview, type FinalVideoApproval } from '@/api/final-review';
import { settle } from '@/components/confirm-step';

export type Decision = FinalVideoApproval['decision'];
export const NAMES: Record<Decision, string> = { APPROVE: '승인', REJECT: '반려' };

export type Read = {
  content: Content;
  /** 2차 확인이 없는 이전 서버면 null 이다. */
  review: FinalReview | null;
};

export async function readFinalReview(contentId: string, signal: AbortSignal): Promise<Read> {
  const [content, { value, error }] = await Promise.all([getContent(contentId, signal), settle(getFinalReview(contentId, signal))]);
  // 콘텐츠는 읽히는데 이 경로만 없으면 이전 서버다
  if (error && error.status !== 404) throw error;
  // 결정을 받지 않던 서버는 조회만 있고 마지막 결정을 주지 않는다
  return { content, review: value?.lastDecision === undefined ? null : value };
}

/** 지금 결정이 승인이고 묶은 값이 그대로다. 콘텐츠가 승인한 뒤의 상태인지는 따로 본다. */
export const stillApproved = ({ video, lastDecision, problems }: FinalReview) =>
  lastDecision?.decision === 'APPROVE' && lastDecision.subjectHash === video?.subjectHash && problems.length === 0;

/** 사람이 본 것. 이름마다 견줘 달라진 것을 그 이름으로 알린다. */
export type Seen = Record<string, unknown>;
const VIDEO = '완성본';
/** 완성본은 그대로인데 해시를 바꾸는 것. 기한이 지났거나 공개할 수 없게 된 것은 승인할 수 없는 이유로 온다. */
export const RIGHTS = '완성본에 넣은 음악이나 효과음의 권리 기록';
const PROBLEMS = '승인할 수 없는 이유';

export const seenOf = ({ content, review }: Read): Seen | null => review && {
  '콘텐츠의 상태': review.state,
  '보관 여부': !!content.archivedAt,
  [VIDEO]: review.video && [review.video.renderId, review.video.productionNo, review.video.assetId],
  [RIGHTS]: review.video && review.video.subjectHash,
  '마지막 결정': review.lastDecision && review.lastDecision.approvalId,
  [PROBLEMS]: review.problems,
};

export function changesOf(seen: Seen, now: Seen) {
  const names = Object.keys(now).filter((name) => JSON.stringify(seen[name]) !== JSON.stringify(now[name]));
  // 해시는 완성본도 묶는다. 완성본이 같을 때만 권리가 바뀐 것이다
  return names.filter((name) => name !== RIGHTS || !names.includes(VIDEO));
}

/** 확인 단계가 묶이는 값. 반려는 승인할 수 없는 이유와 관계없이 받는다. */
export const targetOf = (read: Read, decision: Decision) =>
  JSON.stringify({ ...seenOf(read), ...(decision === 'REJECT' && { [PROBLEMS]: null }) });

/** 마지막으로 보낸 결정. read 는 보낼 때 알던 것이라, 화면의 것이 이와 다르면 그 뒤에 다시 읽었다는 뜻이다. */
export type Sent = {
  /** 본문과 완성본. 같으면 같은 요청이다. */
  id: string;
  decision: Decision;
  renderId: string;
  productionNo: number;
  /** 보내기 전의 마지막 결정. */
  before: string | null;
  read: Read;
  /** null 이면 응답을 잃어 저장됐는지 모른다. */
  approvalId: string | null;
  /** 이 결정이 저장된 것을 조회에서 봤다. */
  settled: boolean;
};

/** 보낸 뒤 그 완성본에 새로 저장된 결정. 누가 했는지는 조회에 없다. */
export function decidedAfter({ renderId, before }: Sent, { review }: Read) {
  const last = review?.video?.renderId === renderId ? review.lastDecision : null;
  return last && last.approvalId !== before ? last : null;
}

/** 앞에서 보낸 결정이 어떻게 됐는지. 말할 것이 없으면 null 이다. */
export function resultOf(sent: Sent | null, read: Read, failed: boolean) {
  if (!sent) return null;
  const { decision, productionNo, approvalId, renderId } = sent;
  const reread = read !== sent.read;
  const found = decidedAfter(sent, read);
  if (approvalId !== null) {
    // 저장됐다는 답을 받았으니 그사이 완성본이나 서버가 바뀌어 조회에 보이지 않아도 저장된 것이다
    const done = `제작 ${productionNo}번의 완성본을 ${NAMES[decision]}했습니다.`;
    if (!reread) return `${done} ${failed ? '지금 상태는 읽지 못했습니다.' : '지금 상태를 다시 읽고 있습니다.'}`;
    return found && found.approvalId !== approvalId ? `${done} 그 뒤에 다른 결정(${NAMES[found.decision]})이 저장돼, 지금은 그 결정이 마지막입니다.` : done;
  }
  if (!reread) {
    return failed ? '응답을 받지 못했고 지금 상태도 읽지 못해, 보낸 결정이 저장됐는지 알 수 없습니다.'
      : '응답을 받지 못했습니다. 보낸 결정이 저장됐는지 다시 읽고 있습니다.';
  }
  if (found) {
    return `응답을 받지 못했지만 다시 읽어 보니 새로 저장된 결정(${NAMES[found.decision]})이 있습니다. 보낸 결정인지, 다른 사람이 한 것인지는 알 수 없습니다.`;
  }
  return read.review?.video?.renderId === renderId ? '응답을 받지 못했습니다. 다시 읽어 보니 새로 저장된 결정은 아직 없습니다.'
    : '응답을 받지 못했습니다. 다시 읽어 보니 그 완성본이 더는 보이지 않아, 보낸 결정이 저장됐는지는 알 수 없습니다.';
}
