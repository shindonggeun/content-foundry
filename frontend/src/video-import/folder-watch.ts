import { findFormat, rejectionOf } from '@/files/formats';
import { sha256Hex } from '@/files/hash';

export type VideoFolder = {
  name: string;
  queryPermission(): Promise<PermissionState>;
  values(): AsyncIterable<Pick<FileSystemFileHandle, 'kind' | 'name' | 'getFile'> | { kind: 'directory' }>;
};

type Observation = { size: number; modified: number; samples: number };
const stableSamples = 3;

function unchanged(file: File, prior: Observation) {
  return file.size === prior.size && file.lastModified === prior.modified;
}

export function rejectedFile(file: File): string | null {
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
    for await (const entry of folder.values()) {
      signal.throwIfAborted();
      if (entry.kind !== 'file' || !/\.mp4$/i.test(entry.name)) continue;
      const prior = this.previous?.get(entry.name);
      try {
        const file = await entry.getFile();
        signal.throwIfAborted();
        if (rejectedFile(file)) continue;
        // null은 처음부터 잠겨 있던 파일, 0은 기존 파일 또는 이미 처리한 버전이다.
        let samples = 1;
        if (!this.previous || prior === null) samples = 0;
        else if (prior && unchanged(file, prior)) samples = prior.samples === 0 ? 0 : prior.samples + 1;
        const observation = { size: file.size, modified: file.lastModified, samples };
        current.set(entry.name, observation);
        if (!samples) continue;
        if (samples < stableSamples) {
          waiting = true;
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
    return { files: [...found.values()], waiting };
  }
}
