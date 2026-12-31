import { useQuery } from '@tanstack/react-query';
import { useRef, useState } from 'react';
import { flushSync } from 'react-dom';
import { assetContentPath, checkAssetContent } from '@/api/client';
import { ErrorNotice } from '@/components/error-notice';
import { StorageHint } from '@/components/file-parts';
import { Meta } from '@/components/meta';
import { openFile, seconds } from '@/components/sound-parts';
import { badge, button, dangerBadge, rows } from '@/components/styles';
import { useSession } from '@/session/auth-gate';
import type { Voice } from './first-review-data';
import type { Clip, Clips } from './first-review-scenes';

/** 아직 끝까지 듣지 않은 줄. 음성이 없는 줄은 승인할 수 없는 이유에 따로 온다. */
export const unheardOf = (voices: Voice[], clips: Clips) => voices.filter(({ audio, key }) => audio && !clips[key]?.played);
/** 들은 줄도 재생하지 못하면 다시 듣게 한다. */
const FAILED: Clip = { broken: true, played: false };

const NOTES = {
  REFUSED: '브라우저가 재생을 막았습니다. 다시 누르세요.',
  SKIPPED: '건너뛴 부분이 있어 들은 것으로 세지 않았습니다. 이 줄을 처음부터 끝까지 들으세요.',
  MUTED: '소리가 꺼져 있어 들은 것으로 세지 않았습니다. 소리를 켜고 이 줄을 처음부터 들으세요.',
};
type Run = 'ONE' | 'UNHEARD' | 'ALL';

/**
 * 끝났지만 들은 것으로 셀 수 없는 까닭. 탐색 막대를 끝으로 끌거나 파일을 받다 끊겨도 끝났다고 알려 와, 재생한 구간의 합과 서버가 잰
 * 길이를 견준다. Chromium 은 끝까지 재생하면 합이 길이와 같다. 다른 브라우저의 오차만 봐준다.
 */
function flawOf({ played, duration, muted, volume }: HTMLMediaElement, durationMs: number) {
  const length = durationMs / 1000;
  const slack = Math.min(0.25, length / 4);
  if (!(duration >= length - slack)) return 'CUT';
  let sum = 0;
  for (let at = 0; at < played.length; at++) sum += played.end(at) - played.start(at);
  if (sum < Math.max(duration, length) - slack) return 'SKIPPED';
  return muted || volume === 0 ? 'MUTED' : null;
}

/** 줄을 차례로 들려준다. 사람이 누른 재생기로만 이어서 재생할 수 있는 브라우저가 있어, 줄이 바뀌어도 같은 audio 를 쓴다. */
export function useVoicePlayer(all: Voice[], clips: Clips, onClip: (key: string, clip: Clip) => void) {
  const audio = useRef<HTMLAudioElement>(null);
  const [now, setNow] = useState<{ key: string; run: Run } | null>(null);
  const [note, setNote] = useState<keyof typeof NOTES | null>(null);
  const voices = all.filter((voice) => voice.audio);
  const at = voices.findIndex(({ key }) => key === now?.key);
  const unheard = unheardOf(voices, clips);
  const waiting = unheard.filter(({ key }) => !clips[key]?.broken);
  const onFail = () => onClip(now!.key, FAILED);

  function play(voice: Voice, run: Run) {
    // 멈춘 줄을 이어 들을 때만 그대로 둔다. 같은 파일을 쓰는 다른 줄이면 앞 줄에서 재생한 구간과 위치가 남는다
    const anew = voice.key !== now?.key || run === 'ALL' || clips[voice.key]?.broken;
    flushSync(() => {
      setNow({ key: voice.key, run });
      onClip(voice.key, { broken: false });
    });
    const media = audio.current;
    // 그사이 줄 계획이 바뀌어 없어진 줄이다
    if (!media) return;
    if (anew) media.load();
    media.play().catch(({ name }: DOMException) => {
      if (name === 'NotAllowedError') setNote('REFUSED');
      // 멈추거나 다른 줄로 옮긴 것은 실패가 아니다
      else if (name !== 'AbortError') onClip(voice.key, FAILED);
    });
  }

  return {
    audio, voices, unheard, note, play, onFail, voice: voices[at],
    /** 브라우저의 재생 버튼으로 다시 재생해도 지난 안내를 지운다. */
    onPlay: () => setNote(null),
    start() {
      const next = waiting.find(({ key }) => key === now?.key) ?? waiting[0] ?? unheard[0];
      play(next ?? voices[0]!, next ? 'UNHEARD' : 'ALL');
    },
    onEnded() {
      const media = audio.current!;
      const { key, audio: file } = voices[at]!;
      const flaw = flawOf(media, file!.durationMs);
      if (flaw === 'CUT') return onFail();
      if (flaw && !clips[key]?.played) {
        // 지금까지 재생한 구간을 지운다. 남겨 두면 소리를 켜고 끝만 들어도 들은 것이 된다
        media.load();
        return setNote(flaw);
      }
      onClip(key, { broken: false, played: true });
      const next = now!.run === 'ALL' ? voices[at + 1] : waiting.find((voice) => voices.indexOf(voice) > at) ?? waiting.find((voice) => voice.key !== key);
      if (now!.run !== 'ONE' && next) play(next, now!.run);
    },
  };
}
export type VoicePlayer = ReturnType<typeof useVoicePlayer>;

