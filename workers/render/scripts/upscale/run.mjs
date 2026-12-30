import {execFileSync} from 'node:child_process';
import {mkdirSync, mkdtempSync, writeFileSync} from 'node:fs';
import {join, resolve} from 'node:path';
import {compare} from './compare.mjs';

function run(tool, args) {
  return execFileSync(tool, args, {encoding: 'utf8', timeout: 60_000});
}

function encode(args, path) {
  run('ffmpeg', [
    '-nostdin', '-v', 'error', '-xerror', '-n', '-filter_threads', '1', '-filter_complex_threads', '1',
    ...args, '-an', '-c:v', 'libx264', '-threads', '2', '-preset', 'veryfast', '-crf', '0',
    '-pix_fmt', 'yuv420p', '-fps_mode', 'passthrough', path,
  ]);
}

function measure(path) {
  const {streams} = JSON.parse(run('ffprobe', [
    '-v', 'error', '-count_frames', '-show_streams', '-of', 'json', path,
  ]));
  const [video] = streams;
  if (streams.length !== 1 || video.codec_type !== 'video') {
    throw new Error('무음 영상 스트림 하나가 필요합니다.');
  }
  return {
    width: video.width, height: video.height, durationSeconds: Number(video.duration),
    frames: Number(video.nb_read_frames), fps: video.avg_frame_rate, sar: video.sample_aspect_ratio,
  };
}

const root = resolve(process.argv[2] ?? 'workers/render/out/upscale');
mkdirSync(root, {recursive: true});
const dir = mkdtempSync(join(root, 'run-'));
const source = join(dir, 'source.mp4');
const output = join(dir, 'scaled.mp4');

// 격자 위에서 회전하며 좌우로 움직이는 표식. 외부 영상, 폰트, 난수 없이 만든다.
const scene = [
  'color=c=0x102338:s=360x640:r=24:d=3,drawgrid=w=20:h=20:t=1:c=0x336075[grid]',
  'color=c=0xFFAD49:s=72x72:r=24:d=3,drawbox=x=6:y=6:w=60:h=60:t=2:c=0x102338,' +
    'drawbox=x=32:y=14:w=8:h=44:t=fill:c=white,rotate=PI*t/3:ow=104:oh=104:c=0x102338[mark]',
  '[grid][mark]overlay=x=128+96*sin(2*PI*t/3):y=268:shortest=1',
].join(';');
encode(['-f', 'lavfi', '-i', scene], source);
const start = performance.now();
encode(['-i', source, '-vf', 'scale=1080:1920'], output);
const scaleAndEncodeMs = Math.round(performance.now() - start);

const before = measure(source);
const after = measure(output);
const checks = compare(before, after);
const passed = Object.values(checks).every(value => value === true);
const report = {
  ffmpeg: run('ffmpeg', ['-version']).split('\n')[0],
  ffprobe: run('ffprobe', ['-version']).split('\n')[0],
  before, after, scaleAndEncodeMs, checks, passed,
};
const json = JSON.stringify(report, null, 2);
writeFileSync(join(dir, 'report.json'), json + '\n');
console.log(dir);
console.log(json);
if (!passed) {
  process.exitCode = 1;
} else {
  // 왼쪽은 원본 픽셀 확인용 최근접 확대, 오른쪽은 실제 출력의 같은 영역이다.
  encode(['-i', source, '-i', output, '-filter_complex',
    '[0:v]crop=320:160:20:240,scale=960:480:flags=neighbor[left];' +
    '[1:v]crop=960:480:60:720[right];[left][right]hstack=shortest=1',
  ], join(dir, 'comparison.mp4'));
}
