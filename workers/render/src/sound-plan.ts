import {createHash} from 'node:crypto';
import {parseTimeline} from './parse-timeline.ts';
import type {CaptionTimeline} from './timeline.ts';

interface PlannedSound {
  readonly assetId: string;
  readonly startMs: number;
  readonly durationMs: number;
  readonly gainDb: number;
}

/** 백엔드가 저장한 SoundPlan 중 렌더에 쓰는 필드. 빈 계획에도 ID가 있다. */
export interface RenderSoundPlan {
  readonly id: string;
  readonly music: PlannedSound | null;
  readonly effects: readonly PlannedSound[];
}

/** 파일은 요청자가 같은 채널에서 읽어 assets에 한 번씩 등록한다. */
function applyPlan(base: CaptionTimeline, plan: RenderSoundPlan): CaptionTimeline {
  if (typeof plan.id !== 'string' || !/^[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}$/.test(plan.id)) {
    throw new Error('Invalid sound plan ID');
  }
  if (!base.tracks.scenes || 'music' in base.tracks || 'soundEffects' in base.tracks) {
    throw new Error('A sound plan needs scenes without preselected music or effects');
  }
  const {music, effects} = plan;
  if (!Array.isArray(effects)) throw new Error('Invalid planned effects');
  if (music !== null && music.startMs !== 0) throw new Error('Planned music must start at zero');
  for (const sound of music ? [music, ...effects] : effects) {
    const asset = base.assets?.find(({id}) => id === sound.assetId);
    if (asset?.kind !== 'AUDIO' || asset.durationMs !== sound.durationMs) {
      throw new Error('Planned sound does not match the audio asset or duration');
    }
  }
  return {
    ...base,
    tracks: {
      ...base.tracks,
      ...(music && {music: {assetId: music.assetId, gainDb: music.gainDb}}),
      ...(effects.length && {
        soundEffects: effects.map(({assetId, startMs, gainDb}) => ({assetId, startMs, gainDb})),
      }),
    },
  };
}

/** 해시와 검사는 같은 입력에 적용한다. 기존 요청은 원래 JSON 바이트를 유지한다. */
export function resolveTimeline(json: string, plan?: RenderSoundPlan) {
  const raw = JSON.parse(json);
  const timeline = parseTimeline(plan === undefined ? raw : applyPlan(raw, plan));
  const timelineSha256 = createHash('sha256').update(plan ? JSON.stringify(timeline) : json).digest('hex');
  return {timeline, timelineSha256, ...(plan && {soundPlanId: plan.id})};
}
