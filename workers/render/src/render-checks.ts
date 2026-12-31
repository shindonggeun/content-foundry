import {resolve} from 'node:path';
import type {CaptionBox, CaptionPreset} from './caption-style.ts';
import type {Problem, ProblemCode} from './problems.ts';
import {callFf, probeFile} from './render-tools.ts';
import {captionAt, frameAt, sceneNoAt, type CaptionTimeline} from './timeline.ts';

const DURATION_TOLERANCE_MS = 50;
const MAX_SILENCE_MS = 3_000;
const MAX_TRUE_PEAK_DBTP = -1;
const BLACK_LIMIT_MS = 500;
/** 이보다 작은 소리는 들리지 않는 것으로 본다. */
export const SILENCE_NOISE_DB = -50;

// Remotion 에 든 FFmpeg 에는 blackdetect 가 없어 작은 회색조 프레임으로 센다. 밤하늘 같은 어두운 그림은 통과시킨다.
const BLACK_LUMA = 10;
const BLACK_PIXEL_RATIO = 0.98;
export const GRAY_WIDTH = 36;
export const GRAY_HEIGHT = 64;

export interface RenderMeasurements {
  readonly width?: number;
  readonly height?: number;
  readonly frameRate?: string;
  readonly frames: number;
  readonly durationMs: number;
  readonly videoCodec?: string;
  readonly pixelFormat?: string;
  readonly audioCodec?: string;
  readonly audioSampleRate: number;
  /** 무음이면 -Infinity 다. */
  readonly loudnessLufs: number;
  readonly truePeakDbtp: number;
  readonly longestSilenceMs: number;
  readonly longestBlackMs: number;
  readonly captionBoxes: readonly CaptionBox[];
}

/**
 * loudnorm 의 기본(dynamic) 모드는 3초가 넘는 소리의 마지막 3초를 한 번 더 세어 음량이 1 LU 넘게 틀린다.
 * linear 모드는 받은 대로 한 번만 센다. measured_* 는 linear 모드가 켜지는 값일 뿐 결과에 쓰이지 않는다.
 */
export const LOUDNESS_FILTER =
  'loudnorm=print_format=json:linear=true:measured_I=-24:measured_LRA=1:measured_TP=-30:measured_thresh=-34';
/** 트루 피크도 재려면 dynamic 모드처럼 192kHz 로 올려야 한다. 음량만 잴 때보다 두 배쯤 걸린다. */
export const TRUE_PEAK_FILTER = `aresample=192000,${LOUDNESS_FILTER}`;

export async function measureRender(
  path: string, timeline: CaptionTimeline, captionBoxes: readonly CaptionBox[],
): Promise<RenderMeasurements> {
  const {streams, format} = await probeFile(path);
  const visual = streams.find((stream) => stream.codec_type === 'video');
  const audio = streams.find((stream) => stream.codec_type === 'audio');
  // 한 번만 디코드해서 화면과 소리를 같이 잰다. rawvideo 형식이 없어 image2pipe 로 바이트만 받는다.
  const {stdout, stderr} = await callFf('ffmpeg', [
    '-hide_banner', '-nostats', '-i', resolve(path),
    '-map', '0:v', '-fps_mode', 'passthrough', '-vf', `scale=${GRAY_WIDTH}:${GRAY_HEIGHT},format=gray`, '-c:v', 'rawvideo', '-f', 'image2pipe', 'pipe:1',
    '-map', '0:a', '-af', `silencedetect=noise=${SILENCE_NOISE_DB}dB:d=0.1,${TRUE_PEAK_FILTER}`, '-f', 'null', '-',
  ], {encoding: 'latin1', stripFinalNewline: false});
  const gray = Buffer.from(stdout, 'latin1');
  return {
    width: visual?.width, height: visual?.height,
    // 파일에 적힌 수가 아니라 실제로 디코드된 프레임을 센다.
    frameRate: visual?.avg_frame_rate, frames: gray.length / (GRAY_WIDTH * GRAY_HEIGHT),
    durationMs: Math.round(Number(format.duration) * 1_000),
    videoCodec: visual?.codec_name, pixelFormat: visual?.pix_fmt,
    audioCodec: audio?.codec_name, audioSampleRate: Number(audio?.sample_rate),
    ...parseAudioLog(stderr),
    longestBlackMs: longestBlackMs(gray, timeline, captionBoxes),
    captionBoxes,
  };
}

/** silencedetect 와 loudnorm 이 stderr 에 남긴 값을 읽는다. */
export function parseAudioLog(
  log: string,
): Pick<RenderMeasurements, 'loudnessLufs' | 'truePeakDbtp' | 'longestSilenceMs'> {
  // FFmpeg 는 입력 파일의 제목 같은 태그도 먼저 찍는다. 태그에 적은 값을 측정값으로 읽지 않게 마지막 결과만 본다.
  const result = log.slice(log.lastIndexOf('[Parsed_loudnorm'));
  const level = (name: string) => {
    const value = result.match(new RegExp(`"${name}" : "([^"]+)"`))?.[1];
    return value === '-inf' ? -Infinity : Number(value);
  };
  const silences = [...log.matchAll(/silence_duration: ([\d.]+)/g)].map(([, seconds]) => Number(seconds) * 1_000);
  return {
    loudnessLufs: level('input_i'), truePeakDbtp: level('input_tp'),
    longestSilenceMs: Math.round(Math.max(0, ...silences)),
  };
}

