type Scene = {
  number: string;
  title?: string;
  range: string;
  durationMs: number | null;
  narration: string;
  video: string;
  emphasis: string;
  effects: string;
  readingSeconds: number;
  warnings: string[];
};

export type ProductionOutline = { titles: string[]; guidance: string; scenes: Scene[] };

export function missingOutlineFields(scene: Scene) {
  const missing: string[] = [];
  if (scene.durationMs === null) missing.push('시간 구간');
  if (!scene.narration.trim()) missing.push('내레이션');
  return missing;
}

type SceneField = 'narration' | 'video' | 'emphasis' | 'effects';
type Field = SceneField | 'titles' | 'guidance';

const fields: Record<string, Field> = {
  나레이션: 'narration',
  내레이션: 'narration',
  영상: 'video',
  '강조 자막': 'emphasis',
  '효과음 및 전환': 'effects',
  효과음: 'effects',
  전환: 'effects',
  '제목 후보': 'titles',
  '공통 제작 지침': 'guidance',
  '공통 지침': 'guidance',
  '제작 공통 지침': 'guidance',
};

const sceneHeading = /^ {0,3}(?:#{1,6}[ \t]+)?SCENE[ \t]+(\d+)(?:[ \t]*[|｜][ \t]*(.*)|[ \t]+[–—-][ \t]+(.+))?[ \t]*$/iu;
const label = /^[ \t]*(?:#{1,6}[ \t]+|[-+*][ \t]+)?(\*\*|__)?(\[)?(나레이션|내레이션|영상|강조[ \t]+자막|효과음[ \t]+및[ \t]+전환|효과음|전환|제목[ \t]+후보|공통[ \t]+제작[ \t]+지침|공통[ \t]+지침|제작[ \t]+공통[ \t]+지침)/u;
const fence = /^ {0,3}(\x60{3,}|~{3,})(.*)$/u;
const rule = /^ {0,3}(?:(?:-[ \t]*){3,}|(?:\*[ \t]*){3,}|(?:_[ \t]*){3,})$/u;

function readLabel(line: string) {
  const match = line.match(label);
  if (!match) return null;
  const [prefix, bold, bracket, name] = match;
  let value = line.slice(prefix.length).trimStart();
  if (bracket) {
    if (!value.startsWith(']')) return null;
    value = value.slice(1).trimStart();
  }
  const hasColon = /^[:：]/u.test(value);
  if (hasColon) value = value.slice(1).trimStart();
  if (bold) {
    if (!value.startsWith(bold)) return null;
    value = value.slice(bold.length).trimStart();
    if (!hasColon) value = value.replace(/^[:：][ \t]*/u, '');
  }
  if (value && !bold && !bracket && !hasColon) return null;
  return { field: fields[name.replace(/[ \t]+/g, ' ')], value };
}

function readInterval(range: string) {
  const match = range.match(/^(\d+):([0-5]\d)[ \t]*[~∼～–—-][ \t]*(\d+):([0-5]\d)$/u);
  if (!match) return null;
  const start = (Number(match[1]) * 60 + Number(match[2])) * 1000;
  const end = (Number(match[3]) * 60 + Number(match[4])) * 1000;
  return Number.isSafeInteger(end) && end > start ? { start, end } : null;
}

function estimateReading(narration: string) {
  const characters = [...narration.replace(/\s/gu, '')].length;
  const pauses = narration.match(/[.,!?;:…。，！？；：]/gu)?.length ?? 0;
  return Math.round((characters / 5 + pauses * 0.3) * 10) / 10;
}

export function parseProductionOutline(source: string): ProductionOutline | null {
  const outline: ProductionOutline = { titles: [], guidance: '', scenes: [] };
  const timed: { start: number; end: number; scene: Scene }[] = [];
  const numbers = new Map<string, number>();
  let openFence: string | undefined;
  let current: Scene | undefined;
  let hasOutlineLabels = false;
  let hasTimeHeading = false;
  let hasUnlabeledProse = false;
  let sceneDepth = 0;
  let storeBlock: ((value: string) => void) | undefined;
  let block: string[] = [];

  function flushBlock() {
    const first = block.findIndex(line => line.trim());
    while (block.length && !block[block.length - 1].trim()) block.pop();
    const value = block.slice(first).join('').replace(/(?:\r\n|\r|\n)$/u, '');
    if (value.trim()) storeBlock?.(value);
    storeBlock = undefined;
    block = [];
  }

  const lines = source.split(/(\r\n|\r|\n)/u);
  for (let index = 0; index < lines.length; index += 2) {
    const line = lines[index];
    const newline = lines[index + 1] ?? '';
    const fenceMatch = line.match(fence);
    if (openFence || fenceMatch) {
      if (!openFence) openFence = fenceMatch?.[1];
      else if (fenceMatch && fenceMatch[1][0] === openFence[0] &&
          fenceMatch[1].length >= openFence.length && !fenceMatch[2].trim()) openFence = undefined;
      if (storeBlock) block.push(line + newline);
      continue;
    }

    const depth = line.match(/^ {0,3}(#{1,6})[ \t]+/u)?.[1].length ?? 0;
    const isHeading = depth > 0;
    const headingText = isHeading ? line.replace(/[ \t]+#+[ \t]*$/u, '') : line;
    const heading = headingText.trimEnd()
      .replace(/^( {0,3}(?:#{1,6}[ \t]+)?)(\*\*|__)(SCENE[ \t]+\d+|SCENE\b.*)\2(?=[ \t|｜]|$)/iu, '$1$3')
      .match(sceneHeading);
    if (heading) {
      flushBlock();
      const [range = '', ...titleParts] = (heading[2] ?? '').split(/[|｜]/u);
      // 구간을 빼고 제목만 적은 장면도 앞 장면에 합치지 않는다.
      const timeLike = /\d\s*:|[~∼～]/u.test(range);
      const titleOnly = !titleParts.length && !!range.trim() && !timeLike;
      const title = (titleOnly ? range : titleParts.length ? titleParts.join('|') : heading[3])?.trim();
      const scene: Scene = {
        number: heading[1], range: titleOnly ? '' : range.trim(), ...(title ? { title } : {}),
        durationMs: null, narration: '', video: '', emphasis: '', effects: '', readingSeconds: 0, warnings: [],
      };
      const interval = readInterval(scene.range);
      hasTimeHeading ||= heading[2] !== undefined && (!range.trim() || timeLike);
      if (interval) {
        if (interval.end - interval.start > 60000) scene.warnings.push('장면 길이를 60초 이하로 조정하세요.');
        scene.durationMs = interval.end - interval.start;
        timed.push({ ...interval, scene });
      } else scene.warnings.push('장면 시간 범위가 없거나 올바르지 않습니다.');
      const number = scene.number.replace(/^0+(?=\d)/u, '');
      numbers.set(number, (numbers.get(number) ?? 0) + 1);
      outline.scenes.push(scene);
      current = scene;
      sceneDepth = depth;
      continue;
    }

    const labeled = readLabel(headingText);
    if (labeled) {
      const { field, value } = labeled;
      if (field === 'titles' || field === 'guidance') current = undefined;
      else if (!current) {
        // 공통 지침 속 ‘내레이션: …’ 등은 장면의 낭독문이 아니다.
        if (storeBlock) block.push(line + newline);
        continue;
      }
      flushBlock();
      const scene = current;
      if (field === 'titles') storeBlock = value => {
        for (const line of value.split(/\r\n|\r|\n/u)) {
          const title = line.trim().replace(/^(?:[-+*]|\d+[.)])[ \t]+/u, '').replace(/^(\*\*|__)(.+)\1$/u, '$2').trim();
          if (title) outline.titles.push(title);
        }
      };
      else if (field === 'guidance') storeBlock = value => {
        outline.guidance += (outline.guidance ? '\n' : '') + value;
      };
      else if (scene) storeBlock = value => {
        scene[field] += (scene[field] ? '\n' : '') + value;
      };
      if (storeBlock) {
        hasOutlineLabels = true;
        block.push(value + newline);
      }
    } else if (rule.test(line) || isHeading) {
      flushBlock();
      if (isHeading && (!sceneDepth || depth <= sceneDepth)) current = undefined;
    } else if (storeBlock) block.push(line + newline);
    else if (current && line.trim()) hasUnlabeledProse = true;
  }
  flushBlock();
  if (!outline.scenes.length || (!hasOutlineLabels && (!hasTimeHeading || hasUnlabeledProse))) return null;

  for (const scene of outline.scenes) {
    const number = scene.number.replace(/^0+(?=\d)/u, '');
    if ((numbers.get(number) ?? 0) > 1) scene.warnings.push('장면 번호가 중복됩니다.');
    if (!scene.narration) scene.warnings.push('내레이션이 없습니다.');
    scene.readingSeconds = estimateReading(scene.narration);
  }

  // A range overlaps an earlier range that extends past its start, or a later range that starts before it ends.
  timed.sort((left, right) => left.start - right.start);
  let previousEnd = 0;
  for (const [index, { start, end, scene }] of timed.entries()) {
    const nextStart = timed[index + 1]?.start ?? Infinity;
    if (start < previousEnd || nextStart < end) scene.warnings.push('다른 장면과 시간 범위가 겹칩니다.');
    previousEnd = Math.max(previousEnd, end);
  }
  return outline;
}
