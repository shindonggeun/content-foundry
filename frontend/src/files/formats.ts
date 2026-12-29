import type { AssetUploadCreate } from '@/api/client';

type Kind = AssetUploadCreate['kind'];
export type Format = { kind: Kind; mediaType: string };

export const KIND_NAMES: Record<Kind, string> = { VIDEO: '영상', AUDIO: '음성', IMAGE: '이미지', CAPTION: '자막' };

const MIB = 1024 * 1024;
const MAX_MIB: Record<Kind, number> = { VIDEO: 512, AUDIO: 64, IMAGE: 20, CAPTION: 1 };

const FORMATS: Record<string, Format> = {
  png: { kind: 'IMAGE', mediaType: 'image/png' },
  jpg: { kind: 'IMAGE', mediaType: 'image/jpeg' },
  jpeg: { kind: 'IMAGE', mediaType: 'image/jpeg' },
  webp: { kind: 'IMAGE', mediaType: 'image/webp' },
  mp4: { kind: 'VIDEO', mediaType: 'video/mp4' },
  wav: { kind: 'AUDIO', mediaType: 'audio/wav' },
  mp3: { kind: 'AUDIO', mediaType: 'audio/mpeg' },
  m4a: { kind: 'AUDIO', mediaType: 'audio/mp4' },
  json: { kind: 'CAPTION', mediaType: 'application/json' },
  srt: { kind: 'CAPTION', mediaType: 'application/x-subrip' },
  vtt: { kind: 'CAPTION', mediaType: 'text/vtt' },
};

/** 확장자로 정한다. File.type 은 운영체제마다 다르다. 내용이 형식과 맞는지는 서버가 확인한다. */
export function findFormat({ name }: File): Format | null {
  const extension = /\.([^.]+)$/.exec(name)?.[1].toLowerCase() ?? '';
  return Object.hasOwn(FORMATS, extension) ? FORMATS[extension] : null;
}

/** 올리기 전에 알 수 있는 거절 이유. 큰 파일을 다 보낸 뒤에야 알게 되는 일을 막는다. */
export function rejectionOf(file: File, format: Format | null): string | null {
  if (!format) return '받지 않는 형식입니다. png, jpg, webp, mp4, wav, mp3, m4a, json, srt, vtt 만 받습니다';
  if (file.size === 0) return '빈 파일입니다';
  const max = MAX_MIB[format.kind];
  return file.size > max * MIB ? `${KIND_NAMES[format.kind]} 파일은 ${max}MiB 까지 받습니다` : null;
}

export const isTimed = ({ kind }: Format) => kind === 'VIDEO' || kind === 'AUDIO';

const DURATION_TIMEOUT_MS = 10_000;

/** 영상과 음성의 길이. 이 브라우저가 읽지 못하면 null 이다. */
export async function readDurationMs(file: File, { kind }: Format): Promise<number | null> {
  const media = document.createElement(kind === 'VIDEO' ? 'video' : 'audio');
  const url = URL.createObjectURL(file);
  let timer: ReturnType<typeof setTimeout> | undefined;
  const seconds = await new Promise<number>((resolve) => {
    // 코덱에 따라 metadata 도 오류도 오지 않는 브라우저가 있다
    timer = setTimeout(() => resolve(NaN), DURATION_TIMEOUT_MS);
    media.onloadedmetadata = () => resolve(media.duration);
    media.onerror = () => resolve(NaN);
    media.preload = 'metadata';
    media.src = url;
  });
  clearTimeout(timer);
  media.removeAttribute('src');
  URL.revokeObjectURL(url);
  return Number.isFinite(seconds) && seconds > 0 ? Math.ceil(seconds * 1000) : null;
}
