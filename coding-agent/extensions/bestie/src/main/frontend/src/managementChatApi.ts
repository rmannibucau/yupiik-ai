import { webFetch } from '@shared/api/transport';
import { managementChatPath as path, reportLink } from './management';

type Availability = { available: boolean; provider?: string; model?: string };
export type ChatLink = { label: string; url: string };
export type ChatProposal = { id: string; label: string; description: string };
export type ChatReply = { conversationId: string; text: string; links: ChatLink[]; proposal?: ChatProposal };

async function request(signal: AbortSignal, body?: object, action?: 'confirm' | 'clear'): Promise<unknown> {
  const response = await webFetch(action ? `${path}/${action}` : path, {
    credentials: 'omit', cache: 'no-store', redirect: 'error', signal,
    ...(body ? { method: 'POST', headers: { 'content-type': 'application/json' }, body: JSON.stringify(body) } : { method: 'GET' }),
  });
  // Older instances don't register the endpoint. Keep Project/reports usable there.
  if (!body && response.status === 404) { return { available: false }; }
  if (!body && response.status === 401 && (await response.json().catch(() => undefined))?.error === 'management-authentication-required') {
    return { available: false };
  }
  if (!response.ok) { throw new Error('Management chat unavailable'); }
  return response.json();
}

const record = (value: unknown): value is Record<string, unknown> => !!value && typeof value === 'object' && !Array.isArray(value);
const nonBlank = (value: unknown): value is string => typeof value === 'string' && !!value.trim();

export async function managementChatAvailability(signal: AbortSignal): Promise<Availability> {
  const value = await request(signal);
  if (!record(value) || typeof value.available !== 'boolean') { throw new Error('Invalid chat availability'); }
  return { available: value.available, provider: typeof value.provider === 'string' ? value.provider : undefined,
    model: typeof value.model === 'string' ? value.model : undefined };
}

function reportDestination(value: string): string | undefined {
  if (value.startsWith('/') && /^\/reports\/[A-Za-z0-9_-]+$/.test(value)) { return value; }
  try {
    const url = new URL(value);
    if (url.origin === window.location.origin && !url.search && !url.hash && !url.username && !url.password
        && /^\/reports\/[A-Za-z0-9_-]+$/.test(url.pathname)) { return url.pathname; }
  } catch { return undefined; }
  return reportLink(value);
}

function reply(value: unknown, confirm = false): ChatReply {
  if (!record(value) || !nonBlank(value.conversationId) || typeof value.text !== 'string') {
    throw new Error('Invalid chat reply');
  }
  const links: ChatLink[] = [];
  if (!confirm && Array.isArray(value.links)) {
    for (const link of value.links as unknown[]) {
      if (!record(link) || !nonBlank(link.label) || typeof link.url !== 'string') { continue; }
      const url = reportDestination(link.url);
      if (url) { links.push({ label: link.label, url }); }
    }
  }
  const proposal = value.proposal;
  return { conversationId: value.conversationId, text: value.text, links,
    proposal: !confirm && record(proposal) && nonBlank(proposal.id) && nonBlank(proposal.label) && nonBlank(proposal.description)
      ? { id: proposal.id, label: proposal.label, description: proposal.description } : undefined };
}

export async function sendManagementMessage(message: string, conversationId: string | undefined, signal: AbortSignal) {
  return reply(await request(signal, { message, conversationId }));
}

export async function confirmManagementProposal(conversationId: string, proposalId: string, signal: AbortSignal) {
  return reply(await request(signal, { conversationId, proposalId }, 'confirm'), true);
}

export async function clearManagementConversation(conversationId: string, signal: AbortSignal) {
  await request(signal, { conversationId }, 'clear');
}
