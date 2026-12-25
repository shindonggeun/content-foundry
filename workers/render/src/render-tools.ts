import assert from 'node:assert/strict';
import {existsSync} from 'node:fs';
import {mkdir, mkdtemp, realpath, rm} from 'node:fs/promises';
import {dirname, extname, join, resolve} from 'node:path';
import {fileURLToPath} from 'node:url';
import {RenderInternals} from '@remotion/renderer';
import type {CaptionFontFile} from './caption.tsx';
import type {CaptionFont, CaptionPreset} from './caption-style.ts';
import type {CaptionTimeline} from './timeline.ts';

export const workerDir = fileURLToPath(new URL('../', import.meta.url));

/**
 * 기본은 Remotion 이 버전을 고정한 headless shell 이고 처음 실행할 때 node_modules/.remotion 에 받는다.
 * 일반 Chrome 을 지정하면 예전 headless 모드가 없으므로 chrome-for-testing 모드로 띄운다.
 */
export function browserOptions() {
  const browserExecutable = process.env.REMOTION_BROWSER_EXECUTABLE || undefined;
  assert(!browserExecutable || existsSync(browserExecutable), 'REMOTION_BROWSER_EXECUTABLE must point to an existing binary');
  return {
    browserExecutable, chromeMode: browserExecutable ? 'chrome-for-testing' : 'headless-shell',
  } as const;
}

/** 중간 파일을 두는 임시 폴더. 결과 폴더와 같은 디스크에 둬서 끝난 파일을 rename 으로 옮길 수 있게 한다. */
export async function createStage(outputDir: string): Promise<string> {
  await mkdir(outputDir, {recursive: true});
  return mkdtemp(join(outputDir, '.build-'));
}

export async function removeStage(stage: string, outputDir: string): Promise<void> {
  const stagePath = await realpath(stage);
  assert.equal(dirname(stagePath), await realpath(outputDir));
  await rm(stagePath, {recursive: true});
}

export function fontFile(font: CaptionFont): string {
  return `${font.id}${extname(font.file)}`;
}

export function captionProps(
  timeline: CaptionTimeline, {preset, font}: {preset: CaptionPreset; font: CaptionFont},
): {timeline: CaptionTimeline; preset: CaptionPreset; font: CaptionFontFile} {
  return {timeline, preset, font: {id: font.id, weight: font.weight, file: fontFile(font)}};
}

type FfOptions = Parameters<typeof RenderInternals.callFf>[0]['options'];

/** Remotion 에 든 바이너리를 셸 없이 부른다. CLI 를 거치면 부를 때마다 0.5초가 더 든다. */
export function callFf(bin: 'ffmpeg' | 'ffprobe', args: string[], options?: FfOptions) {
  return RenderInternals.callFf({
    bin, args, options, indent: false, logLevel: 'info', binariesDirectory: null, cancelSignal: undefined,
  });
}

export interface ProbeStream {
  readonly codec_type: string;
  readonly codec_name?: string;
  readonly width?: number;
  readonly height?: number;
  readonly pix_fmt?: string;
  readonly avg_frame_rate?: string;
  readonly nb_frames?: string;
  readonly sample_rate?: string;
  readonly duration?: string;
}

/** format 을 주면 파일 내용으로 형식을 추측하지 않는다. */
export async function probeFile(
  path: string, format?: string,
): Promise<{streams: ProbeStream[]; format: {duration?: string}}> {
  const {stdout} = await callFf('ffprobe', [
    '-v', 'error', ...(format ? ['-f', format] : []),
    '-show_streams', '-show_format', '-of', 'json', resolve(path),
  ]);
  return JSON.parse(stdout);
}
