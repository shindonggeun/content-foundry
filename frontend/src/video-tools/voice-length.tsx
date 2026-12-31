import { useId } from 'react';
import type { Scene } from '@/api/contents';
import { secondsToMs, useSecondsText } from '@/components/seconds-text';
import { input } from '@/components/styles';
import { seconds } from './manual-tools';

type Lengths = Record<string, number>;

export const voiceKey = (contentId: string) => 'scene-voice-length-' + contentId;

const validVoice = (ms: unknown): ms is number => Number.isInteger(ms) && Number(ms) > 0 && Number(ms) <= 600_000;

/** 형식이나 범위가 틀리면 0 이다. */
function readVoice(text: string) {
  const ms = secondsToMs(text);
  return validVoice(ms) ? ms : 0;
}

/** 서버에 음성 길이가 없어 사용자가 잰 값이다. 대본 버전이 바뀌면 다시 재야 하므로 쓰지 않는다. */
export function readVoiceLengths(text: string, revisionId: string): Lengths {
  try {
    const value = JSON.parse(text) as { revisionId?: unknown; lengths?: unknown } | null;
    if (value?.revisionId !== revisionId || !value.lengths || typeof value.lengths !== 'object') return {};
    return Object.fromEntries(Object.entries(value.lengths).filter((entry): entry is [string, number] => validVoice(entry[1])));
  } catch {
    return {};
  }
}

/** ms 가 0 이면 그 장면의 값을 지운다. 남은 값이 없으면 빈 글이다. */
export function changeVoiceLength(text: string, revisionId: string, sceneId: string, ms: number) {
  const lengths = readVoiceLengths(text, revisionId);
  if (ms) lengths[sceneId] = ms;
  else delete lengths[sceneId];
  return Object.keys(lengths).length ? JSON.stringify({ revisionId, lengths }) : '';
}

export function VoiceLengthInput({ value, onChange }: { value: number; onChange: (ms: number) => void }) {
  const [text, setText] = useSecondsText(value, readVoice);
  const help = useId();
  const invalid = text.trim() !== '' && !readVoice(text);
  return <div className="flex flex-col gap-1">
    <label className="flex flex-col gap-1">실제 음성 길이(초)
      <input className={input} type="text" inputMode="decimal" value={text} aria-invalid={invalid} aria-describedby={help}
        onChange={event => {
          const next = readVoice(event.target.value);
          setText(event.target.value);
          if (next !== value) onChange(next);
        }} />
    </label>
    <div id={help} className="text-sm">
      <p className="text-muted">음성 파일을 들어 보고 잰 길이를 넣으세요. 이 기기에만 보관됩니다.
        대본을 새로 저장하거나 로그아웃하면 다시 넣어야 합니다.</p>
      {invalid && <p className="text-danger">0초보다 길고 600초 이하인 길이를 입력하세요. 소수는 셋째 자리까지 쓸 수 있습니다.</p>}
    </div>
  </div>;
}

/** 입력한 장면끼리만 계획과 견준다. */
export function voiceTotals(scenes: Scene[], lengths: Lengths) {
  const measured = scenes.filter(scene => lengths[scene.sceneId]);
  return {
    count: measured.length,
    voiceMs: measured.reduce((sum, scene) => sum + lengths[scene.sceneId], 0),
    plannedMs: measured.reduce((sum, scene) => sum + scene.durationMs, 0),
  };
}

export function VoiceSummary({ count, voiceMs, plannedMs, all }: ReturnType<typeof voiceTotals> & { all: number }) {
  if (!count) return null;
  const plan = `${count === all ? '전체 계획' : '입력한 장면의 계획'} ${seconds(plannedMs)}`;
  return <p className="basis-full text-sm text-muted">
    실제 음성 {count}/{all}개 입력 · 합계 {seconds(voiceMs)}
    <span className="block">{voiceMs === plannedMs ? `${plan}와 같습니다.`
      : `${plan}보다 ${seconds(Math.abs(voiceMs - plannedMs))} ${voiceMs > plannedMs ? '깁니다' : '짧습니다'}.`}</span>
  </p>;
}
