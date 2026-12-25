import {createHash} from 'node:crypto';
import {readFileSync} from 'node:fs';
import {join} from 'node:path';
import {fileURLToPath} from 'node:url';
import {Ajv2020} from 'ajv/dist/2020.js';
import {create, type Font} from 'fontkit';
import type {CaptionTimeline} from './timeline.ts';

export interface CaptionFont {
  readonly id: string;
  readonly family: string;
  readonly weight: number;
  readonly file: string;
  readonly license: string;
  readonly sha256: string;
  readonly source: string;
}

/** px 값은 영상 크기에 맞춰 늘리거나 줄이지 않고 그대로 쓴다. */
export interface CaptionPreset {
  readonly id: string;
  readonly version: number;
  readonly fontId: string;
  readonly fontSizePx: number;
  readonly lineHeight: number;
  readonly color: string;
  /** widthPx 는 글자 밖으로 보이는 두께다. */
  readonly outline: null | {readonly color: string; readonly widthPx: number};
  readonly box: {
    readonly background: null | string;
    readonly paddingXPx: number;
    readonly paddingYPx: number;
    readonly radiusPx: number;
  };
  readonly align: 'left' | 'center' | 'right';
  readonly position: 'top' | 'middle' | 'bottom';
  readonly safeArea: {
    readonly topPx: number;
    readonly rightPx: number;
    readonly bottomPx: number;
    readonly leftPx: number;
  };
}

/** 그려진 자막 상자의 위치. 영상 왼쪽 위가 0 이다. */
export interface CaptionBox {
  readonly topPx: number;
  readonly rightPx: number;
  readonly bottomPx: number;
  readonly leftPx: number;
}

export interface CaptionRegistry {
  readonly presets: readonly CaptionPreset[];
  readonly fonts: readonly CaptionFont[];
  readonly fontsDir: string;
}

const strictObject = (properties: Record<string, unknown>) => ({
  type: 'object', additionalProperties: false, required: Object.keys(properties), properties,
});
const id = {type: 'string', maxLength: 64, pattern: '^[a-z0-9]+(-[a-z0-9]+)*$'};
const text = {type: 'string', pattern: '\\S'};
const color = {type: 'string', pattern: '^#[0-9a-f]{6}([0-9a-f]{2})?$'};
const px = {type: 'integer', minimum: 0, maximum: 4_096};
// 폴더 하나와 파일 이름만 받아 fonts/ 밖을 가리킬 수 없게 한다.
const fontPath = (extension: string) => ({
  type: 'string', pattern: `^[a-z0-9-]+/[A-Za-z0-9_-][A-Za-z0-9._-]*\\.${extension}$`,
});

const ajv = new Ajv2020();
const matchesFonts = ajv.compile<CaptionFont[]>({
  type: 'array',
  items: strictObject({
    id, family: text, weight: {type: 'integer', minimum: 1, maximum: 1_000},
    file: fontPath('(ttf|otf)'), license: fontPath('(txt|md)'),
    sha256: {type: 'string', pattern: '^[0-9a-f]{64}$'}, source: text,
  }),
});
const matchesPresets = ajv.compile<CaptionPreset[]>({
  type: 'array',
  items: strictObject({
    id, version: {type: 'integer', minimum: 1}, fontId: id,
    fontSizePx: {...px, minimum: 1},
    lineHeight: {type: 'number', minimum: 1, maximum: 3},
    color,
    outline: {anyOf: [{type: 'null'}, strictObject({color, widthPx: {...px, minimum: 1}})]},
    box: strictObject({
      background: {anyOf: [{type: 'null'}, color]}, paddingXPx: px, paddingYPx: px, radiusPx: px,
    }),
    align: {enum: ['left', 'center', 'right']},
    position: {enum: ['top', 'middle', 'bottom']},
    safeArea: strictObject({topPx: px, rightPx: px, bottomPx: px, leftPx: px}),
  }),
});

