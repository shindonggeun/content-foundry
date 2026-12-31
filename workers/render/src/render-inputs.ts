import {createHash} from 'node:crypto';
import {mkdir, readFile, realpath, stat, writeFile} from 'node:fs/promises';
import {dirname, extname, isAbsolute, join, relative, sep} from 'node:path';
import {ProblemsError, unusableFile, type Problem} from './problems.ts';
import {probeFile} from './render-tools.ts';
import {inputPath, sceneNoAt, type AssetKind, type CaptionTimeline, type TimelineAsset} from './timeline.ts';

/** 결과 기록에 남기는 입력 파일. */
export interface RenderInput {
  readonly id: string;
  readonly kind: AssetKind;
  readonly file: string;
  readonly sha256: string;
  readonly bytes: number;
  /** 파일에서 다시 잰 길이. VIDEO 는 소리를 뺀 화면의 길이고 IMAGE 는 null 이다. */
  readonly durationMs: number | null;
  readonly rightsStatus: TimelineAsset['rightsStatus'];
}

// 적힌 길이로 음성을 재생하고 영상 길이를 계산하므로 반올림 차이만 받는다.
const DURATION_TOLERANCE_MS = 2;
// 압축된 작은 파일도 풀면 메모리를 크게 쓴다. 프레임을 그리는 탭마다 따로 푼다.
const MAX_SIDE_PX = 8_192;

// 형식을 확장자로 정해 두면 내용만 바꾼 재생 목록이 다른 파일이나 주소를 열 수 없다.
export const demuxers: Record<string, string> = {
  '.png': 'image2', '.jpg': 'image2', '.jpeg': 'image2',
  '.mp4': 'mov', '.m4a': 'mov', '.wav': 'wav', '.mp3': 'mp3',
};
export const streamRules: Record<AssetKind, {type: 'video' | 'audio'; codec: RegExp; maxBytes: number}> = {
  IMAGE: {type: 'video', codec: /^(png|mjpeg)$/, maxBytes: 64 * 1_024 ** 2},
  VIDEO: {type: 'video', codec: /^h264$/, maxBytes: 512 * 1_024 ** 2},
  AUDIO: {type: 'audio', codec: /^(pcm_.+|mp3|aac)$/, maxBytes: 128 * 1_024 ** 2},
};

/** 입력 폴더의 파일을 확인하고, 확인한 바이트만 publicDir 에 쓴다. 파일의 문제는 그 파일을 쓰는 첫 장면의 것으로 알린다. */
export async function prepareInputs(
  assets: readonly TimelineAsset[], inputDir: string, publicDir: string, {scenes = [], captions = []}: Partial<CaptionTimeline['tracks']> = {},
): Promise<RenderInput[]> {
  const root = await realpath(inputDir);
  const inputs: RenderInput[] = [];
  for (const asset of assets) {
    try {
      inputs.push(await prepareInput(root, asset, publicDir));
    } catch (cause) {
      const spoken = captions.find(({voiceAssetId}) => voiceAssetId === asset.id);
      const sceneNo = scenes.findIndex(({assetId}) => assetId === asset.id) + 1 || (spoken && sceneNoAt(scenes, spoken.startMs));
      throw unusableFile(cause, sceneNo);
    }
  }
  return inputs;
}

async function prepareInput(root: string, asset: TimelineAsset, publicDir: string): Promise<RenderInput> {
  const label = `Asset "${asset.id}" file ${asset.file}`;
  const bytes = await readInput(root, asset, label);
  const sha256 = createHash('sha256').update(bytes).digest('hex');
  if (sha256 !== asset.sha256) throw new Error(`${label} SHA-256 is ${sha256}, expected ${asset.sha256}`);
  assertPlainContents(bytes, asset.file, label);

  const path = join(publicDir, inputPath(asset));
  await mkdir(dirname(path), {recursive: true});
  await writeFile(path, bytes);
  const durationMs = await measureInput(path, asset, label);
  const {id, kind, file, rightsStatus} = asset;
  return {id, kind, file, sha256, bytes: bytes.byteLength, durationMs, rightsStatus};
}

