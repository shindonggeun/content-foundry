import assert from 'node:assert/strict';
import {createHash} from 'node:crypto';
import {existsSync, mkdirSync, mkdtempSync, readFileSync, rmSync, writeFileSync} from 'node:fs';
import {tmpdir} from 'node:os';
import {join} from 'node:path';
import {test} from 'node:test';
import {create, type Font} from 'fontkit';
import {
  captionRegistry, parseCaptionRegistry, resolveCaptionStyle,
  type CaptionFont, type CaptionPreset,
} from '../src/caption-style.ts';
import type {CaptionTimeline} from '../src/timeline.ts';

const fixture: CaptionTimeline = JSON.parse(
  readFileSync(new URL('../src/spike-timeline.json', import.meta.url), 'utf8'),
);
const {presets, fonts, fontsDir} = captionRegistry;
const preset = presets.find(({id}) => id === 'default')!;
const font = fonts.find(({id}) => id === preset.fontId)!;
const withText = (text: string, captionPresetId?: string): CaptionTimeline => ({
  ...fixture, captionPresetId, tracks: {captions: [{startMs: 0, endMs: 1_000, text}]},
});
const withPreset = (change: Partial<CaptionPreset>) =>
  parseCaptionRegistry([{...preset, ...change}], fonts, fontsDir);
const withFont = (change: Partial<CaptionFont>) =>
  parseCaptionRegistry([preset], [{...font, ...change}], fontsDir);

test('every registered font matches its hash, weight and license document', () => {
  for (const {id, file, license, sha256, weight} of fonts) {
    const bytes = readFileSync(join(fontsDir, file));
    assert.equal(createHash('sha256').update(bytes).digest('hex'), sha256, id);
    assert.equal((create(bytes) as Font)['OS/2'].usWeightClass, weight, `${id} usWeightClass`);
    assert(existsSync(join(fontsDir, license)), id);
  }
});

test('every registered preset renders the fixture with a registered font', () => {
  for (const {id, fontId} of presets) {
    const style = resolveCaptionStyle({...fixture, captionPresetId: id});
    assert.equal(style.preset.id, id);
    assert.equal(style.font.id, fontId);
  }
});

test('missing preset ID keeps the original caption style', () => {
  const style = resolveCaptionStyle(fixture);
  assert.deepEqual(style.preset, {
    id: 'default', version: 1, fontId: 'noto-sans-kr-700',
    fontSizePx: 76, lineHeight: 1.3, color: '#f5fbff', outline: null,
    box: {background: '#091021', paddingXPx: 32, paddingYPx: 24, radiusPx: 24},
    align: 'center', position: 'bottom',
    safeArea: {topPx: 76, rightPx: 76, bottomPx: 280, leftPx: 76},
  });
  assert.deepEqual(resolveCaptionStyle({...fixture, captionPresetId: 'default'}), style);
});

test('changing only the preset ID selects another font', () => {
  const style = resolveCaptionStyle({...fixture, captionPresetId: 'test-outline'});
  assert.equal(style.font.id, 'black-han-sans-400');
  assert.equal(createHash('sha256').update(style.bytes).digest('hex'), style.font.sha256);
  assert.notEqual(style.font.sha256, resolveCaptionStyle(fixture).font.sha256);
});

test('unknown presets and fonts are rejected by ID', () => {
  assert.throws(() => resolveCaptionStyle(withText('가', 'unknown')), /preset "unknown" is not registered/);
  assert.throws(() => resolveCaptionStyle(fixture, withPreset({fontId: 'arial-400'})), /unregistered font "arial-400"/);
});

test('missing and altered font files are rejected', () => {
  assert.throws(
    () => resolveCaptionStyle(fixture, withFont({file: 'noto-sans-kr-700/none.ttf'})),
    /"noto-sans-kr-700" file noto-sans-kr-700\/none\.ttf could not be read/,
  );
  const directory = mkdtempSync(join(tmpdir(), 'caption-font-'));
  try {
    const bytes = readFileSync(join(fontsDir, font.file));
    bytes[bytes.length - 1] ^= 1;
    mkdirSync(join(directory, 'noto-sans-kr-700'));
    writeFileSync(join(directory, font.file), bytes);
    assert.throws(
      () => resolveCaptionStyle(fixture, parseCaptionRegistry(presets, fonts, directory)),
      new RegExp(`"noto-sans-kr-700" SHA-256 is [0-9a-f]{64}, expected ${font.sha256}`),
    );
  } finally {
    rmSync(directory, {recursive: true});
  }
});

