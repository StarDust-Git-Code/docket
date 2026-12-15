import { createHash } from 'node:crypto';
import pg from 'pg';
import type { Operation, Task } from './domain.js';

export class Conflict extends Error {}
export function database(url: string) {
  return new pg.Pool({
    connectionString: url,
    max: 4,
    connectionTimeoutMillis: 8000,
    idleTimeoutMillis: 10000,
    statement_timeout: 12000,
    idle_in_transaction_session_timeout: 12000,
  });
}

export async function migrate(pool: pg.Pool) {
  const client = await pool.connect();
  try {
    await client.query('BEGIN');
    await client.query('SELECT pg_advisory_xact_lock(74816221)');
    await client.query(`
      CREATE TABLE IF NOT EXISTS taskdeck_tasks (
        id uuid PRIMARY KEY,
        value jsonb NOT NULL,
        revision integer NOT NULL DEFAULT 1,
        updated_at timestamptz NOT NULL DEFAULT now()
      );
      CREATE TABLE IF NOT EXISTS taskdeck_receipts (
        principal text NOT NULL,
        request_key uuid NOT NULL,
        request_hash text NOT NULL,
        response jsonb,
        PRIMARY KEY (principal, request_key)
      );
    `);
    await client.query('COMMIT');
  } catch (error) {
    await client.query('ROLLBACK').catch(() => {});
    throw error;
  } finally {
    client.release();
  }
}

type Row = { id: string; value: Omit<Task, 'id' | 'revision' | 'updatedAt'>; revision: number; updated_at: Date };
const task = (row: Row): Task => ({
  ...row.value,
  id: row.id,
  revision: row.revision,
  updatedAt: row.updated_at.toISOString(),
});

function canonical(value: unknown): unknown {
  if (Array.isArray(value)) return value.map(canonical);
  if (value !== null && typeof value === 'object') {
    return Object.fromEntries(Object.entries(value).sort(([a], [b]) => a.localeCompare(b))
      .map(([key, item]) => [key, canonical(item)]));
  }
  return value;
}

export class Store {
  constructor(private pool: pg.Pool) {}

  async list(): Promise<Task[]> {
    const result = await this.pool.query<Row>('SELECT * FROM taskdeck_tasks ORDER BY id');
    return result.rows.map(task);
  }

  async mutate(principal: string, external: boolean, key: string, operations: Operation[]) {
    const hash = createHash('sha256').update(JSON.stringify(canonical(operations))).digest('hex');
    const client = await this.pool.connect();
    try {
      await client.query('BEGIN');
      await client.query(`
        INSERT INTO taskdeck_receipts (principal, request_key, request_hash)
        VALUES ($1, $2, $3) ON CONFLICT DO NOTHING
      `, [principal, key, hash]);
      const receipt = (await client.query<{ request_hash: string; response: { tasks: Task[] } | null }>(`
        SELECT request_hash, response FROM taskdeck_receipts WHERE principal = $1 AND request_key = $2 FOR UPDATE
      `, [principal, key])).rows[0];
      if (receipt.request_hash !== hash) throw new Conflict('idempotency_key_reused');
      if (receipt.response) {
        await client.query('COMMIT');
        return receipt.response;
      }

      const updated = new Map<string, Task>();
      for (const operation of operations) {
        if (operation.kind === 'add') {
          const value = { ...operation.task, source: external ? 'external' : (operation.source ?? 'manual') };
          const result = await client.query<Row>(`
            INSERT INTO taskdeck_tasks (id, value) VALUES ($1, $2)
            ON CONFLICT DO NOTHING RETURNING *
          `, [operation.id, JSON.stringify(value)]);
          if (!result.rowCount) throw new Conflict('task_id_exists');
          updated.set(operation.id, task(result.rows[0]));
        } else {
          const result = await client.query<Row>(`
            UPDATE taskdeck_tasks SET value = value || $3::jsonb, revision = revision + 1, updated_at = now()
            WHERE id = $1 AND revision = $2 RETURNING *
          `, [operation.id, operation.revision, JSON.stringify(operation.patch)]);
          if (!result.rowCount) throw new Conflict('revision_conflict');
          updated.set(operation.id, task(result.rows[0]));
        }
      }
      const response = { tasks: [...updated.values()] };
      await client.query(`
        UPDATE taskdeck_receipts SET response = $3 WHERE principal = $1 AND request_key = $2
      `, [principal, key, JSON.stringify(response)]);
      await client.query('COMMIT');
      return response;
    } catch (error) {
      await client.query('ROLLBACK').catch(() => {});
      throw error;
    } finally {
      client.release();
    }
  }
}
