import { createHash, timingSafeEqual } from 'node:crypto';
import { z } from 'zod';

const credentials = z.array(z.strictObject({
  id: z.string().regex(/^[a-zA-Z0-9_-]{1,48}$/),
  sha256: z.string().regex(/^[a-f0-9]{64}$/),
  scopes: z.array(z.enum(['read', 'write', 'chat'])).min(1),
  client: z.enum(['android', 'external']),
})).min(1);
type Credential = z.output<typeof credentials>[number];

export function auth(config: string) {
  const tokens = credentials.parse(JSON.parse(config));
  if (new Set(tokens.map(token => token.id)).size !== tokens.length ||
      new Set(tokens.map(token => token.sha256)).size !== tokens.length ||
      tokens.some(token => token.client === 'external' && token.scopes.includes('chat'))) {
    throw new Error('Use unique token IDs and hashes. Only Android credentials can have chat scope.');
  }
  const digests = tokens.map(token => ({ token, bytes: Buffer.from(token.sha256, 'hex') }));
  return (header?: string): Credential | undefined => {
    const match = /^Bearer ([a-f0-9]{64})$/.exec(header ?? '');
    if (!match) return;
    const digest = createHash('sha256').update(match[1]).digest();
    let result;
    for (const { token, bytes } of digests) {
      if (timingSafeEqual(digest, bytes)) result = token;
    }
    return result;
  };
}
