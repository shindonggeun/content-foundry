import assert from 'node:assert/strict';
import {extname, resolve} from 'node:path';
import {measureLoudness, MIN_MEASURABLE_MS} from '../src/audio-levels.ts';
import {demuxers} from '../src/render-inputs.ts';
import {probeFile} from '../src/render-tools.ts';

// 음악을 등록할 때 적을 값을 잰다: npm run measure-audio -- <파일>
const [file] = process.argv.slice(2);
assert(file && /\.(wav|mp3|m4a)$/.test(file), 'Usage: npm run measure-audio -- <file.wav|file.mp3|file.m4a>');
// npm 은 package.json 이 있는 폴더에서 실행하므로 명령을 친 폴더를 기준으로 찾는다.
const path = resolve(process.env.INIT_CWD ?? '', file);
const format = demuxers[extname(path)];
const {streams, format: {duration}} = await probeFile(path, format);
const stream = streams.find(({codec_type: type}) => type === 'audio');
assert(stream, `${file} has no audio`);
// 타임라인의 durationMs 처럼 올린다. 소수 오차로 1ms 가 더해지지 않게 마이크로초에서 먼저 반올림한다.
const durationMs = Math.ceil(Math.round(Number(stream.duration ?? duration) * 1_000_000) / 1_000);
const {loudnessLufs, truePeakDbtp} = await measureLoudness(path, format);
// 음악 크기를 실제보다 작게 적으면 음성이 묻히므로 올림한다. 잴 수 없는 값은 null 로 둔다.
console.log(JSON.stringify({
  durationMs, loudnessLufs: durationMs < MIN_MEASURABLE_MS ? null : Math.ceil(loudnessLufs), truePeakDbtp,
}));
