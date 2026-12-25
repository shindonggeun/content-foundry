import {createHash} from 'node:crypto';
import {mkdir, readFile, realpath, stat, writeFile} from 'node:fs/promises';
import {dirname, extname, isAbsolute, join, relative, sep} from 'node:path';
import {probeFile} from './render-tools.ts';
import {inputPath, type AssetKind, type TimelineAsset} from './timeline.ts';

/** 결과 기록에 남기는 입력 파일. */
export interface RenderInput {
  readonly id: string;
  readonly kind: AssetKind;
  readonly file: string;
  readonly sha256: string;
  readonly bytes: number;
  /** 파일에서 다시 잰 길이. IMAGE 는 null 이다. */
  readonly durationMs: number | null;
  readonly rightsStatus: TimelineAsset['rightsStatus'];
}

const DURATION_TOLERANCE_MS = 50;

// 형식을 확장자로 정해 두면 내용만 바꾼 재생 목록이 다른 파일이나 주소를 열 수 없다.
const demuxers: Record<string, string> = {
  '.png': 'image2', '.jpg': 'image2', '.jpeg': 'image2',
  '.mp4': 'mov', '.m4a': 'mov', '.wav': 'wav', '.mp3': 'mp3',
};
const streamRules: Record<AssetKind, {type: 'video' | 'audio'; codec: RegExp}> = {
  IMAGE: {type: 'video', codec: /^(png|mjpeg)$/},
  VIDEO: {type: 'video', codec: /^h264$/},
  AUDIO: {type: 'audio', codec: /^(pcm_.+|mp3|aac)$/},
};

/** 입력 폴더의 파일을 확인하고, 확인한 바이트만 publicDir 에 쓴다. */
export async function prepareInputs(
  assets: readonly TimelineAsset[], inputDir: string, publicDir: string,
): Promise<RenderInput[]> {
  const root = await realpath(inputDir);
  const inputs: RenderInput[] = [];
  for (const asset of assets) {
    const label = `Asset "${asset.id}" file ${asset.file}`;
    const bytes = await readInput(root, asset.file, label);
    const sha256 = createHash('sha256').update(bytes).digest('hex');
    if (sha256 !== asset.sha256) throw new Error(`${label} SHA-256 is ${sha256}, expected ${asset.sha256}`);

    const path = join(publicDir, inputPath(asset));
    await mkdir(dirname(path), {recursive: true});
    await writeFile(path, bytes);
    const durationMs = await measureInput(path, asset, label);
    const {id, kind, file, rightsStatus} = asset;
    inputs.push({id, kind, file, sha256, bytes: bytes.byteLength, durationMs, rightsStatus});
  }
  return inputs;
}

async function readInput(root: string, file: string, label: string): Promise<Buffer> {
  const path = await realpath(join(root, file)).catch((cause) => {
    throw new Error(`${label} could not be read`, {cause});
  });
  const inside = relative(root, path);
  if (inside === '..' || inside.startsWith(`..${sep}`) || isAbsolute(inside)) {
    throw new Error(`${label} points outside the input folder`);
  }
  // 파이프나 장치 파일은 읽기가 끝나지 않을 수 있다.
  if (!(await stat(path)).isFile()) throw new Error(`${label} is not a regular file`);
  return readFile(path);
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
  if (asset.kind === 'IMAGE') return null;

  const measured = Math.round(Number(stream.duration ?? probe.format.duration) * 1_000);
  if (!(Math.abs(measured - asset.durationMs!) <= DURATION_TOLERANCE_MS)) {
    throw new Error(
      `${label} is ${measured}ms, but the timeline says ${asset.durationMs}ms (tolerance ${DURATION_TOLERANCE_MS}ms)`,
    );
  }
  return measured;
}
