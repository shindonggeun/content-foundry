import type { ApiError, Asset } from '@/api/client';

export function localTime(instant: string): string {
  const date = new Date(instant);
  return Number.isNaN(date.getTime())
    ? instant
    : date.toLocaleString('ko-KR', { dateStyle: 'medium', timeStyle: 'short' });
}

export function fileSize(bytes: number): string {
  if (bytes < 1024) return `${bytes}B`;
  let [value, unit] = [bytes / 1024, 'KiB'];
  if (value >= 1024) [value, unit] = [value / 1024, 'MiB'];
  if (value >= 1024) [value, unit] = [value / 1024, 'GiB'];
  return `${value.toLocaleString('ko-KR', { maximumFractionDigits: 1 })}${unit}`;
}

export const RIGHTS: Record<Asset['rightsStatus'], string> = {
  REVIEW_REQUIRED: '이용 권리 확인 안 됨',
  CLEARED: '이용 권리 확인됨',
  NOT_PUBLISHABLE: '공개할 수 없음',
};

export function Rights({ status }: { status: Asset['rightsStatus'] }) {
  const style = status === 'CLEARED' ? 'border-line' : 'border-2 border-danger font-semibold text-danger';
  return <span className={`inline-block rounded border px-2 py-0.5 text-sm ${style}`}>{RIGHTS[status]}</span>;
}

/** 저장소가 꺼진 것과 동시 전송 한도가 찬 것이 같은 503 이라 둘 다 안내한다. */
export function StorageHint({ error }: { error: ApiError }) {
  return error.code === 'STORAGE_UNAVAILABLE' ? (
    <p>잠시 뒤 다시 시도하세요. 계속되면 저장소 설정을 확인하세요.</p>
  ) : null;
}
