import {extname, join, resolve} from 'node:path';
import {LOUDNESS_FILTER, parseAudioLog} from './render-checks.ts';
import {demuxers} from './render-inputs.ts';
import {callFf} from './render-tools.ts';
import {inputPath, type CaptionTimeline, type TimelineAsset} from './timeline.ts';

/** 음성은 같은 때 나오는 음악보다 이만큼은 커야 한다. */
export const MIN_VOICE_OVER_MUSIC_LU = 12;
/** loudnorm 은 이보다 짧은 소리의 음량을 재지 못한다. */
export const MIN_MEASURABLE_MS = 400;
/** 타임라인이 받는 가장 작은 gainDb. */
const MIN_GAIN_DB = -40;

/** 파일 전체나 고른 구간을 영상에 섞이는 크기로 잰다. 무음이면 -Infinity 다. */
export async function measureLoudness(path: string, format: string, range?: {startMs: number; endMs: number}) {
  const filters = [
    ...(range ? [`atrim=start=${range.startMs / 1_000}:end=${range.endMs / 1_000}`] : []),
    // Remotion 이 섞기 전에 하는 변환과 같다. 빼면 5.1 채널 파일이 실제보다 5 LU 가까이 크게 재진다.
    'aformat=sample_fmts=s16:channel_layouts=stereo',
    // MP3 는 적힌 길이보다 짧게 풀려 400ms 에 조금 못 미칠 수 있다.
    `apad=whole_dur=${MIN_MEASURABLE_MS}ms`,
    LOUDNESS_FILTER,
  ];
  const {stderr} = await callFf('ffmpeg', [
    '-hide_banner', '-nostats', '-f', format, '-i', resolve(path), '-vn', '-af', filters.join(','), '-f', 'null', '-',
  ]);
  const {loudnessLufs, truePeakDbtp} = parseAudioLog(stderr);
  return {loudnessLufs, truePeakDbtp};
}

export interface VoiceLevel {
  readonly label: string;
  readonly voiceLufs: number;
  /** 음성이 나오는 동안의 음악. gainDb 를 더한 값이다. */
  readonly musicLufs: number;
}

const round = (value: number) => Math.round(value * 100) / 100;

/** 음성이 음악보다 얼마나 큰지 답한다. 음악이 무음이면 Infinity 다. */
export function voiceOverMusic({voiceLufs, musicLufs}: VoiceLevel): number {
  return musicLufs === -Infinity ? Infinity : round(voiceLufs - musicLufs);
}

/** 음악에 묻히는 음성을 모두 돌려준다. 비어 있으면 통과다. */
export function findBuriedVoices(levels: readonly VoiceLevel[], gainDb: number): string[] {
  return levels.flatMap((level) => {
    const marginLu = voiceOverMusic(level);
    // 측정하지 못한 값(NaN)은 통과하지 않는다.
    if (marginLu >= MIN_VOICE_OVER_MUSIC_LU) return [];
    const {label, voiceLufs, musicLufs} = level;
    if (voiceLufs === -Infinity) return [`${label} has a silent voice`];
    if (Number.isNaN(marginLu)) return [`${label} has a voice or music whose loudness could not be measured`];
    const maxGainDb = Math.floor(round(gainDb + marginLu - MIN_VOICE_OVER_MUSIC_LU) * 10) / 10;
    const fix = maxGainDb < MIN_GAIN_DB
      ? `Music gainDb cannot go below ${MIN_GAIN_DB}, so use a louder voice or quieter music`
      : `Music gainDb must be ${maxGainDb} or less`;
    return [
      `${label} has a voice at ${round(voiceLufs)} LUFS over music at ${round(musicLufs)} LUFS, ` +
      `which is ${marginLu} LU, but it needs ${MIN_VOICE_OVER_MUSIC_LU} LU. ${fix}`,
    ];
  });
}

/** 음악에 묻히는 음성이 있으면 던지고, 없으면 가장 작은 차이(LU)를 돌려준다. 음악이나 음성이 없으면 null 이다. */
export async function assertVoicesAboveMusic(
  {assets, tracks: {music, captions}}: CaptionTimeline, publicDir: string,
): Promise<number | null> {
  if (!music || !captions.some((cue) => cue.voiceAssetId)) return null;
  const assetOf = (assetId: string) => assets!.find(({id}) => id === assetId)!;
  // 헤더에 적힌 길이보다 긴 파일이 있어도 영상에 쓰는 만큼만 푼다.
  const measure = (asset: TimelineAsset, startMs: number, durationMs: number) =>
    measureLoudness(join(publicDir, inputPath(asset)), demuxers[extname(asset.file)], {startMs, endMs: startMs + durationMs});

  const levels: VoiceLevel[] = [];
  for (const [index, {startMs, voiceAssetId}] of captions.entries()) {
    const voice = voiceAssetId ? assetOf(voiceAssetId) : undefined;
    if (!voice || voice.durationMs! < MIN_MEASURABLE_MS) continue;
    const [spoken, played] = await Promise.all([
      measure(voice, 0, voice.durationMs!), measure(assetOf(music.assetId), startMs, voice.durationMs!),
    ]);
    levels.push({
      label: `Caption ${index + 1} at ${startMs}ms`,
      voiceLufs: spoken.loudnessLufs, musicLufs: played.loudnessLufs + music.gainDb,
    });
  }
  if (!levels.length) {
    throw new Error(`Music plays under voices that are all shorter than ${MIN_MEASURABLE_MS}ms, too short to compare`);
  }
  const buried = findBuriedVoices(levels, music.gainDb);
  if (buried.length) throw new Error(`Music is too loud for the voices:\n- ${buried.join('\n- ')}`);
  return Math.min(...levels.map(voiceOverMusic));
}
