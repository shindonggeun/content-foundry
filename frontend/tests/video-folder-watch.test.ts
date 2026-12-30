import { expect, it, vi } from 'vitest';
import { FolderWatch, type VideoFolder } from '@/video-import/folder-watch';

// 작은 ASCII 시험 박스만 사용한다. 크기는 헤더 8바이트를 포함한다.
const uint32 = (value: number) => String.fromCharCode(0, 0, 0, value);
const box = (type: string, payload: string) => uint32(8 + payload.length) + type + payload;
const ftyp = box('ftyp', 'isom0000');
const tracks = (size: number) => {
  const table = box('stsz', uint32(0) + uint32(0) + uint32(1) + uint32(size));
  return box('mvhd', 'head') + box('trak', box('mdia', box('minf', box('stbl', table))));
};
const movie = (data: string) => ftyp + box('free', '') + box('mdat', data) + box('moov', tracks(data.length));
const video = (name: string, bytes = movie('abc'), lastModified = 1, type = 'video/mp4') =>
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
  const poll = () => watch.scan(folder, controller.signal);
  const scan = async () => (await poll()).files.map(file => file.name);
  return { files, read, permission, poll, scan, controller };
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
  for (const file of [video('a.MP4', movie('a')), video('a.MP4', movie('ab')), video('a.MP4', movie('ab'), 2)]) {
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
  read.mockResolvedValueOnce(video('a.mp4')).mockResolvedValueOnce(video('a.mp4', movie('more')));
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
  files.set('c.mp4', video('c.mp4', movie('def')));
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
  files.set('old.mp4', video('old.mp4', movie('xyz')));
  const locked = new DOMException('', 'NotReadableError');
  read.mockRejectedValueOnce(locked);
  await scan();
  read.mockResolvedValueOnce(files.get('locked.mp4')!).mockRejectedValueOnce(locked);
  for (let i = 0; i < 4; i++) expect(await scan()).toEqual([]);
});

it('몇 시간 멈춘 다운로드는 직접 선택을 안내하고 쓰기가 재개되어 끝난 뒤 한 번만 제안한다', async () => {
  vi.useFakeTimers({ toFake: ['Date'] });
  try {
    const { files, poll } = fixture();
    const name = 'paused.mp4';
    const complete = movie('data');
    await poll();
    const partial = video(name, complete.slice(0, -4), Date.now());
    files.set(name, partial);
    const reads = vi.spyOn(partial, 'slice');
    for (const delay of [0, 2000, 2000, 3_600_000, 7_200_000]) {
      vi.advanceTimersByTime(delay);
      const result = await poll();
      expect(result.files).toEqual([]);
      if (delay >= 3_600_000) expect(result.manual).toBe(true);
    }
    const count = reads.mock.calls.length;
    expect(await poll()).toMatchObject({ files: [], manual: true });
    expect(reads).toHaveBeenCalledTimes(count);
    for (const data of [complete.slice(0, -2), complete]) {
      vi.advanceTimersByTime(2000);
      files.set(name, video(name, data, Date.now()));
      expect(await poll()).toMatchObject({ files: [], waiting: true, manual: false });
      expect(await poll()).toMatchObject({ files: [], waiting: true });
    }
    expect((await poll()).files).toEqual([files.get(name)]);
    for (let i = 0; i < 5; i++) {
      vi.advanceTimersByTime(60_000);
      expect(await poll()).toMatchObject({ files: [], manual: false });
    }
  } finally {
    vi.useRealTimers();
  }
});

it('분할 영상은 조각 끝에서 멈추거나 마지막 색인의 길이가 틀리면 제안하지 않는다', async () => {
  const { files, poll } = fixture();
  const fragment = ftyp + box('moov', tracks(0) + box('mvex', 'init')) + box('moof', 'part') + box('mdat', 'data');
  const entries = box('tfra', 'track');
  const index = (size: number) => box('mfra', entries + box('mfro', uint32(0) + uint32(size)));
  const size = index(0).length;
  await poll();
  for (const [i, data] of [fragment, fragment + index(size - 1), fragment + index(size)].entries()) {
    files.set('part.mp4', video('part.mp4', data, i + 1));
    await poll();
    await poll();
    const result = await poll();
    expect(result.manual).toBe(i < 2);
    expect(result.files).toHaveLength(result.manual ? 0 : 1);
  }
});

it('판별할 수 없는 파일이 있어도 다른 완료 파일을 한 번만 제안한다', async () => {
  const { files, poll } = fixture();
  await poll();
  for (const [i, bytes] of ['junk', ftyp + uint32(0) + 'mdatdata', movie('abc') + 'cut',
    ftyp + box('mdat', 'abc') + box('moov', tracks(6)),
    ftyp + box('mdat', 'abc') + box('moov', box('mvhd', 'head') + box('trak', 'data')),
    ftyp + box('moov', tracks(4)) + box('mdat', 'part'), movie('abc').slice(0, -4)].entries()) {
    files.set(i + '.mp4', video(i + '.mp4', bytes));
  }
  files.set('ready.mp4', video('ready.mp4'));
  await poll();
  await poll();
  const result = await poll();
  expect(result.manual).toBe(true);
  expect(result.files.map(file => file.name)).toEqual(['ready.mp4']);
  expect(await poll()).toMatchObject({ manual: true, files: [] });
});
