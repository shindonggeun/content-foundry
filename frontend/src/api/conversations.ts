import { postJson, request } from './client';
import type { components } from './schema.gen';

type Schemas = components['schemas'];
export type Content = Schemas['Content'];
export type Conversation = Schemas['Conversation'];
export type ConversationDetail = Schemas['ConversationDetail'];
export type Message = Schemas['Message'];
export type AnswerState = Schemas['AnswerState'];
export type AnswerReason = Schemas['AnswerReason'];
export type ImportedFrom = Schemas['ImportedFrom'];
export type AnswerAccepted = Schemas['AnswerAcceptedEvent'];

const search = (values: Record<string, string | null>) => {
  const query = new URLSearchParams(Object.entries(values).filter((entry): entry is [string, string] => entry[1] !== null)).toString();
  return query && `?${query}`;
};

export const listContents = (channelId: string, cursor: string | null, signal: AbortSignal) =>
  request<Schemas['ContentPage']>(`/api/v1/channels/${channelId}/contents${search({ cursor })}`, { signal });

export const getContent = (contentId: string, signal: AbortSignal) =>
  request<Content>(`/api/v1/contents/${contentId}`, { signal });

/** 최근에 만든 것부터 온다. */
export const listConversations = (
  channelId: string, contentId: string | null, cursor: string | null, signal: AbortSignal, archived = false,
) => request<Schemas['ConversationPage']>(
  `/api/v1/channels/${channelId}/conversations${search({ contentId, cursor, archived: archived ? 'true' : null })}`, { signal },
);

export const createConversation = (channelId: string, contentId: string | null, csrfToken: string, idempotencyKey: string) =>
  request<Conversation>(
    `/api/v1/channels/${channelId}/conversations`,
    postJson({ contentId }, { 'X-CSRF-Token': csrfToken, 'Idempotency-Key': idempotencyKey }),
  );

/** 최근 메시지 한 쪽. 쪽 안에서는 오래된 순이고 nextCursor 는 더 앞쪽이다. */
export const getConversation = (conversationId: string, cursor: string | null, signal?: AbortSignal) =>
  request<ConversationDetail>(`/api/v1/conversations/${conversationId}${search({ cursor })}`, { signal });

/** 몇 번을 보내도 같다. 이미 끝난 답변이면 그대로 온다. */
export const stopAnswer = (conversationId: string, messageId: string, csrfToken: string) =>
  request<Message>(`/api/v1/conversations/${conversationId}/messages/${messageId}/stop`, {
    method: 'PUT',
    headers: { 'X-CSRF-Token': csrfToken },
  });

export type MessageTemplate = Schemas['MessageTemplate'];
export type AnswerFormat = Schemas['AnswerFormat'];
export type DraftSave = Schemas['DraftSave'] & { sceneId?: string };

export const exportPrompt = (id: string, format: AnswerFormat, signal: AbortSignal) =>
  request<Schemas['PromptExport']>(`/api/v1/conversations/${id}/prompt-export?format=${format}`, { signal });

export const importAnswer = (id: string, body: Schemas['AnswerImport'], csrf: string, key: string) =>
  request<Schemas['ImportedTurn']>(`/api/v1/conversations/${id}/imports`,
    postJson(body, { 'X-CSRF-Token': csrf, 'Idempotency-Key': key }));

export const saveDraft = (id: string, body: DraftSave, version: number, csrf: string, key: string) =>
  request<Schemas['DraftSaved']>(`/api/v1/conversations/${id}/${body.sceneId ? 'scene-drafts' : 'drafts'}`,
    postJson(body, { 'X-CSRF-Token': csrf, 'Idempotency-Key': key, 'If-Match': `"${version}"` }));

export type ResearchDraftSave = Schemas['ResearchDraftSave'];
export type ResearchDraftSaved = Schemas['ResearchDraftSaved'];

/** 같은 답변도 새 키로 보내면 새 회차가 된다. */
export const saveResearchDraft = (id: string, body: ResearchDraftSave, csrf: string, key: string) =>
  request<ResearchDraftSaved>(`/api/v1/conversations/${id}/research-drafts`,
    postJson(body, { 'X-CSRF-Token': csrf, 'Idempotency-Key': key }));

export const compareRevisions = (id: string, from: number, to: number, signal: AbortSignal) =>
  request<Schemas['RevisionDiff']>(`/api/v1/contents/${id}/revisions/${to}/diff?from=${from}`, { signal });

export const getScriptDecisions = (revisionId: string, signal: AbortSignal) =>
  request<Schemas['ScriptApprovalHistory']>(`/api/v1/revisions/${revisionId}/script-approvals`, { signal });

/** 사람이 본 마지막 결정의 ID 를 빼면 서버가 비교하지 않는다. 결정이 없는 것을 봤으면 null 이다. */
export type ScriptDecisionBody = Schemas['ScriptApprovalRequest'] & { lastDecisionId: string | null };

export const decideScript = (revisionId: string, body: ScriptDecisionBody, csrf: string, key: string) =>
  request<Schemas['Approval']>(`/api/v1/revisions/${revisionId}/script-approvals`,
    postJson(body, { 'X-CSRF-Token': csrf, 'Idempotency-Key': key }));
