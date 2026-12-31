import { findFormat, rejectionOf } from '@/files/formats';
import { sha256Hex } from '@/files/hash';

export type VideoFolder = {
  name: string;
  queryPermission(): Promise<PermissionState>;
  values(): AsyncIterable<Pick<FileSystemFileHandle, 'kind' | 'name' | 'getFile'> | { kind: 'directory' }>;
};

type Observation = { size: number; modified: number; samples: number; manual?: boolean };
const stableSamples = 3;

function unchanged(file: File, prior: Observation) {
  return file.size === prior.size && file.lastModified === prior.modified;
}

type Box = { type: string; start: number; end: number };

// 본문은 건너뛰고 길이가 명시된 일반 박스만 따라간다. 비정상 파일의 읽기 횟수도 제한한다.
async function boxes(file: File, signal: AbortSignal, start = 0, end = file.size): Promise<Box[]> {
  const result: Box[] = [];
  while (start < end) {
    if (end - start < 8 || result.length >= 256) return [];
    const header = new Uint8Array(await file.slice(start, start + 8).arrayBuffer());
    signal.throwIfAborted();
    if (header.length !== 8) return [];
    const size = new DataView(header.buffer).getUint32(0);
    const type = String.fromCharCode(...header.subarray(4));
    if (size < 8 || size > end - start || (size === 8 && type !== 'free')) return [];
    result.push({ type, start, end: start + size });
    start += size;
  }
  return result;
}

// 일반 MP4의 각 트랙에 기록된 샘플 크기를 합산한다. 지원하지 않는 색인은 직접 선택에 맡긴다.
async function sampleBytes(file: File, signal: AbortSignal, track: Box) {
  let parent = track;
  for (const type of ['mdia', 'minf', 'stbl', 'stsz']) {
    const children = await boxes(file, signal, parent.start + 8, parent.end);
    const child = children.find(box => box.type === type);
    if (!child) return null;
    parent = child;
  }
  const size = parent.end - parent.start;
  if (size < 20 || size > 1024 * 1024) return null;
  const table = new DataView(await file.slice(parent.start, parent.end).arrayBuffer());
  signal.throwIfAborted();
  if (table.byteLength !== size) return null;
  const fixed = table.getUint32(12);
  const count = table.getUint32(16);
  if (!count) return null;
  if (fixed) return size === 20 ? fixed * count : null;
  if (size !== 20 + 4 * count) return null;
  let bytes = 0;
  for (let i = 20; i < size; i += 4) bytes += table.getUint32(i);
  return bytes;
}

// 관찰 시간이 길어도 쓰기 종료를 보장하지 않는다. 끝에 색인이 기록된 형식만 자동 제안한다.
async function hasFinalIndex(file: File, signal: AbortSignal) {
  const top = await boxes(file, signal);
  const last = top.at(-1);
  const movies = top.filter(box => box.type === 'moov');
  if (top[0]?.type !== 'ftyp' || !last || movies.length !== 1 || !top.some(box => box.type === 'mdat')) return false;
  const movie = movies[0];
  const children = await boxes(file, signal, movie.start + 8, movie.end);
  const tracks = children.filter(box => box.type === 'trak');
  if (!children.some(box => box.type === 'mvhd') || !tracks.length || tracks.length > 8) return false;

  const fragmented = top.some(box => box.type === 'moof');
  if (!fragmented) {
    if (last !== movie || children.some(box => box.type === 'mvex')) return false;
    let remaining = top.reduce((sum, box) => box.type === 'mdat' ? sum + box.end - box.start - 8 : sum, 0);
    for (const track of tracks) {
      const bytes = await sampleBytes(file, signal, track);
      if (!bytes || bytes > remaining) return false;
      remaining -= bytes;
    }
    return remaining === 0;
  }

  // 분할 MP4는 중간 조각도 재생될 수 있어 마지막 mfra와 그 길이를 가리키는 mfro를 확인한다.
  if (last.type !== 'mfra' || !children.some(box => box.type === 'mvex')) return false;
  const index = await boxes(file, signal, last.start + 8, last.end);
  const footer = index.at(-1);
  if (!index.some(box => box.type === 'tfra') || footer?.type !== 'mfro' || footer.end - footer.start !== 16) return false;
  const length = await file.slice(-4).arrayBuffer();
  signal.throwIfAborted();
  return length.byteLength === 4 && new DataView(length).getUint32(0) === last.end - last.start;
}

