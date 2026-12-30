type Scene = {
  durationMs: number;
  narration: string;
  caption: string;
  imagePrompt?: string | null;
  videoPrompt?: string | null;
};
type Script = { title: string; scenes: Scene[] };

const validText = (value: unknown, max: number) =>
  typeof value === 'string' && !!value.trim() && [...value].length <= max;

// 미리보기만 만든다. 가져오기에는 원문을 보내 서버가 중복 키와 문자 규칙까지 검사한다.
export function readScript(answer: string): Script | string {
  const blocks = [...answer.matchAll(/^ *(?:\x60{3,}|~{3,})[^\n]*\n([\s\S]*?)^ *(?:\x60{3,}|~{3,}) *$/gm)]
    .map(match => match[1].trim()).filter(block => block.startsWith('{'));
  if (blocks.length > 1) return 'JSON 객체가 있는 코드 블록을 하나만 남겨 주세요.';
  const source = blocks[0] ?? answer;
  const start = source.indexOf('{');
  const end = source.lastIndexOf('}');
  let draft: Partial<Script>;
  try {
    if (start < 0 || /\[\s*$/.test(source.slice(0, start))) throw new SyntaxError();
    draft = JSON.parse(source.slice(start, end + 1));
  } catch {
    return 'JSON 형식을 확인하세요. 제목과 장면을 담은 객체 하나를 붙여넣으세요.';
  }
  const { title, scenes } = draft;
  if (!title || !validText(title, 100)) return 'title에 대본 제목을 1~100자로 적어 주세요.';
  if (!Array.isArray(scenes) || !scenes.length || scenes.length > 60) return 'scenes에 장면을 1~60개 넣어 주세요.';
  for (const [i, scene] of scenes.entries()) {
    const label = '장면 ' + (i + 1) + ' · ';
    if (!Number.isInteger(scene?.durationMs) || scene.durationMs < 1 || scene.durationMs > 60000) {
      return label + 'durationMs에 1~60000 사이의 정수(밀리초)를 입력하세요.';
    }
    if (!validText(scene.narration, 1000)) return label + 'narration에 내레이션을 1~1000자로 적어 주세요.';
    if (!validText(scene.caption, 500)) return label + 'caption에 자막을 1~500자로 적어 주세요.';
    for (const key of ['imagePrompt', 'videoPrompt'] as const) {
      if (scene[key] != null && !validText(scene[key], 2000)) return label + key + '를 1~2000자로 적거나 빼세요.';
    }
  }
  return { title, scenes };
}

export function ScenePreview({ result, labels }: { result: Script | string; labels?: string[] }) {
  if (typeof result === 'string') return <p role="alert">{result}</p>;
  return <div className="flex flex-col gap-3 break-words">
    <h3 className="font-semibold">{result.title} · 장면 {result.scenes.length}개</h3>
    {result.scenes.map((scene, index) => <article key={index} className="rounded-lg bg-surface p-4 whitespace-pre-wrap">
      <strong>장면 {index + 1}{labels?.[index] && labels[index] !== '장면 ' + (index + 1) && ` · ${labels[index]}`} · {scene.durationMs / 1000}초</strong>
      <p>{scene.narration}</p>
      <p className="text-muted">자막 · {scene.caption}</p>
      {scene.imagePrompt && <p>이미지 · {scene.imagePrompt}</p>}
      {scene.videoPrompt && <p>영상 · {scene.videoPrompt}</p>}
    </article>)}
  </div>;
}
