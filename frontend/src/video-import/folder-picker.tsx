import { useEffect, useEffectEvent, useRef, useState, useSyncExternalStore } from 'react';
import { button } from '@/components/styles';
import { FolderWatch, type VideoFolder } from './folder-watch';

type Picker = (options: { mode: 'read'; startIn: 'downloads' }) => Promise<VideoFolder>;
const picker = () => (window as Window & { showDirectoryPicker?: Picker }).showDirectoryPicker;
const subscribe = () => () => {};
const fallback = '폴더를 읽을 수 없습니다. 권한을 확인하고 폴더를 다시 고르거나 영상 파일을 직접 선택하세요.';

type Props = {
  onFiles: (files: File[]) => void;
  onStop: () => void;
  /** 찾았지만 아직 올리지 않은 영상이 있다. */
  pending: boolean;
};

export function FolderPicker({ onFiles, onStop, pending }: Props) {
  const supported = useSyncExternalStore(subscribe, () => typeof picker() === 'function', () => false);
  const chooser = useRef<HTMLButtonElement>(null);
  const [folder, setFolder] = useState<VideoFolder | null>(null);
  const [message, setMessage] = useState('');
  const [choosing, setChoosing] = useState(false);
  const deliver = useEffectEvent(onFiles);

  async function select() {
    const choose = picker();
    if (!choose) return;
    setChoosing(true);
    try {
      const selected = await choose.call(window, { mode: 'read', startIn: 'downloads' });
      setMessage('기존 파일 확인 중…');
      setFolder(selected);
    } catch (error) {
      setMessage(error instanceof DOMException && error.name === 'AbortError' ? '' : fallback);
    } finally {
      setChoosing(false);
    }
  }

  useEffect(() => {
    if (!folder) return;
    const controller = new AbortController();
    const watch = new FolderWatch();
    let timer: number | undefined;
    function stop() {
      controller.abort();
      window.clearTimeout(timer);
    }
    function leave() {
      stop();
      setFolder(null);
      setMessage('');
    }
    async function poll(directory: VideoFolder) {
      try {
        const { files, waiting, manual } = await watch.scan(directory, controller.signal);
        if (controller.signal.aborted) return;
        if (files.length) deliver(files);
        setMessage(manual
          ? '다운로드 완료를 확인할 수 없는 영상이 있습니다. 다운로드가 끝난 뒤 ‘영상 파일 선택’에서 직접 고르세요.'
          : waiting ? '다운로드가 끝났는지 확인 중…' : '새 MP4 영상 확인 중');
        timer = window.setTimeout(() => void poll(directory), 2000);
      } catch {
        if (controller.signal.aborted) return;
        setFolder(null);
        setMessage(fallback);
      }
    }
    void poll(folder);
    window.addEventListener('pagehide', leave);
    return () => {
      stop();
      window.removeEventListener('pagehide', leave);
    };
  }, [folder]);

  if (!supported) return <p className="text-sm text-muted">폴더 감시를 지원하지 않는 브라우저에서는 영상 파일을 직접 선택하세요.</p>;
  return <div className="flex min-w-0 flex-col items-start gap-2">
    <p className="text-sm">다운로드 안에 영상 전용 하위 폴더를 만들어 고르세요. 이 화면이 열려 있는 동안 그 폴더에 새로 저장되는 MP4를 자동으로 올립니다. 장면 연결은 확인한 뒤에 합니다.</p>
    <div className="flex flex-wrap gap-2">
      {folder ? <button type="button" className={button} onClick={() => { setFolder(null); setMessage(''); onStop(); }}>
        폴더 감시 중지
      </button> : <button ref={chooser} type="button" className={button} disabled={choosing} onClick={select}>영상 폴더 선택</button>}
      {!folder && pending && <button type="button" className={button}
        onClick={() => { chooser.current?.focus(); onStop(); }}>자동 업로드 중지</button>}
    </div>
    <p role="status" className="text-sm wrap-anywhere">{folder && <bdi>{folder.name} · </bdi>}{message}</p>
  </div>;
}
