// node workers/render/scripts/thumbnail-candidates.mjs 완성본.mp4 출력폴더
import {spawnSync} from 'node:child_process';
import {mkdirSync, mkdtempSync, readdirSync, rmSync, statSync} from 'node:fs';
import {join, resolve} from 'node:path';

function run(tool, args, cwd) {
  const result = spawnSync(tool, args, {cwd, encoding: 'utf8', timeout: 60_000, maxBuffer: 8 * 1024 * 1024});
  if (result.error) throw result.error;
  // ffprobe는 손상된 패킷 오류를 출력하고도 성공 코드로 끝날 수 있다.
  if (result.status !== 0 || result.stderr.trim()) {
    throw new Error(`${tool}: ${result.stderr.trim() || result.signal || result.status}`);
  }
  return result.stdout;
}

function extract(source, root) {
  if (!statSync(source).isFile()) throw new Error('로컬 완성 영상 파일이 필요합니다.');
  // 완성 MP4만 읽는다. 재생 목록과 외부 프로토콜은 열지 않는다.
  const input = ['-protocol_whitelist', 'file', '-f', 'mov', '-i', source];
  const {streams, frames = []} = JSON.parse(run('ffprobe', [
    '-v', 'error', '-select_streams', 'V:0', '-show_entries',
    'stream=index:frame=best_effort_timestamp_time', '-of', 'json', ...input,
  ]));
  if (!streams.length) throw new Error('비디오 트랙이 없습니다.');
  // 편집 목록이 있는 MP4의 nb_frames에는 재생 구간 밖의 프레임도 포함된다.
  const frameCount = frames.length;
  if (frameCount < 3) throw new Error('최소 3프레임이 필요합니다.');

  // 평균 fps로 시간을 추정하지 않고 표시 순서의 사분위 프레임과 실제 PTS를 짝짓는다.
  const candidates = [1, 2, 3].map(i => {
    const frameIndex = Math.floor(frameCount * i / 4);
    const timeSeconds = Number(frames[frameIndex].best_effort_timestamp_time);
    if (!Number.isFinite(timeSeconds)) throw new Error('프레임 표시 시각을 확인할 수 없습니다.');
    return {frameIndex, timeSeconds, file: `candidate-${i}.png`};
  });

  mkdirSync(root, {recursive: true});
  const directory = mkdtempSync(join(root, 'run-'));
  try {
    const select = candidates.map(({frameIndex}) => `eq(n,${frameIndex})`).join('+');
    run('ffmpeg', [
      '-nostdin', '-v', 'error', '-xerror', '-n', ...input, '-map', '0:V:0', '-an',
      '-vf', `select='${select}'`, '-fps_mode', 'passthrough', '-threads', '1', 'candidate-%d.png',
    ], directory);
    if (readdirSync(directory).length !== 3 ||
        candidates.some(({file}) => !statSync(join(directory, file)).size)) {
      throw new Error('후보 프레임 세 장을 추출하지 못했습니다.');
    }
    return {directory, frameCount, candidates};
  } catch (error) {
    rmSync(directory, {recursive: true, force: true});
    throw error;
  }
}

try {
  if (process.argv.length !== 4) throw new Error('사용법: node thumbnail-candidates.mjs INPUT.mp4 OUTPUT_ROOT');
  console.log(JSON.stringify(extract(resolve(process.argv[2]), resolve(process.argv[3])), null, 2));
} catch (error) {
  console.error(error.message);
  process.exitCode = 1;
}
