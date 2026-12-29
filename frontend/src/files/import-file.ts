import {
  ApiError,
  completeAssetUpload,
  createAssetUpload,
  getAsset,
  newKey,
  putAssetContent,
  type Asset,
  type AssetUploadCreate,
  type Channel,
} from '@/api/client';
import { sha256Hex } from './hash';

export type Step = 'waiting' | 'hashing' | 'checking' | 'creating' | 'uploading' | 'completing' | 'done';

export type ImportItem = {
  id: string;
  file: File;
  channel: Pick<Channel, 'channelId' | 'slug'>;
  upload: Omit<AssetUploadCreate, 'channelId' | 'sizeBytes' | 'sha256'>;
  /** 실패하면 멈춘 단계가 남는다. */
  step: Step;
  failed: boolean;
  /** 파일을 읽지 못한 실패는 null 이다. */
  error: ApiError | null;
  /** hashing 에서는 읽은 양, uploading 에서는 올린 양 */
  doneBytes: number;
  sha256: string | null;
  asset: Asset | null;
  /** 접수 응답을 잃어도 같은 자리를 받도록 다시 시도할 때도 같은 값을 쓴다. */
  idempotencyKey: string;
};

/** API 는 확정에 10분까지 쓴다. */
const COMPLETE_TIMEOUT_MS = 11 * 60_000;
const CHECK_INTERVAL_MS = 3000;
const CHECK_LIMIT = 40;

/** 해시, 접수, 올리기, 확정을 차례로 한다. 앞에서 끝낸 단계는 건너뛰므로 다시 시도할 때도 이 함수를 쓴다. */
export async function importFile(
  item: ImportItem,
  /** 올리는 사이 바뀔 수 있어 요청마다 읽는다. */
  csrfToken: () => string,
  update: (change: Partial<ImportItem>) => void,
  signal: AbortSignal,
): Promise<void> {
  const { file, channel, upload, error } = item;
  let { sha256, asset, idempotencyKey } = item;
  const onProgress = (doneBytes: number) => update({ doneBytes });

  if (!sha256) {
    update({ step: 'hashing', doneBytes: 0 });
    sha256 = await sha256Hex(file, onProgress, signal);
    update({ sha256 });
  }

  if (asset) {
    // 앞에서 응답만 잃었을 수 있다. 다시 보내기 전에 서버의 상태를 본다
    update({ step: 'checking' });
    asset = await getAsset(asset.assetId, signal);
    // 409 로 거절된 자리는 기한이 지났거나 올린 파일이 손상된 것이라, 이어서 해도 다시 거절된다
    if (asset.status === 'EXPIRED' || (asset.status === 'PENDING' && error?.code === 'ASSET_STATE_CONFLICT')) {
      asset = null;
      idempotencyKey = newKey();
      update({ asset, idempotencyKey });
    }
  }

  if (!asset) {
    update({ step: 'creating' });
    const body = { ...upload, channelId: channel.channelId, sizeBytes: file.size, sha256 };
    asset = await createAssetUpload(body, csrfToken(), idempotencyKey, signal);
    update({ asset });
  }

  if (asset.status !== 'READY') {
    if (!asset.uploaded) {
      update({ step: 'uploading', doneBytes: 0 });
      await putAssetContent(asset.assetId, file, csrfToken(), onProgress, signal);
    }
    update({ step: 'completing' });
    asset = await complete(asset.assetId, csrfToken(), signal);
  }
  update({ step: 'done', asset });
}

/** READY 를 확인해야만 돌아온다. */
async function complete(assetId: string, csrfToken: string, signal: AbortSignal): Promise<Asset> {
  let lost = new ApiError(null, null);
  // AbortSignal.any 는 Safari 17.4 부터 있다
  const request = new AbortController();
  const stop = () => request.abort();
  signal.addEventListener('abort', stop, { once: true });
  const timer = setTimeout(stop, COMPLETE_TIMEOUT_MS);
  try {
    const asset = await completeAssetUpload(assetId, csrfToken, request.signal);
    if (asset.status === 'READY') return asset;
  } catch (error) {
    lost = unknownOutcome(error);
  } finally {
    clearTimeout(timer);
    signal.removeEventListener('abort', stop);
  }
  // 응답만 잃었고 API 는 확정을 계속하고 있을 수 있다. 다시 보내지 않고 잠시 지켜본다
  for (let count = 0; count < CHECK_LIMIT && !signal.aborted; count++) {
    if (count > 0) await new Promise((resolve) => setTimeout(resolve, CHECK_INTERVAL_MS));
    try {
      const asset = await getAsset(assetId, signal);
      if (asset.status === 'READY') return asset;
      if (asset.status === 'EXPIRED') break;
    } catch (error) {
      // API 가 다시 뜨는 중일 수 있다
      lost = unknownOutcome(error);
    }
  }
  throw lost;
}

/** 서버가 이유를 밝혀 거절했으면 그대로 던진다. */
function unknownOutcome(error: unknown): ApiError {
  if (error instanceof ApiError && error.outcomeUnknown) return error;
  throw error;
}
