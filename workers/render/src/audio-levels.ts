import {availableParallelism} from 'node:os';
import {extname, join, resolve} from 'node:path';
import {isEnvironmentFailure, ProblemsError, unusableFile, type Problem} from './problems.ts';
import {LOUDNESS_FILTER, parseAudioLog, SILENCE_NOISE_DB, TRUE_PEAK_FILTER} from './render-checks.ts';
import {demuxers, streamRules} from './render-inputs.ts';
import {callFf, probeFile} from './render-tools.ts';
import {frameAt, inputPath, sceneNoAt, type CaptionTimeline, type Scene, type TimelineAsset} from './timeline.ts';

/** 음성은 같은 때 나오는 음악보다 이만큼은 커야 한다. */
export const MIN_VOICE_OVER_MUSIC_LU = 12;
/** loudnorm 은 이보다 짧은 소리의 음량을 재지 못한다. */
export const MIN_MEASURABLE_MS = 400;
/** 타임라인이 받는 가장 작은 gainDb. */
const MIN_GAIN_DB = -40;
/** 장면이 끝난 뒤 남은 소리의 피크가 목소리의 음량보다 이만큼 작으면 배경음으로 본다. 말소리의 피크는 음량보다 10dB 넘게 크다. */
const TAIL_BELOW_VOICE_DB = 6;
/** 장면이 끝난 뒤 이만큼 남은 소리는 잘려도 모른다. 장면 끝을 프레임에 맞추면 한 프레임까지 어긋난다. */
const MAX_CUT_MS = 34;

interface Range {
  readonly startMs: number;
  /** 없으면 파일 끝까지다. */
  readonly endMs?: number;
}

/** 파일 전체나 고른 구간의 통합 음량을 영상에 섞이는 크기로 잰다. 무음이면 -Infinity 다. */
export async function measureLoudness(path: string, format: string, range?: Range): Promise<number> {
  return (await measure(path, format, LOUDNESS_FILTER, range)).loudnessLufs;
}

/** 파일 전체의 통합 음량과 트루 피크. */
export async function measureLevels(path: string, format: string) {
  const {loudnessLufs, truePeakDbtp} = await measure(path, format, TRUE_PEAK_FILTER);
  return {loudnessLufs, truePeakDbtp};
}

async function measure(path: string, format: string, filter: string, range?: Range) {
  const filters = [
    ...(range ? [`atrim=start=${range.startMs / 1_000}${range.endMs === undefined ? '' : `:end=${range.endMs / 1_000}`}`] : []),
    // Remotion 이 섞기 전에 하는 변환과 같다. 빼면 5.1 채널 파일이 실제보다 5 LU 가까이 크게 재진다.
    'aformat=sample_fmts=s16:channel_layouts=stereo',
    // MP3 는 적힌 길이보다 짧게 풀려 400ms 에 조금 못 미칠 수 있다.
    `apad=whole_dur=${MIN_MEASURABLE_MS}ms`,
    filter,
  ];
  const {stderr} = await callFf('ffmpeg', [
    '-hide_banner', '-nostats', '-f', format, '-i', resolve(path), '-vn', '-af', filters.join(','), '-f', 'null', '-',
  ]);
  return parseAudioLog(stderr);
}

/** ffprobe 는 헤더만 본다. 소리가 깨진 파일은 풀 때 드러난다. */
const decoding = <T>(measured: Promise<T>, sceneNo?: number): Promise<T> =>
  measured.catch((cause) => { throw unusableFile(cause, sceneNo); });

