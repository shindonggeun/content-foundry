import { seconds } from './manual-tools';

/** 완성 영상 한 편의 상한. contracts/timeline.schema.json 의 target.durationMs 최대값과 같다. */
export const MAX_RENDER_MS = 60_000;

/** 정보 안내다. 저장이나 다른 동작을 막지 않는다. planned 는 원문과 편집본처럼 함께 보이는 합계를 구분한다. */
export function RenderLimitNotice({ plannedMs, voiceMs = 0, planned = '전체 계획이' }: { plannedMs: number; voiceMs?: number; planned?: string }) {
  if (plannedMs <= MAX_RENDER_MS && voiceMs <= MAX_RENDER_MS) return null;
  return <p className="basis-full">
    지금은 완성 영상 한 편을 {seconds(MAX_RENDER_MS)}까지 만들 수 있습니다.
    {plannedMs > MAX_RENDER_MS && ` ${planned} ${seconds(plannedMs - MAX_RENDER_MS)} 넘습니다.`}
    {voiceMs > MAX_RENDER_MS && ` 실제 음성 합계가 ${seconds(voiceMs - MAX_RENDER_MS)} 넘습니다.`}
    {' '}대본에서 장면을 줄이거나 나눠 다른 영상으로 만드세요.
  </p>;
}