test('characters missing from the font are listed by code point', () => {
  const useBlackHanSans = (text: string) => () => resolveCaptionStyle(withText(text, 'test-outline'));
  resolveCaptionStyle(withText('갂'));
  assert.throws(useBlackHanSans('가갂\n각갂갃'), /"black-han-sans-400" has no glyph for U\+AC02, U\+AC03$/);
  assert.throws(() => resolveCaptionStyle(withText('가😀')), /"noto-sans-kr-700" has no glyph for U\+1F600$/);
});

test('tabs and line breaks need no glyph but zero-width characters do', () => {
  resolveCaptionStyle(withText('가\t나\r\n다'));
  assert.throws(() => resolveCaptionStyle(withText('가\u200b나\ufe0f')), /has no glyph for U\+200B, U\+FE0F$/);
});

test('characters mapped to an empty outline are missing unless they are invisible', () => {
  const bytes = readFileSync(join(fontsDir, font.file));
  const parsed = create(bytes) as Font;
  assert.equal(parsed.glyphForCodePoint(0x3164).path.commands.length, 0);
  resolveCaptionStyle(withText('가 나\u3000다\u3164'));
  emptyOutline(bytes, parsed.glyphForCodePoint('가'.codePointAt(0)!).id);
  const directory = mkdtempSync(join(tmpdir(), 'caption-font-'));
  try {
    mkdirSync(join(directory, 'noto-sans-kr-700'));
    writeFileSync(join(directory, font.file), bytes);
    const sha256 = createHash('sha256').update(bytes).digest('hex');
    const registry = parseCaptionRegistry([preset], [{...font, sha256}], directory);
    resolveCaptionStyle(withText('나'), registry);
    assert.throws(() => resolveCaptionStyle(withText('가나'), registry), /has no glyph for U\+AC00$/);
  } finally {
    rmSync(directory, {recursive: true});
  }
});

/** loca 표에서 글리프의 끝을 시작과 같게 만들어 윤곽을 비운다. */
function emptyOutline(bytes: Buffer, glyphId: number) {
  const offsetOf = (tag: string) => {
    for (let record = 12; ; record += 16) {
      if (bytes.toString('latin1', record, record + 4) === tag) return bytes.readUInt32BE(record + 8);
    }
  };
  assert.equal(bytes.readInt16BE(offsetOf('head') + 50), 1);
  const entry = offsetOf('loca') + glyphId * 4;
  bytes.writeUInt32BE(bytes.readUInt32BE(entry + 4), entry);
}

test('registry entries outside the format are rejected', () => {
  for (const file of ['../secret.ttf', 'a/../../secret.ttf', '/etc/font.ttf', 'a/..', 'C:\\font.ttf', 'a/font.woff2']) {
    assert.throws(() => withFont({file}), /fonts do not match the schema/, file);
  }
  assert.throws(() => withFont({license: '../OFL.txt'}), /fonts do not match the schema/);
  assert.throws(() => withFont({sha256: 'x'}), /fonts do not match the schema/);
  for (const change of [
    {color: 'red'}, {color: 'url(http://example.com)'}, {align: 'justify'}, {position: 'left'},
    {version: 1.5}, {fontSizePx: 0}, {lineHeight: 0.5}, {id: 'Default'}, {script: 'x'},
  ]) {
    assert.throws(() => withPreset(change as object), /presets do not match the schema/, JSON.stringify(change));
  }
  assert.throws(() => parseCaptionRegistry([preset, preset], fonts, fontsDir), /preset "default" is registered twice/);
  assert.throws(() => parseCaptionRegistry(presets, [font, font], fontsDir), /font "noto-sans-kr-700" is registered twice/);
  assert.throws(() => withPreset({outline: {color: '#000000', widthPx: 25}}), /"default" outline is wider/);
});