async function readInput(root: string, {kind, file}: TimelineAsset, label: string): Promise<Buffer> {
  const path = await realpath(join(root, file)).catch((cause) => {
    throw new Error(`${label} could not be read`, {cause});
  });
  const inside = relative(root, path);
  if (inside === '..' || inside.startsWith(`..${sep}`) || isAbsolute(inside)) {
    throw new Error(`${label} points outside the input folder`);
  }
  // 파이프나 장치 파일은 읽기가 끝나지 않을 수 있다.
  const info = await stat(path);
  if (!info.isFile()) throw new Error(`${label} is not a regular file`);
  const {maxBytes} = streamRules[kind];
  if (info.size > maxBytes) throw new Error(`${label} is ${info.size} bytes, the limit for ${kind} is ${maxBytes}`);
  return readFile(path);
}

function assertPlainContents(bytes: Buffer, file: string, label: string): void {
  // 움직이는 PNG 는 실제 시간에 따라 재생돼 같은 프레임이 다르게 그려질 수 있다.
  if (file.endsWith('.png') && bytes.subarray(0, bytes.indexOf('IDAT')).includes('acTL')) {
    throw new Error(`${label} is an animated PNG`);
  }
  // Remotion 은 형식을 정하지 않고 소리를 연다. MP3 앞에 재생 목록을 붙이면 다른 파일을 열 수 있다.
  if (file.endsWith('.mp3') && !/^(ID3|\xff[\xe0-\xff])/.test(bytes.toString('latin1', 0, 3))) {
    throw new Error(`${label} does not start with MP3 data`);
  }
}

async function measureInput(path: string, asset: TimelineAsset, label: string): Promise<number | null> {
  const {type, codec} = streamRules[asset.kind];
  const probe = await probeFile(path, demuxers[extname(path)]).catch((cause) => {
    throw new Error(`${label} is not a readable ${asset.kind}`, {cause});
  });
  const stream = probe.streams.find((entry) => entry.codec_type === type);
  if (!stream || !codec.test(stream.codec_name ?? '') || (type === 'video' && !stream.width)) {
    const found = probe.streams.map((entry) => `${entry.codec_type} ${entry.codec_name ?? 'unknown'}`).join(', ');
    throw new Error(`${label} has no supported ${asset.kind} stream, found ${found || 'none'}`);
  }
  if (type === 'video' && Math.max(stream.width!, stream.height!) > MAX_SIDE_PX) {
    throw new Error(`${label} is ${stream.width}x${stream.height}, the limit is ${MAX_SIDE_PX}px per side`);
  }
  if (asset.kind === 'IMAGE') return null;

  const milliseconds = (seconds?: string) => Math.round(Number(seconds) * 1_000);
  const measured = milliseconds(stream.duration ?? probe.format.duration);
  const matches = (length: number) => Math.abs(length - asset.durationMs!) <= DURATION_TOLERANCE_MS;
  // 가져올 때 브라우저가 적는 영상의 길이는 파일 전체의 길이다. 소리는 화면보다 조금 길게 끝나는 일이 많다.
  if (!matches(measured) && !(asset.kind === 'VIDEO' && matches(milliseconds(probe.format.duration)))) {
    throw new Error(
      `${label} is ${measured}ms, but the timeline says ${asset.durationMs}ms (tolerance ${DURATION_TOLERANCE_MS}ms)`,
    );
  }
  return measured;
}

/** 적힌 길이에는 화면이 끝난 뒤의 소리가 들어 있을 수 있어, 잰 화면이 장면을 끝까지 채우는지 다시 본다. */
export function assertVideosFillScenes({tracks: {scenes = []}}: CaptionTimeline, inputs: readonly RenderInput[]): void {
  const problems = scenes.flatMap(({startMs, endMs, assetId}, index): Problem[] => {
    const input = inputs.find(({id}) => id === assetId);
    if (input?.kind !== 'VIDEO') return [];
    const neededMs = endMs - startMs + (scenes[index + 1]?.transition?.durationMs ?? 0);
    return input.durationMs! + DURATION_TOLERANCE_MS >= neededMs ? [] : [{
      code: 'SCENE_VIDEO_SHORT', sceneNo: index + 1,
      message: `Scene ${index + 1} at ${startMs}ms needs ${neededMs}ms of video, but the picture in "${assetId}" ends at ${input.durationMs}ms`,
    }];
  });
  if (problems.length) throw new ProblemsError(problems.map(({message}) => message).join('\n'), problems);
}