/** 자막 상자가 걸친 줄은 빼고 센다. 자막만 남은 검은 화면도 찾기 위해서다. */
export function longestBlackMs(
  gray: Uint8Array, timeline: CaptionTimeline, captionBoxes: readonly CaptionBox[],
): number {
  const {target: {height, fps}, tracks: {captions}} = timeline;
  const frameSize = GRAY_WIDTH * GRAY_HEIGHT;
  let longest = 0;
  let current = 0;
  for (let frame = 0; (frame + 1) * frameSize <= gray.length; frame += 1) {
    const cue = captionAt(timeline, frame);
    const box = cue && captionBoxes[captions.indexOf(cue)];
    const boxFrom = box ? Math.floor(box.topPx / height * GRAY_HEIGHT) : GRAY_HEIGHT;
    const boxTo = box ? Math.ceil(box.bottomPx / height * GRAY_HEIGHT) : GRAY_HEIGHT;
    let pixels = 0;
    let black = 0;
    for (let row = 0; row < GRAY_HEIGHT; row += 1) {
      if (row >= boxFrom && row < boxTo) continue;
      for (let column = 0; column < GRAY_WIDTH; column += 1) {
        pixels += 1;
        if (gray[frame * frameSize + row * GRAY_WIDTH + column] <= BLACK_LUMA) black += 1;
      }
    }
    current = pixels > 0 && black >= pixels * BLACK_PIXEL_RATIO ? current + 1 : 0;
    longest = Math.max(longest, current);
  }
  return Math.round(longest * 1_000 / fps);
}

/** 기준을 벗어난 항목을 모두 돌려준다. 비어 있으면 통과다. */
export function findRenderProblems(
  timeline: CaptionTimeline, {safeArea}: Pick<CaptionPreset, 'safeArea'>, measured: RenderMeasurements,
): Problem[] {
  const {target: {width, height, fps, durationMs}, tracks: {captions, scenes = []}} = timeline;
  const problems: Problem[] = [];
  const add = (code: ProblemCode, message: string, sceneNo?: number) => problems.push({code, sceneNo, message});
  const expect = (name: string, actual: unknown, expected: unknown) => {
    if (actual !== expected) add('OUTPUT_INVALID', `${name} is ${actual}, expected ${expected}`);
  };
  expect('Resolution', `${measured.width}x${measured.height}`, `${width}x${height}`);
  expect('Frame rate', measured.frameRate, `${fps}/1`);
  const frames = frameAt(durationMs, fps);
  expect('Frame count', measured.frames, frames);
  expect('Video codec', measured.videoCodec, 'h264');
  expect('Pixel format', measured.pixelFormat, 'yuv420p');
  expect('Audio codec', measured.audioCodec, 'aac');
  expect('Audio sample rate', measured.audioSampleRate, 48_000);
  // 측정하지 못한 값(NaN)도 통과하지 않게 부정형으로 비교한다.
  // 영상은 프레임 단위로 올림되고, 오디오 패킷만큼 조금 더 길 수 있다.
  const videoMs = Math.round(frames * 1_000 / fps);
  if (!(Math.abs(measured.durationMs - videoMs) <= DURATION_TOLERANCE_MS)) {
    add('OUTPUT_INVALID', `Duration is ${measured.durationMs}ms, expected ${videoMs}ms (tolerance ${DURATION_TOLERANCE_MS}ms)`);
  }

  if (measured.longestSilenceMs >= videoMs - DURATION_TOLERANCE_MS) {
    add('VIDEO_SILENT', 'The whole video is silent');
  } else if (measured.longestSilenceMs > MAX_SILENCE_MS) {
    add('VIDEO_SILENT', `Silence lasts ${measured.longestSilenceMs}ms, the limit is ${MAX_SILENCE_MS}ms`);
  } else if (!(measured.loudnessLufs > SILENCE_NOISE_DB)) {
    add('VIDEO_SILENT', `Loudness is ${measured.loudnessLufs} LUFS, too quiet to hear (limit ${SILENCE_NOISE_DB} LUFS)`);
  }
  if (!(measured.truePeakDbtp <= MAX_TRUE_PEAK_DBTP)) {
    add('PEAK_TOO_HIGH', `True peak is ${measured.truePeakDbtp}dBTP, the limit is ${MAX_TRUE_PEAK_DBTP}dBTP`);
  }
  if (measured.longestBlackMs >= BLACK_LIMIT_MS) {
    add('BLACK_SCREEN', `Black screen lasts ${measured.longestBlackMs}ms, the limit is ${BLACK_LIMIT_MS}ms`);
  }

  expect('Measured caption count', measured.captionBoxes.length, captions.length);
  // 브라우저가 소수점으로 배치하므로 반 픽셀까지는 같은 자리로 본다.
  const tolerance = 0.5;
  measured.captionBoxes.forEach((box, index) => {
    const cue = captions[index];
    if (!cue) return;
    const label = `Caption ${index + 1} at ${cue.startMs}ms`;
    const sceneNo = sceneNoAt(scenes, cue.startMs);
    if (
      box.topPx < safeArea.topPx - tolerance || box.leftPx < safeArea.leftPx - tolerance ||
      box.rightPx > width - safeArea.rightPx + tolerance || box.bottomPx > height - safeArea.bottomPx + tolerance
    ) {
      add('CAPTION_OVERFLOW', `${label} leaves the safe area`, sceneNo);
    }
    if (cue.endMs > measured.durationMs) add('OUTPUT_INVALID', `${label} ends at ${cue.endMs}ms, after the video`, sceneNo);
  });
  return problems;
}
