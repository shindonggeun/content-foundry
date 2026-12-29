import { sha256 } from '@noble/hashes/sha2.js';
import { bytesToHex } from '@noble/hashes/utils.js';

const CHUNK_BYTES = 1024 * 1024;

/** crypto.subtle 은 HTTPS 나 localhost 에만 있고 파일 전체를 메모리에 올려야 한다. 나눠 읽어 폰에서도 멈추지 않게 한다. */
export async function sha256Hex(
  file: File,
  onProgress: (readBytes: number) => void,
  signal: AbortSignal,
): Promise<string> {
  const hash = sha256.create();
  for (let start = 0; start < file.size; start += CHUNK_BYTES) {
    const chunk = await file.slice(start, start + CHUNK_BYTES).arrayBuffer();
    signal.throwIfAborted();
    hash.update(new Uint8Array(chunk));
    onProgress(start + chunk.byteLength);
  }
  return bytesToHex(hash.digest());
}
