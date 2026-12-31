import {writeFile} from 'node:fs/promises';
import {Readable} from 'node:stream';
import {crc32, deflateSync} from 'node:zlib';
import {callFf} from '../src/render-tools.ts';

export const SAMPLE_RATE = 48_000;

/** 16비트 모노 WAV. */
export function encodeWav(samples) {
  const wav = Buffer.alloc(44 + samples.length * 2);
  wav.write('RIFF', 0);
  wav.writeUInt32LE(wav.length - 8, 4);
  wav.write('WAVEfmt ', 8);
  wav.writeUInt32LE(16, 16);
  wav.writeUInt16LE(1, 20);
  wav.writeUInt16LE(1, 22);
  wav.writeUInt32LE(SAMPLE_RATE, 24);
  wav.writeUInt32LE(SAMPLE_RATE * 2, 28);
  wav.writeUInt16LE(2, 32);
  wav.writeUInt16LE(16, 34);
  wav.write('data', 36);
  wav.writeUInt32LE(samples.length * 2, 40);
  samples.forEach((value, index) => wav.writeInt16LE(value, 44 + index * 2));
  return wav;
}

function synthesize(durationMs, valueAt) {
  return encodeWav(Int16Array.from(
    {length: durationMs * SAMPLE_RATE / 1_000}, (_, index) => Math.round(valueAt(index / SAMPLE_RATE) * 32_767),
  ));
}

const wave = (hertz, seconds) => Math.sin(2 * Math.PI * hertz * seconds);

/** 글자마다 높낮이가 다른 소리를 내서 말하는 속도와 길이를 흉내 낸다. ambience 는 [clipMs] 내내 깔리는 배경음의 진폭이다. */
export function speechLikeVoice(text, {leadMs = 0, ambience = 0, clipMs} = {}) {
  const letters = [...text.replace(/\s/g, '')];
  const letterMs = 130;
  const durationMs = letters.length * letterMs;
  const wav = synthesize(clipMs ?? durationMs, (clipSeconds) => {
    const noise = ambience * wave(330, clipSeconds);
    const seconds = clipSeconds - leadMs / 1_000;
    if (seconds < 0 || seconds * 1_000 >= durationMs) return noise;
    const index = Math.min(letters.length - 1, Math.floor(seconds * 1_000 / letterMs));
    const progress = seconds * 1_000 / letterMs - index;
    const pitch = 150 + letters[index].codePointAt(0) % 60 - 40 * index / letters.length;
    const envelope = Math.sin(Math.PI * Math.min(1, progress / 0.85)) ** 0.6;
    return noise + envelope * (0.22 * wave(pitch, seconds) + 0.12 * wave(pitch * 3, seconds) + 0.06 * wave(pitch * 6, seconds));
  });
  return {wav, durationMs};
}

/** 2.5초마다 바뀌는 네 화음. */
export function chordMusic(durationMs) {
  const chords = [[262, 330, 392], [220, 262, 330], [175, 220, 262], [196, 247, 294]];
  const chordSeconds = 2.5;
  return synthesize(durationMs, (seconds) => {
    const progress = seconds % chordSeconds / chordSeconds;
    const envelope = Math.min(1, progress * 12) * (1 - 0.6 * progress) * Math.min(1, (1 - progress) * 20);
    const chord = chords[Math.floor(seconds / chordSeconds) % chords.length];
    return envelope * chord.reduce((sum, hertz) => sum + 0.18 * wave(hertz, seconds), 0);
  });
}

/** 장면이 바뀔 때 스쳐 가는 바람 소리. */
export function whooshEffect(durationMs) {
  let seed = 1;
  let filtered = 0;
  return synthesize(durationMs, (seconds) => {
    // 난수 대신 정해진 수열을 써서 만들 때마다 같은 파일이 나온다.
    seed = seed * 48_271 % 2_147_483_647;
    const swell = Math.sin(Math.PI * seconds * 1_000 / durationMs) ** 2;
    filtered += (0.02 + 0.3 * swell) * (seed / 1_073_741_824 - 1 - filtered);
    return swell * filtered;
  });
}

/** 강조할 때 한 번 울리는 종소리. */
export function chimeEffect(durationMs) {
  return synthesize(durationMs, (seconds) => {
    const envelope = Math.min(1, seconds * 200) * Math.exp(-9 * seconds) * Math.min(1, (durationMs / 1_000 - seconds) * 50);
    return envelope * (0.5 * wave(1_320, seconds) + 0.25 * wave(2_640, seconds));
  });
}

// 가운데가 0, 화면을 채웠을 때 보이는 가로 끝이 ±1 인 좌표로 도형 안쪽인지 답한다.
const shapes = [
  (x, y) => Math.hypot(x, y) < 0.6,
  (x, y) => Math.max(Math.abs(x), Math.abs(y)) < 0.52,
  (x, y) => y < 0.5 && y > -0.6 && Math.abs(x) < (y + 0.6) * 0.6,
  (x, y) => Math.abs(Math.hypot(x, y) - 0.5) < 0.14,
  (x, y) => Math.abs(x) + Math.abs(y) < 0.7,
  (x, y) => Math.min(Math.abs(x), Math.abs(y)) < 0.18 && Math.max(Math.abs(x), Math.abs(y)) < 0.62,
  (x, y) => Math.hypot(x, y) < 0.42 + 0.18 * Math.cos(5 * Math.atan2(y, x)),
  (x, y) => Math.abs(y) < 0.6 && Math.abs(x) < 0.62 && Math.floor((y + 1) * 5) % 2 === 0,
];
const palettes = [
  [[24, 58, 110], [255, 190, 70]], [[20, 96, 84], [255, 236, 190]], [[110, 40, 74], [255, 160, 140]],
  [[58, 44, 120], [130, 230, 220]], [[140, 72, 24], [255, 226, 120]], [[26, 88, 130], [240, 246, 255]],
  [[92, 28, 36], [255, 204, 92]], [[34, 84, 40], [200, 240, 130]],
];

