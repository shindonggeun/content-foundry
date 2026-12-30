// 양쪽이 같은 잘못된 값이어도 통과하지 않도록 원본의 기준값까지 검사한다.
export function compare(source, output) {
  return {
    sourceSize: source.width === 360 && source.height === 640,
    outputSize: output.width === 1080 && output.height === 1920,
    frames: source.frames === 72 && output.frames === source.frames,
    duration: source.durationSeconds === 3 && output.durationSeconds === source.durationSeconds,
    fps: source.fps === '24/1' && output.fps === source.fps,
    sar: source.sar === '1:1' && output.sar === source.sar,
  };
}
