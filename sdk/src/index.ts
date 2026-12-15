import { randomUUID } from 'node:crypto';

export type Due = { kind: 'date'; date: string } | { kind: 'time'; at: string; zone: string } | null;
export type Fields = { title: string; notes: string; due: Due; done: boolean };
export type Task = Fields & {
  id: string;
  revision: number;
  source: 'manual' | 'chat' | 'external';
  updatedAt: string;
};
export type NewTask = Pick<Fields, 'title'> & Partial<Omit<Fields, 'title'>> & { id: string };
export type Operation =
  | { kind: 'add'; id: string; task: Fields }
  | { kind: 'update'; id: string; revision: number; patch: Partial<Fields> };

export class TaskdeckError extends Error {
  constructor(readonly status: number, readonly code: string) {
    super(code);
    this.name = 'TaskdeckError';
  }
}

export class Taskdeck {
  private readonly origin: string;
  private readonly token: string;
  private readonly timeoutMs: number;

  constructor(options: { baseUrl: string; token: string; timeoutMs?: number; allowLoopbackHttp?: boolean }) {
    const url = new URL(options.baseUrl);
    const loopback = options.allowLoopbackHttp === true && url.hostname === '127.0.0.1' && url.protocol === 'http:';
    if ((!loopback && url.protocol !== 'https:') || url.username || url.password ||
        url.pathname !== '/' || url.search || url.hash) throw new Error('Use an HTTPS API origin.');
    if (!/^[a-f0-9]{64}$/.test(options.token)) throw new Error('A scoped Taskdeck token is required.');
    this.origin = url.origin;
    this.token = options.token;
    this.timeoutMs = options.timeoutMs ?? 90000;
  }

  async list(): Promise<Task[]> {
    return (await this.request('/v1/tasks')).tasks;
  }

  async add(task: NewTask, requestId = randomUUID()): Promise<Task> {
    const { id, ...fields } = task;
    const tasks = await this.mutate([{ kind: 'add', id, task: { notes: '', done: false, due: null, ...fields } }], requestId);
    return tasks[0];
  }

  async update(id: string, revision: number, patch: Partial<Fields>, requestId = randomUUID()): Promise<Task> {
    const tasks = await this.mutate([{ kind: 'update', id, revision, patch }], requestId);
    return tasks[0];
  }

  async mutate(operations: Operation[], requestId = randomUUID()): Promise<Task[]> {
    return (await this.request('/v1/mutations', JSON.stringify({ operations }), requestId)).tasks;
  }

  private async request(path: string, payload?: string, requestId?: string): Promise<{ tasks: Task[] }> {
    const headers: Record<string, string> = { authorization: 'Bearer ' + this.token, accept: 'application/json' };
    if (requestId) {
      headers['idempotency-key'] = requestId;
      headers['content-type'] = 'application/json';
    }
    for (let attempt = 0; ; attempt++) {
      try {
        const response = await fetch(this.origin + path, {
          headers, method: payload ? 'POST' : 'GET', body: payload,
          redirect: 'error', signal: AbortSignal.timeout(this.timeoutMs),
        });
        if (!response.ok) {
          const body = await response.json().catch(() => null);
          throw new TaskdeckError(response.status, typeof body?.error === 'string' ? body.error : 'request_failed');
        }
        return await response.json() as { tasks: Task[] };
      } catch (error) {
        const retryable = !(error instanceof TaskdeckError) || [408, 429, 502, 503, 504].includes(error.status);
        if (!retryable || attempt >= 2) throw error;
        await new Promise(resolve => setTimeout(resolve, 1000 * (2 ** attempt)));
      }
    }
  }
}
