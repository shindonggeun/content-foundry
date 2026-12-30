import { expect, it, vi } from 'vitest';
import { FolderWatch, type VideoFolder } from '@/video-import/folder-watch';

const video = (name: string, bytes = 'abc', lastModified = 1, type = 'video/mp4') =>
  new File([bytes], name, { type, lastModified });

function fixture() {
  const files = new Map<string, File>();
  const read = vi.fn(async (name: string) => files.get(name)!);
  const permission = vi.fn(async (): Promise<PermissionState> => 'granted');
  const folder: VideoFolder = {
    name: '영상',
    queryPermission: permission,
    async *values() {
      yield { kind: 'directory' };
      for (const name of files.keys()) yield { kind: 'file', name, getFile: () => read(name) };
    },
  };
  const watch = new FolderWatch();
  const controller = new AbortController();
  const scan = async () => (await watch.scan(folder, controller.signal)).files.map(file => file.name);
  return { files, read, permission, scan, controller };
}

it('기존 영상과 임시 파일, 비영상, 빈 파일은 본문을 읽지 않는다', async () => {
  const { files, read, scan } = fixture();
  const old = video('old.mp4');
  const wrong = video('wrong.mp4', 'text', 1, 'text/plain');
  const oldRead = vi.spyOn(old, 'slice');
  const wrongRead = vi.spyOn(wrong, 'slice');
  files.set(old.name, old);
  await scan();
  for (const file of [video('memo.txt'), video('a.mp4.crdownload'), video('a.part'), wrong, video('empty.mp4', '')]) {
    files.set(file.name, file);
  }
  for (let i = 0; i < 4; i++) expect(await scan()).toEqual([]);
  expect(new Set(read.mock.calls.flat())).toEqual(new Set(['old.mp4', 'wrong.mp4', 'empty.mp4']));
  expect(oldRead).not.toHaveBeenCalled();
  expect(wrongRead).not.toHaveBeenCalled();
});

it('크기와 수정 시각이 각각 바뀌면 연속 세 번의 관찰을 다시 시작한다', async () => {
  const { files, scan } = fixture();
  await scan();
  for (const file of [video('a.MP4', 'a'), video('a.MP4', 'ab'), video('a.MP4', 'ab', 2)]) {
    files.set(file.name, file);
    expect(await scan()).toEqual([]);
    expect(await scan()).toEqual([]);
  }
  expect(await scan()).toEqual(['a.MP4']);
  expect(await scan()).toEqual([]);
});

it('해시 계산 중 바뀌거나 사라진 파일은 안정된 뒤에만 제안한다', async () => {
  const { files, read, scan } = fixture();
  await scan();
  files.set('a.mp4', video('a.mp4'));
  await scan();
  await scan();
  read.mockResolvedValueOnce(video('a.mp4')).mockResolvedValueOnce(video('a.mp4', 'more'));
  expect(await scan()).toEqual([]);
  read.mockRejectedValueOnce(new DOMException('', 'NotFoundError'));
  expect(await scan()).toEqual([]);
  expect(await scan()).toEqual([]);
  expect(await scan()).toEqual([]);
  expect(await scan()).toEqual(['a.mp4']);
});

it('같은 내용은 다른 이름과 다음 검사에서도 한 번만 제안한다', async () => {
  const { files, scan } = fixture();
  await scan();
  files.set('a.mp4', video('a.mp4'));
  files.set('b.mp4', video('b.mp4'));
  files.set('c.mp4', video('c.mp4', 'def'));
  await scan();
  await scan();
  expect(await scan()).toEqual(['a.mp4', 'c.mp4']);
  files.clear();
  files.set('copy.mp4', video('copy.mp4'));
  for (let i = 0; i < 4; i++) expect(await scan()).toEqual([]);
});

it('권한 회수와 화면 이탈 시 감시 결과를 넘기지 않는다', async () => {
  const { files, scan, permission, controller, read } = fixture();
  await scan();
  files.set('a.mp4', video('a.mp4'));
  permission.mockResolvedValueOnce('prompt');
  await expect(scan()).rejects.toMatchObject({ name: 'NotAllowedError' });
  expect(read).not.toHaveBeenCalled();
  read.mockImplementationOnce(async () => {
    controller.abort();
    return video('a.mp4');
  });
  await expect(scan()).rejects.toMatchObject({ name: 'AbortError' });
});

it('감시 시작 때나 도중에 잠긴 기존 영상은 잠금이 풀려도 새로 제안하지 않는다', async () => {
  const { files, read, scan } = fixture();
  files.set('locked.mp4', video('locked.mp4'));
  files.set('old.mp4', video('old.mp4', 'xyz'));
  const locked = new DOMException('', 'NotReadableError');
  read.mockRejectedValueOnce(locked);
  await scan();
  read.mockResolvedValueOnce(files.get('locked.mp4')!).mockRejectedValueOnce(locked);
  for (let i = 0; i < 4; i++) expect(await scan()).toEqual([]);
});
