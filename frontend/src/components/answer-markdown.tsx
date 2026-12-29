import { Component, createContext, use, type ComponentProps, type ReactNode } from 'react';
import Markdown, { type Components, type ExtraProps } from 'react-markdown';
import remarkBreaks from 'remark-breaks';
import remarkGfm from 'remark-gfm';
import { settle } from '@/conversations/streaming-markdown';

type Node = NonNullable<ExtraProps['node']>;

/** 파서가 주는 node 는 DOM 에 넘기지 않는다. */
function dom<P extends ExtraProps>(props: P): Omit<P, 'node'> {
  const rest = { ...props };
  delete rest.node;
  return rest;
}

/** 요소로 만들지 않는 것은 원문 그대로 보이려고 파서에 넘긴 글을 둔다. */
const Source = createContext('');

function Raw({ node }: ExtraProps) {
  const source = use(Source);
  const start = node?.position?.start.offset;
  const end = node?.position?.end.offset;
  return start === undefined || end === undefined ? null : source.slice(start, end);
}

const visibleText = (node: Node['children'][number]): string =>
  node.type === 'text' ? node.value : node.type === 'element' ? node.children.map(visibleText).join('') : '';

function webUrl(href: string) {
  try {
    const url = new URL(href);
    return url.protocol === 'http:' || url.protocol === 'https:' ? url : null;
  } catch {
    return null;
  }
}

type Mdast = {
  type: string;
  url?: string;
  value?: string;
  identifier?: string;
  children?: Mdast[];
  position?: { start: { offset?: number }; end: { offset?: number } };
};

/** `[주의]: 글` 은 문법으로는 주소나 각주의 정의라 화면에서 사라진다. 링크나 각주가 되지 못한 정의는 글자로 보인다. */
function keepUnusedDefinitions() {
  return (tree: Mdast, file: { value: unknown }) => {
    const used = new Set<string>();
    const collect = ({ type, identifier, children }: Mdast) => {
      if (type === 'linkReference' || type === 'footnoteReference') used.add(`${type} ${identifier}`);
      children?.forEach(collect);
    };
    collect(tree);
    const hidden = ({ type, identifier, url }: Mdast) =>
      (type === 'definition' && !(used.has(`linkReference ${identifier}`) && webUrl(url!))) ||
      (type === 'footnoteDefinition' && !used.has(`footnoteReference ${identifier}`));
    const restore = (parent: Mdast) => {
      parent.children = parent.children?.map((node) => {
        if (!hidden(node)) return restore(node);
        const value = String(file.value).slice(node.position!.start.offset, node.position!.end.offset);
        return { type: 'paragraph', children: [{ type: 'text', value }] };
      });
      return parent;
    };
    restore(tree);
  };
}

/** 답변의 주소는 믿을 수 없다. 글자와 다른 곳으로 가면 폰에서도 알 수 있게 host 를 보인다. */
function Link({ node, href, children }: ComponentProps<'a'> & ExtraProps) {
  const url = href ? webUrl(href) : null;
  if (!url) return <Raw node={node} />;
  const plain = node!.children.map(visibleText).join('') === href && !url.username;
  return (
    <>
      <a href={url.href} title={url.href} target="_blank" rel="noopener noreferrer" className="text-accent underline [unicode-bidi:isolate]">
        {node!.children.length > 0 ? children : url.href}
      </a>
      {/* 글자 방향을 뒤집는 문자가 답변에 있어도 host 는 그대로 읽힌다 */}
      {!plain && (
        <bdi dir="ltr" className="text-sm text-muted">
          {' '}
          ({url.host})
        </bdi>
      )}
    </>
  );
}

// 화면에 h1 이 있어 두 단계 내린다. 각주의 id 는 답변마다 같아 지운다
const heading = (Tag: 'h3' | 'h4' | 'h5' | 'h6', style: string) =>
  function Heading(props: ComponentProps<'h1'> & ExtraProps) {
    return <Tag {...dom(props)} id={undefined} className={`${style} ${props.className ?? ''}`} />;
  };