export function parseCaptionRegistry(
  presets: unknown, fonts: unknown, fontsDir: string,
): CaptionRegistry {
  if (!matchesFonts(fonts)) {
    throw new Error(`Caption fonts do not match the schema: ${ajv.errorsText(matchesFonts.errors)}`);
  }
  if (!matchesPresets(presets)) {
    throw new Error(`Caption presets do not match the schema: ${ajv.errorsText(matchesPresets.errors)}`);
  }
  for (const [kind, entries] of [['font', fonts], ['preset', presets]] as const) {
    const ids = entries.map((entry) => entry.id);
    const duplicate = ids.find((value, index) => ids.indexOf(value) !== index);
    if (duplicate) throw new Error(`Caption ${kind} "${duplicate}" is registered twice`);
  }
  for (const {id, outline, box} of presets) {
    if (outline && outline.widthPx > Math.min(box.paddingXPx, box.paddingYPx)) {
      throw new Error(`Caption preset "${id}" outline is wider than its box padding`);
    }
  }
  return {presets, fonts, fontsDir};
}

const readJson = (path: string): unknown =>
  JSON.parse(readFileSync(new URL(path, import.meta.url), 'utf8'));

export const captionRegistry = parseCaptionRegistry(
  readJson('./caption-presets.json'), readJson('../fonts/fonts.json'),
  fileURLToPath(new URL('../fonts/', import.meta.url)),
);

/** 폰트에 없는 글자를 브라우저가 다른 폰트로 바꿔 그리기 전에 찾는다. */
function missingGlyphs(font: Font, timeline: CaptionTimeline): string[] {
  // 탭과 줄바꿈 문자는 화면에서 공백이나 줄바꿈으로 처리돼 글리프를 쓰지 않는다.
  const letters = new Set(timeline.tracks.captions.flatMap((cue) => [...cue.text.replace(/[\t\r\n]/g, '')]));
  return [...letters].filter((letter) => {
    const codePoint = letter.codePointAt(0)!;
    if (!font.hasGlyphForCodePoint(codePoint)) return true;
    // 글자 번호만 있고 그릴 윤곽이 없으면 화면에서 글자가 사라진다.
    return !/[\s\p{Default_Ignorable_Code_Point}]/u.test(letter) &&
      font.glyphForCodePoint(codePoint).path.commands.length === 0;
  }).map((letter) => `U+${letter.codePointAt(0)!.toString(16).toUpperCase().padStart(4, '0')}`);
}

/** 타임라인이 고른 프리셋과 폰트를 찾고, 해시와 글자를 확인한 폰트 바이트를 돌려준다. */
export function resolveCaptionStyle(
  timeline: CaptionTimeline, registry: CaptionRegistry = captionRegistry,
): {preset: CaptionPreset; font: CaptionFont; bytes: Buffer} {
  const presetId = timeline.captionPresetId ?? 'default';
  const preset = registry.presets.find((entry) => entry.id === presetId);
  if (!preset) throw new Error(`Caption preset "${presetId}" is not registered`);
  const font = registry.fonts.find((entry) => entry.id === preset.fontId);
  if (!font) throw new Error(`Caption preset "${presetId}" uses unregistered font "${preset.fontId}"`);

  let bytes: Buffer;
  try {
    bytes = readFileSync(join(registry.fontsDir, font.file));
  } catch (cause) {
    throw new Error(`Caption font "${font.id}" file ${font.file} could not be read`, {cause});
  }
  const sha256 = createHash('sha256').update(bytes).digest('hex');
  if (sha256 !== font.sha256) {
    throw new Error(`Caption font "${font.id}" SHA-256 is ${sha256}, expected ${font.sha256}`);
  }
  const missing = missingGlyphs(create(bytes) as Font, timeline);
  if (missing.length) {
    throw new Error(`Caption font "${font.id}" has no glyph for ${missing.join(', ')}`);
  }
  return {preset, font, bytes};
}