export interface VoiceLevel {
  readonly label: string;
  readonly sceneNo?: number;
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
export function findBuriedVoices(levels: readonly VoiceLevel[], gainDb: number): Problem[] {
  return levels.flatMap((level): Problem[] => {
    const marginLu = voiceOverMusic(level);
    // 측정하지 못한 값(NaN)은 통과하지 않는다.
    if (marginLu >= MIN_VOICE_OVER_MUSIC_LU) return [];
    const {label, sceneNo, voiceLufs, musicLufs} = level;
    if (voiceLufs === -Infinity) return [{code: 'SCENE_VOICE_MISSING', sceneNo, message: `${label} has a silent voice`}];
    if (Number.isNaN(marginLu)) {
      return [{code: 'VOICE_UNDER_MUSIC', sceneNo, message: `${label} has a voice or music whose loudness could not be measured`}];
    }
    const maxGainDb = Math.floor(round(gainDb + marginLu - MIN_VOICE_OVER_MUSIC_LU) * 10) / 10;
    const fix = maxGainDb < MIN_GAIN_DB
      ? `Music gainDb cannot go below ${MIN_GAIN_DB}, so use a louder voice or quieter music`
      : `Music gainDb must be ${maxGainDb} or less`;
    return [{
      code: 'VOICE_UNDER_MUSIC', sceneNo, shortLu: Math.ceil(round(MIN_VOICE_OVER_MUSIC_LU - marginLu) * 10) / 10,
      message: `${label} has a voice at ${round(voiceLufs)} LUFS over music at ${round(musicLufs)} LUFS, ` +
        `which is ${marginLu} LU, but it needs ${MIN_VOICE_OVER_MUSIC_LU} LU. ${fix}`,
    }];
  });
}

const listed = (title: string, problems: readonly Problem[]) =>
  new ProblemsError(`${title}\n- ${problems.map(({message}) => message).join('\n- ')}`, problems);

/** 장면 영상의 소리에서 실제로 재생하는 길이. 화면과 같은 프레임에서 끝난다. */
const playedMs = ({startMs, endMs}: Scene, fps: number) => (frameAt(endMs, fps) - frameAt(startMs, fps)) * 1_000 / fps;

/**
 * 장면 영상의 목소리를 쓰는 장면마다 소리가 있는지와 장면 끝에서 잘리지 않는지 재고, 문제를 모두 모아 던진다.
 * 말과 배경음을 구별하지는 못한다. 내레이션과 같은 말인지는 사람이 듣고 확인한다.
 */
export async function assertSceneVoices(
  {target: {fps}, assets, tracks: {scenes = []}}: CaptionTimeline, publicDir: string,
): Promise<void> {
  const problems: Problem[] = [];
  for (const [index, scene] of scenes.entries()) {
    if (!scene.sourceAudio) continue;
    const sceneNo = index + 1;
    const label = `Scene ${sceneNo} at ${scene.startMs}ms`;
    const asset = assets!.find(({id}) => id === scene.assetId)!;
    const path = join(publicDir, inputPath(asset));
    const format = demuxers[extname(asset.file)];
    const audio = (await probeFile(path, format)).streams.filter(({codec_type}) => codec_type === 'audio');
    if (audio.length !== 1 || !streamRules.AUDIO.codec.test(audio[0].codec_name ?? '')) {
      const found = audio.map(({codec_name}) => codec_name ?? 'unknown').join(', ') || 'none';
      problems.push({
        code: 'SCENE_VOICE_MISSING', sceneNo, message: `${label} needs one supported audio stream in "${asset.id}", found ${found}`,
      });
      continue;
    }
    const played = playedMs(scene, fps);
    const voiceLufs = await decoding(measureLoudness(path, format, {startMs: 0, endMs: played}), sceneNo);
    // 재지 못한 값(NaN)은 통과하지 않는다. 아래도 같다.
    if (!(voiceLufs + scene.sourceAudio.gainDb > SILENCE_NOISE_DB)) {
      problems.push({
        code: 'SCENE_VOICE_MISSING', sceneNo, message: `${label} plays no audible sound from "${asset.id}" before the scene ends`,
      });
      continue;
    }
    // 소리는 화면보다 늦게 시작하거나 길 수 있다. 헤더의 길이로 계산하지 않고 파일 끝까지 풀어 본다. 남은 소리가 없으면 무음이다.
    const {truePeakDbtp} = await decoding(measure(path, format, TRUE_PEAK_FILTER, {startMs: played + MAX_CUT_MS}), sceneNo);
    if (!(truePeakDbtp < voiceLufs - TAIL_BELOW_VOICE_DB)) {
      problems.push({
        code: 'SCENE_VOICE_CUT', sceneNo, message: `${label} ends after ${Math.round(played)}ms, but the sound in "${asset.id}" goes on ` +
        `(peak ${truePeakDbtp} dBTP after a voice at ${voiceLufs} LUFS). Make the scene longer or use a clip that ends in time`,
      });
    }
  }
  if (problems.length) throw listed('The voices in the scene videos cannot be used:', problems);
}

interface SpokenVoice {
  readonly label: string;
  readonly sceneNo?: number;
  readonly startMs: number;
  readonly asset: TimelineAsset;
  readonly durationMs: number;
  readonly gainDb: number;
}

const assetIn = ({assets}: CaptionTimeline, assetId: string) => assets!.find(({id}) => id === assetId)!;

/** 음량을 잴 수 있을 만큼 긴 목소리. 앱이 만든 음성과 장면 영상의 목소리 모두다. */
function measurableVoices(timeline: CaptionTimeline): SpokenVoice[] {
  const {target: {fps}, tracks: {captions, scenes = []}} = timeline;
  const captionVoices = captions.flatMap(({startMs, voiceAssetId}, index): SpokenVoice[] => {
    if (!voiceAssetId) return [];
    const asset = assetIn(timeline, voiceAssetId);
    return [{
      label: `Caption ${index + 1} at ${startMs}ms`, sceneNo: sceneNoAt(scenes, startMs), startMs, asset,
      durationMs: asset.durationMs!, gainDb: 0,
    }];
  });
  const sceneVoices = scenes.flatMap((scene, index): SpokenVoice[] => scene.sourceAudio ? [{
    label: `Scene ${index + 1} at ${scene.startMs}ms`, sceneNo: index + 1, startMs: scene.startMs,
    asset: assetIn(timeline, scene.assetId), durationMs: playedMs(scene, fps), gainDb: scene.sourceAudio.gainDb,
  }] : []);
  return [...captionVoices, ...sceneVoices].filter(({durationMs}) => durationMs >= MIN_MEASURABLE_MS);
}

/** 헤더에 적힌 길이보다 긴 파일이 있어도 영상에 쓰는 만큼만 푼다. */
const measurePart = (publicDir: string, asset: TimelineAsset, startMs: number, durationMs: number) =>
  measureLoudness(join(publicDir, inputPath(asset)), demuxers[extname(asset.file)], {startMs, endMs: startMs + durationMs});

/** 자막이 많아도 FFmpeg 가 한꺼번에 뜨지 않게 코어 수만큼씩 부른다. */
async function inBatches<T, R>(items: readonly T[], work: (item: T) => Promise<R>): Promise<R[]> {
  const results: R[] = [];
  const batch = availableParallelism();
  for (let first = 0; first < items.length; first += batch) {
    results.push(...await Promise.all(items.slice(first, first + batch).map(work)));
  }
  return results;
}

/**
 * 가장 작은 목소리의 통합 음량을 내림한 LUFS. 잴 목소리가 없거나 들리지 않거나 풀 수 없는 목소리가 있으면 null 이다.
 * 장면 영상의 목소리를 거절할지는 렌더의 검사가 이유와 함께 정한다. 앱이 만든 음성은 음악이 없으면 소리가 나는지 따로 보지 않는다.
 */
export async function quietestVoiceLufs(timeline: CaptionTimeline, publicDir: string): Promise<number | null> {
  const levels = await inBatches(measurableVoices(timeline), ({asset, durationMs, gainDb}) =>
    measurePart(publicDir, asset, 0, durationMs).then((lufs) => lufs + gainDb, (error) => {
      if (isEnvironmentFailure(error)) throw error;
      return NaN;
    }));
  // 재지 못한 값(NaN)이 섞이면 NaN 이고, 비면 Infinity 다.
  const quietest = Math.min(...levels);
  return quietest > SILENCE_NOISE_DB && quietest < Infinity ? Math.min(0, Math.floor(quietest)) : null;
}

/** 음악에 묻히는 음성이 있으면 던지고, 없으면 가장 작은 차이(LU)를 돌려준다. 음악이나 음성이 없으면 null 이다. */
export async function assertVoicesAboveMusic(timeline: CaptionTimeline, publicDir: string): Promise<number | null> {
  const {tracks: {music, captions, scenes = []}} = timeline;
  if (!music || !(captions.some((cue) => cue.voiceAssetId) || scenes.some((scene) => scene.sourceAudio))) return null;
  const song = assetIn(timeline, music.assetId);
  const levels = await inBatches(measurableVoices(timeline), async ({label, sceneNo, startMs, asset, durationMs, gainDb}) => {
    const [voiceLufs, playedLufs] = await Promise.all([
      decoding(measurePart(publicDir, asset, 0, durationMs), sceneNo), decoding(measurePart(publicDir, song, startMs, durationMs)),
    ]);
    return {label, sceneNo, voiceLufs: voiceLufs + gainDb, musicLufs: playedLufs + music.gainDb};
  });
  if (!levels.length) {
    throw new Error(`Music plays under voices that are all shorter than ${MIN_MEASURABLE_MS}ms, too short to compare`);
  }
  const buried = findBuriedVoices(levels, music.gainDb);
  if (buried.length) throw listed('Music is too loud for the voices:', buried);
  return Math.min(...levels.map(voiceOverMusic));
}
