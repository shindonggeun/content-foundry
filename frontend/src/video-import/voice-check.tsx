import { useId } from 'react';
import type { VideoInput, VideoStatus } from '@/api/scene-video-links';
import { input } from '@/components/styles';

/** 소리 없이 확인만 고르는 조합이 생기지 않게 두 값을 하나로 고른다. */
export type Voice = 'checked' | 'sound' | 'none';
type VoiceFields = Pick<VideoInput, 'hasAudio' | 'voiceChecked'>;

const NAMES: Record<Voice, string> = {
  checked: '듣고 확인함 · 내레이션과 같음',
  sound: '소리 있음 · 아직 확인 안 함',
  none: '소리 없음',
};

export const usesClipVoice = (status?: Pick<VideoStatus, 'voiceSource'>) => status?.voiceSource === 'SCENE_VIDEO';

export const voiceFields = (voice: Voice): Required<VoiceFields> =>
  ({ hasAudio: voice !== 'none', voiceChecked: voice === 'checked' });

/** 보내지 않은 값은 비교하지 않는다. */
export const sameVoice = (saved: VoiceFields, sent: VoiceFields) =>
  (sent.hasAudio === undefined || saved.hasAudio === sent.hasAudio) &&
  (sent.voiceChecked === undefined || saved.voiceChecked === sent.voiceChecked);

/** 서버는 적은 적이 없는 영상도 소리 없음으로 준다. */
export const savedVoice = ({ hasAudio, voiceChecked }: VoiceFields) =>
  voiceChecked ? '목소리 확인함' : hasAudio ? '목소리 확인 전' : '소리 없음 또는 확인 전';

type Props = { narration: string; value: Voice | ''; label?: string; onChange: (voice: Voice | '') => void };

export function VoiceField({ narration, value, label, onChange }: Props) {
  const hint = useId();
  return <div className="grid min-w-0 gap-2">
    <p>장면에 쓸 영상을 소리를 켜고 끝까지 재생해 내레이션과 같은지 들어 보세요. 듣고 확인한 목소리만 완성 영상에 들어갑니다.</p>
    <p className="min-w-0 whitespace-pre-wrap wrap-anywhere"><span className="font-semibold">읽을 내레이션</span> · {narration}</p>
    <label className="grid min-w-0 gap-1">영상의 목소리
      <select className={input} aria-label={label} aria-describedby={hint} value={value}
        onChange={event => onChange(event.target.value as Voice | '')}>
        <option value="">확인 결과 선택</option>
        {Object.entries(NAMES).map(([key, name]) => <option key={key} value={key}>{name}</option>)}
      </select>
    </label>
    <p id={hint} role="status" className="text-sm text-muted empty:hidden">
      {value === 'sound' && '확인할 때까지 완성 영상에 이 목소리를 넣지 않습니다. 나중에 장면 영상 만들기 화면에서 확인할 수 있습니다. 내레이션과 다르면 영상을 다시 만드세요.'}
      {value === 'none' && '이 장면은 완성 영상에서 목소리가 나오지 않습니다. 내레이션을 읽는 영상으로 다시 만드세요.'}
    </p>
  </div>;
}
