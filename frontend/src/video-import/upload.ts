import {
  ApiError, completeAssetUpload, createAssetUpload, getAsset, listChannelAssets, newKey, putAssetContent,
  type Asset,
} from '@/api/client';
import { UUID } from '@/components/asset-view';
import { sha256Hex } from '@/files/hash';

type Slot = { key: string; assetId?: string };

export async function knownVideos(channelId: string, signal: AbortSignal) {
  const videos = new Map<string, Asset>();
  let cursor: string | null = null;
  do {
    const page = await listChannelAssets(channelId, { kind: 'VIDEO', cursor }, signal);
    for (const asset of page.items) {
      if (asset.channelId !== channelId || asset.status !== 'READY') throw new ApiError(404, null);
      if (!videos.has(asset.sha256)) videos.set(asset.sha256, asset);
    }
    cursor = page.nextCursor;
  } while (cursor !== null);
  return videos;
}

/** 서버는 같은 해시를 막지 않는다. 여러 탭이 같은 파일을 올리지 않게 채널마다 한 탭씩 조회하고 올린다. */
async function inTurn<T>(channelId: string, signal: AbortSignal, run: () => Promise<T>): Promise<T> {
  return navigator.locks ? navigator.locks.request(`video-upload:${channelId}`, { signal }, run) : run();
}

/** 한 대본에서만 유지한다. 응답을 잃으면 같은 접수 키와 임시 파일 상태에서 이어간다. */
export class VideoUploads {
  private slots = new Map<string, Slot>();

  /** videos에 없으면 차례를 얻은 뒤 서버 목록을 다시 확인하고 올린다. */
  async prepare(
    file: File, durationMs: number, channelId: string, videos: Map<string, Asset>,
    csrf: () => string, signal: AbortSignal,
  ) {
    const hash = await sha256Hex(file, () => {}, signal);
    const check = (asset: Asset) => {
      if (!UUID.test(asset.assetId) || asset.channelId !== channelId || asset.sha256 !== hash ||
          asset.sizeBytes !== file.size || asset.kind !== 'VIDEO' || asset.mediaType !== 'video/mp4') {
        throw new ApiError(404, null);
      }
      return asset;
    };
    const ready = videos.get(hash);
    if (ready) return check(ready);

    return inTurn(channelId, signal, async () => {
      const known = (await knownVideos(channelId, signal)).get(hash);
      const asset = known ? check(known) : await this.send(file, hash, durationMs, channelId, check, csrf, signal);
      videos.set(hash, asset);
      return asset;
    });
  }

  private async send(
    file: File, hash: string, durationMs: number, channelId: string,
    check: (asset: Asset) => Asset, csrf: () => string, signal: AbortSignal,
  ) {
    const key = channelId + ':' + hash;
    let slot = this.slots.get(key);
    let asset: Asset | null = null;
    if (slot?.assetId) {
      try {
        asset = check(await getAsset(slot.assetId, signal));
      } catch (error) {
        // 올린 뒤 파일 화면에서 지웠다. 같은 접수 키는 지운 파일을 돌려주므로 새로 접수한다.
        if (!(error instanceof ApiError) || error.code !== 'RESOURCE_NOT_FOUND') throw error;
        slot = undefined;
      }
    }
    if (asset && asset.assetId !== slot?.assetId) throw new ApiError(404, null);
    if (!slot || asset?.status === 'EXPIRED') {
      slot = { key: newKey() };
      this.slots.set(key, slot);
    }
    if (!asset || asset.status === 'EXPIRED') {
      asset = check(await createAssetUpload({
        channelId, sha256: hash, sizeBytes: file.size, durationMs, kind: 'VIDEO',
        mediaType: 'video/mp4', sourceNote: '장면 영상 직접 가져오기',
      }, csrf(), slot.key, signal));
      slot.assetId = asset.assetId;
    }
    // uploaded는 임시 본문 전송 여부다. 연결 가능 여부는 READY로 판단한다.
    if (asset.status === 'PENDING') {
      try {
        if (!asset.uploaded) await putAssetContent(asset.assetId, file, csrf(), () => {}, signal);
        asset = check(await completeAssetUpload(asset.assetId, csrf(), signal));
      } catch (error) {
        if (error instanceof ApiError && error.code === 'ASSET_STATE_CONFLICT') this.slots.delete(key);
        throw error;
      }
    }
    if (asset.status !== 'READY' || asset.assetId !== slot.assetId) {
      throw new ApiError(409, null);
    }
    return asset;
  }
}