export function rejectedFile(file: File): string | null {
  if (file.type === 'video/quicktime' || /\.mov$/i.test(file.name)) {
    return 'MOV는 받지 않습니다. 원본 MP4를 고르거나 편집기에서 MP4로 내보내세요.';
  }
  const format = findFormat(file);
  return format?.kind === 'VIDEO' && (!file.type || file.type === 'video/mp4') ? rejectionOf(file, format) : 'MP4 영상 파일을 선택하세요.';
}

async function checkPermission(folder: VideoFolder, signal: AbortSignal) {
  signal.throwIfAborted();
  if (await folder.queryPermission() !== 'granted') throw new DOMException('', 'NotAllowedError');
  signal.throwIfAborted();
}

/** 최초 목록은 기준점으로만 쓴다. 폴더 핸들과 파일 이름은 이 화면 밖에 저장하지 않는다. */
export class FolderWatch {
  private previous?: Map<string, Observation | null>;
  private hashes = new Set<string>();

  async scan(folder: VideoFolder, signal: AbortSignal) {
    await checkPermission(folder, signal);
    const current = new Map<string, Observation | null>();
    const found = new Map<string, File>();
    let waiting = false;
    let manual = false;
    for await (const entry of folder.values()) {
      signal.throwIfAborted();
      if (entry.kind !== 'file' || !/\.mp4$/i.test(entry.name)) continue;
      const prior = this.previous?.get(entry.name);
      try {
        const file = await entry.getFile();
        signal.throwIfAborted();
        if (rejectedFile(file)) continue;
        if (prior?.manual && unchanged(file, prior)) {
          current.set(entry.name, prior);
          manual = true;
          continue;
        }
        // null은 처음부터 잠겨 있던 파일, 0은 기존 파일 또는 이미 처리한 버전이다.
        let samples = 1;
        if (!this.previous || prior === null) samples = 0;
        else if (prior && unchanged(file, prior)) samples = prior.samples === 0 ? 0 : prior.samples + 1;
        const observation: Observation = { size: file.size, modified: file.lastModified, samples };
        current.set(entry.name, observation);
        if (!samples) continue;
        if (samples < stableSamples) {
          waiting = true;
          continue;
        }
        if (!await hasFinalIndex(file, signal)) {
          observation.manual = true;
          manual = true;
          continue;
        }
        const hash = await sha256Hex(file, () => {}, signal);
        signal.throwIfAborted();
        if (!unchanged(await entry.getFile(), observation)) {
          current.delete(entry.name);
          waiting = true;
          continue;
        }
        observation.samples = 0;
        if (!this.hashes.has(hash) && !found.has(hash)) found.set(hash, file);
      } catch (error) {
        signal.throwIfAborted();
        // 다운로드 중 교체되거나 잠긴 파일은 다음 검사에서 다시 관찰한다.
        if (!(error instanceof DOMException && ['NotFoundError', 'NotReadableError'].includes(error.name))) throw error;
        if (!this.previous || prior === null) current.set(entry.name, null);
        else if (prior?.samples === 0) current.set(entry.name, prior);
        else current.delete(entry.name);
        waiting = true;
      }
    }
    await checkPermission(folder, signal);
    this.previous = current;
    for (const hash of found.keys()) this.hashes.add(hash);
    return { files: [...found.values()], waiting, manual };
  }
}