/** 넓은 내용은 화면 대신 이 상자 안에서 옆으로 민다. 키보드로도 밀 수 있게 초점을 받는다. */
const scrolls = (label: string) => ({ tabIndex: 0, role: 'group', 'aria-label': label });

const cell = 'border border-line px-3 py-2 text-left align-top';
// 칸이 한두 글자 폭으로 눌리지 않고, 긴 칸은 줄을 바꾼다
const cellText = 'max-w-72 min-w-16 break-words';

const components: Components = {
  h1: heading('h3', 'text-lg font-bold'),
  h2: heading('h4', 'text-base font-bold'),
  h3: heading('h5', 'font-semibold'),
  h4: heading('h6', 'font-semibold'),
  h5: heading('h6', 'font-semibold'),
  h6: heading('h6', 'font-semibold'),
  a: Link,
  img: Raw,
  // list-style 이 none 이면 Safari 낭독기가 목록으로 읽지 않는다
  ul: (props) => <ul {...dom(props)} className="flex list-disc flex-col gap-1 pl-5 [&>.task-list-item]:list-['']" />,
  ol: (props) => <ol {...dom(props)} className="flex list-decimal flex-col gap-1 pl-7" />,
  li: (props) => <li {...dom(props)} id={undefined} />,
  input: (props) => <input {...dom(props)} aria-label={props.checked ? '완료' : '미완료'} className="mr-1" />,
  blockquote: (props) => <blockquote {...dom(props)} className="flex flex-col gap-2 border-l-4 border-line pl-3 text-muted" />,
  hr: () => <hr className="border-line" />,
  table: (props) => (
    <div {...scrolls('표')} className="overflow-x-auto">
      <table {...dom(props)} className="border-collapse text-sm leading-6" />
    </div>
  ),
  th: ({ children, ...props }) => (
    <th {...dom(props)} scope="col" className={`${cell} bg-surface font-semibold`}>
      <div className={cellText}>{children}</div>
    </th>
  ),
  td: ({ children, ...props }) => (
    <td {...dom(props)} className={cell}>
      <div className={cellText}>{children}</div>
    </td>
  ),
  pre: (props) => (
    <pre
      {...dom(props)}
      {...scrolls('코드')}
      className="overflow-x-auto rounded-lg bg-surface p-3 text-sm leading-6 [&>code]:bg-transparent [&>code]:p-0 [&>code]:text-[length:inherit] [&>code]:whitespace-pre"
    />
  ),
  code: (props) => (
    <code {...dom(props)} className={`${props.className ?? ''} rounded bg-surface px-1 font-mono text-[0.9em] break-words whitespace-pre-wrap`} />
  ),
};

const plugins = [remarkGfm, keepUnusedDefinitions, remarkBreaks];
const rehypeOptions = { footnoteLabel: '각주' };
// 주소 검사는 Link 와 Raw 한 곳에서 한다
const keepUrl = (url: string) => url;

/** 인용이나 목록이 수천 겹이면 파서가 죽는다. 저장된 답변이라 열 때마다 죽으므로 원문을 보인다. */
class OrRaw extends Component<{ raw: string; children: ReactNode }, { failed: boolean }> {
  state = { failed: false };
  static getDerivedStateFromError = () => ({ failed: true });
  render() {
    if (!this.state.failed) return this.props.children;
    return <div className="leading-7 break-words whitespace-pre-wrap">{this.props.raw}</div>;
  }
}

/** HTML 은 해석하지 않고 글자로 보인다. */
export function AnswerMarkdown({ text, streaming }: { text: string; streaming: boolean }) {
  // 파서는 BOM 을 빼고 위치를 센다
  const body = text.replace(/^\uFEFF/, '');
  const source = streaming ? settle(body) : body;
  return (
    <Source value={source}>
      <OrRaw key={String(streaming)} raw={text}>
        <div className="flex min-w-0 flex-col gap-3 leading-7 break-words">
          <Markdown components={components} remarkPlugins={plugins} remarkRehypeOptions={rehypeOptions} urlTransform={keepUrl}>
            {source}
          </Markdown>
        </div>
      </OrRaw>
    </Source>
  );
}
