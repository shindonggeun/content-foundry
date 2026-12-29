import { postJson, request } from './client';
import type { components } from './schema.gen';

type Schemas = components['schemas'];
export type Template = Schemas['PromptTemplate'];
export type Style = Schemas['WritingStyle'];
export type Preview = { text: string; template: Schemas['MessageTemplate'] };

const templates = (channelId: string) => `/api/v1/channels/${channelId}/prompt-templates`;
const template = (id: string) => `/api/v1/prompt-templates/${id}`;
const style = (channelId: string) => `/api/v1/channels/${channelId}/writing-style`;
const put = (body: unknown, version: number, csrf: string) => ({
  ...postJson(body, { 'X-CSRF-Token': csrf, 'If-Match': `"${version}"` }),
  method: 'PUT',
});

export const listTemplates = (channelId: string, cursor: string | null, signal: AbortSignal) =>
  request<Schemas['PromptTemplatePage']>(templates(channelId) + (cursor === null ? '' : '?' + new URLSearchParams({ cursor })), { signal });

export const getTemplate = (id: string, signal: AbortSignal) =>
  request<Template>(template(id), { signal });

export const createTemplate = (channelId: string, values: Schemas['PromptTemplateValues'], csrf: string, key: string) =>
  request<Template>(templates(channelId), postJson(values, { 'X-CSRF-Token': csrf, 'Idempotency-Key': key }));

export const updateTemplate = (id: string, version: number, values: Schemas['PromptTemplateValues'], csrf: string) =>
  request<Template>(template(id), put(values, version, csrf));

export const previewTemplate = ({ templateId, version }: Pick<Template, 'templateId' | 'version'>, variables: Schemas['PromptVariables'], csrf: string) =>
  request<Schemas['PromptPreview']>(`${template(templateId)}/versions/${version}/preview`, postJson({ variables }, { 'X-CSRF-Token': csrf }));

export const getStyle = (channelId: string, signal: AbortSignal) =>
  request<Style>(style(channelId), { signal });

export const updateStyle = (channelId: string, version: number, values: Schemas['WritingStyleValues'], csrf: string) =>
  request<Style>(style(channelId), put(values, version, csrf));
