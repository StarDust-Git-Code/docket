import { Temporal } from '@js-temporal/polyfill';
import { z } from 'zod';

export const day = z.iso.date();
export const zone = z.string().min(1).max(80).refine(value => {
  if (!/^[A-Za-z][A-Za-z0-9_+\/-]*$/.test(value)) return false;
  try { new Intl.DateTimeFormat('en', { timeZone: value }); return true; } catch { return false; }
}, 'Use an IANA time zone such as Asia/Kolkata.');

export const due = z.union([
  z.null(),
  z.strictObject({ kind: z.literal('date'), date: day }),
  z.strictObject({ kind: z.literal('time'), at: z.iso.datetime({ offset: true }), zone }),
]).transform((value, context) => {
  if (value?.kind !== 'time') return value;
  try { return { ...value, at: Temporal.Instant.from(value.at).toString() }; } catch {
    context.addIssue({ code: 'custom', message: 'Use a valid ISO timestamp with an offset.' });
    return z.NEVER;
  }
});

export const fields = z.strictObject({
  title: z.string().trim().min(1).max(180),
  notes: z.string().max(2000),
  due,
  done: z.boolean(),
});
const patch = fields.partial().refine(value => Object.keys(value).length > 0);
export const operation = z.discriminatedUnion('kind', [
  z.strictObject({
    kind: z.literal('add'),
    id: z.uuid(),
    task: fields,
    source: z.enum(['manual', 'chat']).optional(),
  }),
  z.strictObject({
    kind: z.literal('update'),
    id: z.uuid(),
    revision: z.number().int().positive().max(2147483646),
    patch,
  }),
]);
export const mutation = z.strictObject({ operations: z.array(operation).min(1).max(20) });
export type Operation = z.output<typeof operation>;
export type Task = z.output<typeof fields> & {
  id: string;
  revision: number;
  source: 'manual' | 'chat' | 'external';
  updatedAt: string;
};
export const chatRequest = z.strictObject({
  timeZone: zone,
  messages: z.array(z.string().trim().min(1).max(1600)).min(1).max(8),
  referenceDate: day.optional(),
});
