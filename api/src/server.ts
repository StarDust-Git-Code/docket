import { createServer, type IncomingMessage, type ServerResponse } from 'node:http';
import { z } from 'zod';
import type { auth } from './auth.js';
import { chatRequest, mutation } from './domain.js';
import { draft, type Provider } from './chat.js';
import { Conflict, type Store } from './store.js';

class HttpError extends Error {
  constructor(readonly status: number, code: string) { super(code); }
}

async function body(request: IncomingMessage): Promise<unknown> {
  if (!request.headers['content-type']?.toLowerCase().startsWith('application/json')) {
    throw new HttpError(415, 'expected_json');
  }
  const chunks: Buffer[] = [];
  let length = 0;
  for await (const chunk of request) {
    const bytes = Buffer.from(chunk);
    length += bytes.length;
    if (length > 131072) throw new HttpError(413, 'body_too_large');
    chunks.push(bytes);
  }
  try { return JSON.parse(Buffer.concat(chunks).toString('utf8')); } catch {
    throw new HttpError(400, 'invalid_json');
  }
}

function send(response: ServerResponse, status: number, value: unknown) {
  response.writeHead(status, { 'content-type': 'application/json; charset=utf-8', 'cache-control': 'no-store' });
  response.end(JSON.stringify(value));
}

type Options = { authenticate: ReturnType<typeof auth>; store: Store; provider?: Provider };
export function serve({ authenticate, store, provider }: Options) {
  const chatInFlight = new Set<string>();
  const server = createServer(async (request, response) => {
    try {
      const path = request.url?.split('?')[0];
      if (request.method === 'GET' && path === '/healthz') return send(response, 200, { ok: true });
      const credential = authenticate(request.headers.authorization);
      if (!credential) throw new HttpError(401, 'unauthorized');

      if (request.method === 'GET' && path === '/v1/tasks') {
        if (!credential.scopes.includes('read')) throw new HttpError(403, 'scope_required');
        return send(response, 200, { tasks: await store.list() });
      }

      if (request.method === 'POST' && path === '/v1/mutations') {
        if (!credential.scopes.includes('write')) throw new HttpError(403, 'scope_required');
        const idempotencyKey = z.uuid().safeParse(request.headers['idempotency-key']);
        if (!idempotencyKey.success) throw new HttpError(400, 'invalid_idempotency_key');
        const input = mutation.safeParse(await body(request));
        if (!input.success) throw new HttpError(400, 'invalid_mutation');
        const result = await store.mutate(credential.id, credential.client === 'external', idempotencyKey.data, input.data.operations);
        return send(response, 200, result);
      }

      if (request.method === 'POST' && path === '/v1/chat/draft') {
        if (!credential.scopes.includes('chat') || !credential.scopes.includes('read')) {
          throw new HttpError(403, 'scope_required');
        }
        if (!provider) throw new HttpError(503, 'chat_unconfigured');
        const input = chatRequest.safeParse(await body(request));
        if (!input.success) throw new HttpError(400, 'invalid_chat');
        if (chatInFlight.has(credential.id)) throw new HttpError(429, 'chat_busy');
        chatInFlight.add(credential.id);
        try {
          const tasks = await store.list();
          let result;
          try { result = await draft(input.data, tasks, provider); } catch {
            throw new HttpError(502, 'chat_unavailable');
          }
          return send(response, 200, result);
        } finally {
          chatInFlight.delete(credential.id);
        }
      }
      throw new HttpError(404, 'not_found');
    } catch (error) {
      if (error instanceof HttpError) return send(response, error.status, { error: error.message });
      if (error instanceof Conflict) return send(response, 409, { error: error.message });
      console.error('Taskdeck storage operation failed.');
      return send(response, 503, { error: 'storage_unavailable' });
    }
  });
  server.requestTimeout = 30000;
  server.headersTimeout = 10000;
  return server;
}
