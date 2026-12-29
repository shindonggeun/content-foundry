'use client';

import { useInfiniteQuery, useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { useState } from 'react';
import { newKey } from '@/api/client';
import {
  createTemplate, getStyle, getTemplate, listTemplates, previewTemplate, updateStyle, updateTemplate,
  type Preview, type Style, type Template,
} from '@/api/prompts';
import { useSession } from '@/session/auth-gate';
import { currentCsrfToken } from '@/session/session';
import { ErrorNotice } from './error-notice';
import { button, input, sectionHeading } from './styles';

const stack = 'flex min-w-0 flex-col gap-3 break-words';
type Props = { channelId: string; onPreview: (preview: Preview | null) => void };
type Fields = Record<string, string>;
const templateFields = ({ name, body }: Template) => ({ name, body });
const styleFields = ({ style }: Style) => ({
  tone: style?.tone ?? '', audience: style?.audience ?? '', avoid: style?.avoid.join('\n') ?? '',
});

export function PromptWorkspace({ channelId, onPreview }: Props) {
  const { user } = useSession();
  const client = useQueryClient();
  const [selected, setSelected] = useState('');
  const [showStyle, setShowStyle] = useState(false);
  const [values, setValues] = useState<Fields>({});
  const listKey = ['templates', user.userId, channelId];
  const detailKey = (id: string) => ['template', user.userId, channelId, id];
  const list = useInfiniteQuery({
    queryKey: listKey,
    queryFn: ({ pageParam, signal }) => listTemplates(channelId, pageParam, signal),
    initialPageParam: null as string | null,
    getNextPageParam: (page) => page.nextCursor,
  });
  const detail = useQuery({
    queryKey: detailKey(selected),
    queryFn: ({ signal }) => getTemplate(selected, signal),
    enabled: !!selected && selected !== 'new',
    staleTime: Infinity,
  });
  const style = useQuery({
    queryKey: ['writing-style', user.userId, channelId],
    queryFn: ({ signal }) => getStyle(channelId, signal),
    enabled: showStyle,
  });
  const preview = useMutation({
    mutationFn: async (template: Template) => {
      const { templateId, version } = template;
      const variables = Object.fromEntries(template.variables.map((name) => [name, Object.hasOwn(values, name) ? values[name] : '']));
      const { text, textHash } = await previewTemplate(template, variables, currentCsrfToken(client));
      return { text, template: { templateId, version, variables, textHash } };
    },
  });
  const clear = () => {
    preview.reset();
    onPreview(null);
  };
  const current = detail.data;
  const options = new Map(list.data?.pages.flatMap(({ items }) => items).map((item) => [item.templateId, item.name]));
  if (current) options.set(current.templateId, current.name);

  return (
    <section className={stack}>
      <h2 className={sectionHeading}>프롬프트 템플릿</h2>
      {list.error && <ErrorNotice error={list.error} />}
      <label>
        템플릿 선택
        <select className={input} value={selected} onChange={(event) => {
          clear();
          setValues({});
          setSelected(event.target.value);
        }}>
          <option value="">선택하세요</option>
          {[...options].map(([id, name]) => <option key={id} value={id}>{name}</option>)}
          <option value="new">새 템플릿 만들기</option>
        </select>
      </label>
      {list.hasNextPage && (
        <button type="button" className={button} disabled={list.isFetchingNextPage} onClick={() => void list.fetchNextPage()}>
          템플릿 더 보기
        </button>
      )}
      {detail.error && <ErrorNotice error={detail.error} />}
      {(selected === 'new' || current) && (
        <details key={selected} open={selected === 'new'}>
          <summary className="min-h-11 cursor-pointer py-2">{current ? `템플릿 편집 · 버전 ${current.version}` : '새 템플릿'}</summary>
          <p className="mb-3 text-sm text-muted">{'변수는 {{주제}}처럼 적으세요. {{채널_말투}}는 서버가 채웁니다.'}</p>
          <Editor
            title="템플릿"
            labels={{ name: '템플릿 이름', body: '템플릿 본문' }}
            version={current?.version ?? 0}
            fields={current ? templateFields(current) : { name: '', body: '' }}
            reload={() => detail.refetch()}
            onChange={clear}
            save={async (version, { name, body }, csrf, key) => {
              const saved = current
                ? await updateTemplate(selected, version, { name, body }, csrf)
                : await createTemplate(channelId, { name, body }, csrf, key);
              client.setQueryData(detailKey(saved.templateId), saved);
              void client.invalidateQueries({ queryKey: listKey });
              return saved.templateId;
            }}
            onSaved={setSelected}
          />
        </details>
      )}
      <details onToggle={(event) => setShowStyle(event.currentTarget.open)}>
        <summary className="min-h-11 cursor-pointer py-2">채널 말투 편집</summary>
        {style.error && <ErrorNotice error={style.error} />}
        {style.data && (
          <Editor
            title="채널 말투"
            labels={{ tone: '말투', audience: '대상 시청자', avoid: '피할 표현 (한 줄에 하나씩)' }}
            version={style.data.version}
            fields={styleFields(style.data)}
            reload={() => style.refetch()}
            onChange={clear}
            save={async (version, { tone, audience, avoid }, csrf) => {
              const saved = await updateStyle(channelId, version, { tone, audience, avoid: avoid.split('\n').filter(Boolean) }, csrf);
              client.setQueryData(['writing-style', user.userId, channelId], saved);
              return saved.channelId;
            }}
          />
        )}
      </details>
      {current && (
        <>
          <p className="rounded-lg bg-surface p-3 whitespace-pre-wrap">{current.body}</p>
          {current.variables.map((name) => (
            <label key={name}>
              {name}
              <textarea className={input} value={Object.hasOwn(values, name) ? values[name] : ''} onChange={(event) => {
                clear();
                setValues({ ...values, [name]: event.target.value });
              }} />
            </label>
          ))}
          <button type="button" className={button} disabled={preview.isPending} onClick={() => {
            clear();
            preview.mutate(current, { onSuccess: onPreview });
          }}>미리보기</button>
          {preview.error && <ErrorNotice error={preview.error} />}
        </>
      )}
    </section>
  );
}

type EditorProps = {
  title: string;
  labels: Fields;
  version: number;
  fields: Fields;
  reload: () => Promise<unknown>;
  onChange: () => void;
  save: (version: number, values: Fields, csrf: string, key: string) => Promise<string>;
  onSaved?: (id: string) => void;
};

function Editor({ title, labels, version, fields, reload, onChange, save, onSaved }: EditorProps) {
  const client = useQueryClient();
  // 편집을 시작한 버전과 요청 키는 응답이 유실되거나 다시 조회해도 유지한다.
  const [edit, setEdit] = useState<{ version: number; values: Fields; key: string } | null>(null);
  const values = edit?.values ?? fields;
  const changed = edit && edit.version !== version;
  const mutation = useMutation({
    mutationFn: () => save(edit!.version, values, currentCsrfToken(client), edit!.key),
    onError: async (error) => {
      if (error.status === 409 || error.outcomeUnknown) await reload();
    },
  });
  return (
    <div className={stack}>
      {Object.entries(labels).map(([field, label]) => {
        const props = {
          className: input,
          value: values[field],
          disabled: mutation.isPending,
          onChange: (event: React.ChangeEvent<HTMLInputElement | HTMLTextAreaElement>) => {
            mutation.reset();
            onChange();
            setEdit({ version: edit?.version ?? version, key: newKey(), values: { ...values, [field]: event.target.value } });
          },
        };
        return (
          <div key={field}>
            <label>
              {label}
              {field === 'name' ? <input {...props} /> : <textarea {...props} rows={field === 'body' ? 6 : 2} />}
            </label>
            {changed && values[field] !== fields[field] && (
              <p className="bg-surface p-2 whitespace-pre-wrap">서버의 {label} · {fields[field] || '비어 있음'}</p>
            )}
          </div>
        );
      })}
      {changed && (
        <div role="alert" className={stack}>
          <p>편집 중 버전이 {edit.version}에서 {version}(으)로 바뀌었습니다. 서버와 다른 값을 확인하세요.</p>
          <button type="button" className={button} onClick={() => {
            setEdit(null);
            mutation.reset();
            onChange();
          }}>내 입력을 버리고 서버 값 사용</button>
          <button type="button" className={button} onClick={() => {
            setEdit({ version, values, key: newKey() });
            mutation.reset();
            onChange();
          }}>내 입력을 유지하고 최신 버전에서 계속 편집</button>
        </div>
      )}
      <button type="button" className={button} disabled={!edit || !!changed || mutation.isPending} onClick={() => {
        mutation.mutate(undefined, { onSuccess: (id) => {
          setEdit(null);
          onChange();
          onSaved?.(id);
        } });
      }}>{title} 저장</button>
      {mutation.error && <ErrorNotice error={mutation.error} />}
      {mutation.isSuccess && <p role="status">{title} 저장을 마쳤습니다.</p>}
    </div>
  );
}