/** 도형마다 구별되고 격자와 테두리로 움직임이 보이는 그림. */
export function shapePicture(index, width, height) {
  const inside = shapes[index];
  const [base, accent] = palettes[index];
  const unit = Math.min(width, height * 9 / 16) / 2;
  const rows = Buffer.alloc((width * 3 + 1) * height);
  let offset = 0;
  for (let y = 0; y < height; y += 1) {
    offset += 1; // PNG 는 줄마다 필터 번호를 앞에 둔다. 0 은 필터 없음이다.
    const shade = 0.75 + 0.6 * y / height;
    for (let x = 0; x < width; x += 1) {
      const edge = Math.min(x, y, width - 1 - x, height - 1 - y);
      const grid = x % 135 < 4 || y % 135 < 4;
      const color = inside((x - width / 2) / unit, (y - height * 0.42) / unit) || edge < 10 ? accent : base;
      const light = color === accent ? 1 : shade * (grid ? 1.5 : 1);
      for (const channel of color) rows[offset++] = Math.min(255, channel * light);
    }
  }
  const header = Buffer.alloc(13);
  header.writeUInt32BE(width, 0);
  header.writeUInt32BE(height, 4);
  header.set([8, 2, 0, 0, 0], 8);
  return Buffer.concat([
    Buffer.from('\x89PNG\r\n\x1a\n', 'latin1'),
    pngChunk('IHDR', header), pngChunk('IDAT', deflateSync(rows, {level: 1})), pngChunk('IEND', Buffer.alloc(0)),
  ]);
}

function pngChunk(type, data) {
  const body = Buffer.concat([Buffer.from(type, 'latin1'), data]);
  const chunk = Buffer.alloc(body.length + 8);
  chunk.writeUInt32BE(data.length, 0);
  body.copy(chunk, 4);
  chunk.writeUInt32BE(crc32(body), body.length + 4);
  return chunk;
}

/** 물결 위로 해가 지나가는 영상. 소리를 주지 않으면, 원본 소리가 결과에 섞일 때 음량 검사에 걸리도록 최대 음량의 소리를 넣는다. */
export async function sunriseClip(path, durationMs, wav = synthesize(durationMs, (seconds) => wave(440, seconds))) {
  const [width, height, fps] = [540, 960, 30];
  const tonePath = `${path}.wav`;
  await writeFile(tonePath, wav);
  await callFf('ffmpeg', [
    '-v', 'error', '-y',
    // Remotion 에 든 FFmpeg 에는 rawvideo 형식이 없어 프레임 크기를 정한 image2pipe 로 넣는다.
    '-f', 'image2pipe', '-c:v', 'rawvideo', '-pixel_format', 'yuv420p', '-video_size', `${width}x${height}`,
    '-frame_size', String(width * height * 1.5), '-framerate', String(fps), '-i', 'pipe:0',
    '-i', tonePath, '-c:v', 'libx264', '-preset', 'veryfast', '-pix_fmt', 'yuv420p', '-c:a', 'aac', path,
  ], {input: Readable.from(sunriseFrames(width, height, durationMs * fps / 1_000))});
}

function* sunriseFrames(width, height, frames) {
  const chromaAt = width * height;
  const chromaSize = chromaAt / 4;
  const sky = Buffer.alloc(chromaAt * 1.5);
  for (let y = 0; y < height; y += 1) sky.fill(70 + 90 * y / height, y * width, (y + 1) * width);
  sky.fill(150, chromaAt, chromaAt + chromaSize);
  sky.fill(120, chromaAt + chromaSize);
  const radius = 90;
  for (let frame = 0; frame < frames; frame += 1) {
    const image = Buffer.from(sky);
    const paint = (x, y, [luma, blue, red]) => {
      image[y * width + x] = luma;
      const chroma = chromaAt + (y >> 1) * (width / 2) + (x >> 1);
      image[chroma] = blue;
      image[chroma + chromaSize] = red;
    };
    const progress = frame / frames;
    const sunX = Math.round(width * (0.1 + 0.8 * progress));
    const sunY = Math.round(height * (0.45 - 0.3 * Math.sin(Math.PI * progress)));
    for (let y = sunY - radius; y < sunY + radius; y += 1) {
      for (let x = Math.max(0, sunX - radius); x < Math.min(width, sunX + radius); x += 1) {
        if (Math.hypot(x - sunX, y - sunY) < radius) paint(x, y, [215, 60, 165]);
      }
    }
    for (let x = 0; x < width; x += 1) {
      const top = Math.round(height * 0.56 + 26 * Math.sin(x / 60 + frame / 9));
      for (let y = top; y < height; y += 1) paint(x, y, (y - top) % 90 < 12 ? [190, 140, 100] : [96, 160, 90]);
    }
    yield image;
  }
}