/** 한 장면에서 앱이 읽는 줄. */
export function VoiceLines({ voices, clips, player }: { voices: Voice[]; clips: Clips; player: VoicePlayer }) {
  if (voices.length === 0) return null;
  return (
    <div className="flex flex-col gap-2 pt-4">
      <h4 className="text-sm text-muted">앱 음성으로 읽는 줄</h4>
      <ol className={rows}>
        {voices.map((voice) => {
          const { lineNo, key, name, audio, displayText, spokenText } = voice;
          const { played, broken } = clips[key] ?? {};
          const same = displayText === spokenText;
          const action = broken ? '다시 열기' : '듣기';
          return (
            <li key={lineNo} id={`line-${lineNo}`} tabIndex={-1} aria-current={player.voice?.key === key || undefined}
              className="flex scroll-mt-4 flex-col gap-2 border-l-4 border-l-transparent py-3 pl-2 aria-current:border-l-accent">
              <dl className="flex flex-col gap-2">
                {[[same ? '자막과 읽는 문구' : '자막', displayText], ...(same ? [] : [['읽는 문구', spokenText]])].map(([term, text]) => (
                  <div key={term}>
                    <dt className="text-sm text-muted">{term}</dt>
                    <dd className="whitespace-pre-wrap">{text}</dd>
                  </div>
                ))}
              </dl>
              {audio ? (
                <div className="flex items-center justify-between gap-3">
                  <Meta items={[seconds(audio.durationMs), broken ? <span key="broken" className={dangerBadge}>재생하지 못함</span>
                    : played ? <span key="played" className={badge}>들음</span> : '아직 듣지 않음']} />
                  <button type="button" className={`${button} shrink-0`} aria-label={`${name} ${action}`} onClick={() => player.play(voice, 'ONE')}>{action}</button>
                </div>
              ) : <p className="text-sm text-danger">음성이 없습니다.</p>}
              {audio && broken && <Reason assetId={audio.assetId} />}
            </li>
          );
        })}
      </ol>
    </div>
  );
}

/** 미디어 요소는 실패한 까닭을 알려 주지 않아, 실패한 뒤에 파일을 받을 수 있는지 묻는다. */
function Reason({ assetId }: { assetId: string }) {
  const { user } = useSession();
  const { error, isFetching } = useQuery({
    queryKey: ['asset-content', user.userId, assetId], queryFn: ({ signal }) => checkAssetContent(assetId, signal), refetchOnWindowFocus: false,
  });
  return (
    <>
      {isFetching ? <p>재생하지 못한 까닭을 확인하고 있습니다.</p> : error ? <ErrorNotice error={error}><StorageHint error={error} /></ErrorNotice>
        : <p>파일은 받을 수 있습니다. 받다가 끊겼거나 이 브라우저가 재생하지 못하는 형식일 수 있습니다.</p>}
      <a href={`${assetContentPath(assetId)}?download`} download className={button}>내려받기</a>
    </>
  );
}

/** 장면이 많아도 멈추고 이어 들을 수 있게, 장면을 보는 동안 화면 아래에 붙어 있다. 가로로 눕힌 전화기처럼 낮은 화면은 절반을 가려 붙이지 않는다. */
export function VoiceBar({ player, clips }: { player: VoicePlayer; clips: Clips }) {
  const { audio, voices, unheard, voice, note } = player;
  if (voices.length === 0) return null;
  const broken = voice && clips[voice.key]?.broken;
  return (
    <div role="group" aria-label="앱 음성 듣기" className="bottom-0 z-10 [@media(min-height:501px)]:sticky -mx-4 flex flex-col gap-2 border-t border-line bg-page px-4 py-2">
      <p className="flex min-h-11 flex-wrap items-center gap-x-4 text-sm">
        <span>앱 음성 {voices.length}줄 가운데 {voices.length - unheard.length}줄을 들었습니다.</span>
        {voice && <a href={`#line-${voice.lineNo}`} className={openFile}>{voice.name}</a>}
      </p>
      <div role="status">
        {broken ? <p>이 줄을 재생하지 못했습니다. 까닭은 그 줄에 있습니다.</p> : voice && note && <p>{NOTES[note]}</p>}
      </div>
      <div className="flex flex-col gap-2 sm:flex-row sm:items-center">
        {voice && (
          <audio
            ref={audio}
            src={assetContentPath(voice.audio!.assetId)}
            aria-label={`${voice.name} 음성`}
            controls
            preload="none"
            className="h-11 w-full"
            onPlay={player.onPlay}
            onEnded={player.onEnded}
            onError={player.onFail}
          />
        )}
        <button type="button" className={`${button} shrink-0`} onClick={player.start}>
          {unheard.length === 0 ? '처음부터 다시 듣기' : voice || unheard.length < voices.length ? '이어서 듣기' : '처음부터 듣기'}
        </button>
      </div>
    </div>
  );
}
