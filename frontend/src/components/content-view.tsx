'use client';

import { useQuery } from '@tanstack/react-query';
import Link from 'next/link';
import { useSearchParams } from 'next/navigation';
import { getRevision, type Scene } from '@/api/contents';
import { getContent, type Content } from '@/api/conversations';
import { GROUPS, STATES } from '@/contents/states';
import { useSession } from '@/session/auth-gate';
import { UUID } from './asset-view';
import { ErrorNotice } from './error-notice';
import { localTime } from './file-parts';
import { Facts, seconds, type Fact } from './sound-parts';
import { button, heading } from './styles';
import { useSlug } from './use-channels';

export function ContentView() {
  const contentId = useSearchParams()?.get('id') ?? '';
  return (
    <>
      {UUID.test(contentId) ? (
        <Loaded key={contentId} contentId={contentId} />
      ) : (
        <>
          <h1 className={heading}>콘텐츠</h1>
          <p>콘텐츠를 찾을 수 없습니다. 주소를 확인하세요</p>
        </>
      )}
      <Link href="/channels" className={button}>
        채널 목록
      </Link>
    </>
  );
}

function Loaded({ contentId }: { contentId: string }) {
  const { user } = useSession();
  const { data, error, refetch } = useQuery({
    queryKey: ['content', user.userId, contentId],
    queryFn: ({ signal }) => getContent(contentId, signal),
  });
  // 다시 읽다 난 오류로 보던 대본이 사라지지 않게 한다. 볼 수 없게 됐으면 지운다
  const content = error?.status === 404 ? undefined : data;

  return (
    <>
      <h1 className={`${heading} break-words`}>{content?.topic.title ?? '콘텐츠'}</h1>
      {!content && !error && <p role="status">콘텐츠를 불러오는 중입니다</p>}
      {error && (
        <ErrorNotice error={error}>
          {error.status !== 404 && (
            <button type="button" className={button} onClick={() => void refetch()}>
              다시 시도
            </button>
          )}
        </ErrorNotice>
      )}
      {content && <Details content={content} />}
    </>
  );
}

function Details({ content }: { content: Content }) {
  const { contentId, channelId, state, currentRevision, createdAt, updatedAt } = content;
  const slug = useSlug(channelId);
  const { name, group } = STATES[state];
  const facts: Fact[] = [
    ['채널', slug],
    ['상태', name],
    ...(group ? [['구분', GROUPS[group]] as Fact] : []),
    ['만듦', localTime(createdAt)],
    ['마지막 변경', localTime(updatedAt)],
  ];
  return (
    <>
      <Facts facts={facts} />
      <section className="flex flex-col gap-4">
        <h2 className="text-lg font-semibold">대본</h2>
        {currentRevision ? (
          <Script contentId={contentId} revisionNo={currentRevision.revisionNo} />
        ) : (
          <p>아직 대본이 없습니다</p>
        )}
      </section>
      <Link href={`/channels/contents?id=${channelId}`} className={button}>
        이 채널의 콘텐츠
      </Link>
      <Link href={`/channels/conversations?id=${channelId}`} className={button}>
        GPT 작업실
      </Link>
    </>
  );
}

function Script({ contentId, revisionNo }: { contentId: string; revisionNo: number }) {
  const { user } = useSession();
  const { data: revision, error, refetch } = useQuery({
    queryKey: ['content-revision', user.userId, contentId, revisionNo],
    queryFn: ({ signal }) => getRevision(contentId, revisionNo, signal),
    // 저장된 버전은 바뀌지 않는다
    staleTime: Infinity,
  });

  if (!revision) {
    return error ? (
      <ErrorNotice error={error}>
        {error.status !== 404 && (
          <button type="button" className={button} onClick={() => void refetch()}>
            대본 다시 시도
          </button>
        )}
      </ErrorNotice>
    ) : (
      <p role="status">대본을 불러오는 중입니다</p>
    );
  }
  return (
    <>
      <p className="font-semibold break-words">{revision.title}</p>
      <p className="text-sm text-muted">
        버전 {revision.revisionNo} · 장면 {revision.sceneCount}개 · 저장 {localTime(revision.createdAt)}
      </p>
      <ol className="flex flex-col gap-3">
        {revision.scenes.map((scene) => (
          <SceneItem key={scene.sceneId} scene={scene} />
        ))}
      </ol>
    </>
  );
}

function SceneItem({ scene }: { scene: Scene }) {
  const texts: [string, string | null][] = [
    ['내레이션', scene.narration],
    ['자막', scene.caption],
    ['이미지 프롬프트', scene.imagePrompt],
    ['영상 프롬프트', scene.videoPrompt],
  ];
  return (
    <li className="flex flex-col gap-2 rounded-lg border border-line bg-panel p-4">
      <h3 className="font-semibold">
        장면 {scene.seq} · 목표 {seconds(scene.durationMs)}
      </h3>
      <dl className="flex flex-col gap-2">
        {texts.map(
          ([name, text]) =>
            text !== null && (
              <div key={name}>
                <dt className="text-sm text-muted">{name}</dt>
                <dd className="break-words whitespace-pre-wrap">{text}</dd>
              </div>
            ),
        )}
      </dl>
    </li>
  );
}
