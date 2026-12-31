// Kotlin worker 가 부른다. 목소리의 음량만 재면 --voices, 렌더하면 --tabs 를 준다.
//   node scripts/render-job.mjs <작업 폴더> --voices | --tabs <수>
// 폴더의 구성, 종료 코드와 결과 파일은 docs/media-and-publication.md 의 "Kotlin 과 렌더 실행기" 에 있다.
import assert from 'node:assert/strict';
import {existsSync} from 'node:fs';
import {readFile, writeFile} from 'node:fs/promises';
import {isAbsolute, join} from 'node:path';
import {parseArgs} from 'node:util';
import {measureVoices, RenderRejectedError, renderTimeline, withRenderSession} from '../src/render-timeline.ts';

const REJECTED = 3;

// 기본 신호 처리는 exit 이벤트 없이 끝나 Chromium 이 남는다. 부모가 강제로 죽으면 신호 대신 stdin 이 닫힌다.
process.on('SIGTERM', () => process.exit(143));
for (const event of ['end', 'close', 'error']) process.stdin.on(event, () => process.exit(1));
process.stdin.resume();

const {positionals, values} = parseArgs({allowPositionals: true, options: {tabs: {type: 'string'}, voices: {type: 'boolean'}}});
const [jobDir] = positionals;
const tabs = Number(values.tabs);
assert(positionals.length === 1 && isAbsolute(jobDir), 'Expected one absolute job folder');
assert(values.voices ? values.tabs === undefined : Number.isSafeInteger(tabs) && tabs > 0,
  'Expected --voices or --tabs with a positive whole number');

const pathOf = (name) => join(jobDir, name);
const optional = (name) => (existsSync(pathOf(name)) ? pathOf(name) : undefined);

async function measure() {
  const voices = await measureVoices(pathOf('out'), {timelineJson: await readFile(pathOf('timeline.json'), 'utf8'), inputDir: pathOf('input')});
  await writeFile(pathOf('out/voices.json'), JSON.stringify(voices));
}

async function render() {
  const soundPlan = optional('sound-plan.json');
  const request = {
    timelineJson: await readFile(pathOf('timeline.json'), 'utf8'),
    ...(soundPlan && {soundPlan: JSON.parse(await readFile(soundPlan, 'utf8'))}),
    inputDir: pathOf('input'), name: 'video', existing: optional('existing.mp4'), tabs,
  };
  await withRenderSession(pathOf('out'), (session) => renderTimeline(session, request));
}

try {
  await (values.voices ? measure() : render());
  process.exit(0);
} catch (error) {
  if (error instanceof RenderRejectedError) {
    // 문장에는 대본 문구가 섞일 수 있어 reason 에만 둔다
    const problems = error.problems.map(({code, sceneNo, shortLu}) => ({code, sceneNo, shortLu}));
    await writeFile(pathOf('out/failure.json'), JSON.stringify({stage: error.stage, reason: error.message, problems}));
    process.exit(REJECTED);
  }
  console.error(error);
  process.exit(1);
}
