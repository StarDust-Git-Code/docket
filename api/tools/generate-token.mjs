import { createHash, randomBytes } from 'node:crypto';
const [id, client, ...scopes] = process.argv.slice(2);
if (!/^[a-zA-Z0-9_-]{1,48}$/.test(id ?? '') ||
    !['android', 'external'].includes(client) ||
    !scopes.length || scopes.some(scope => !['read', 'write', 'chat'].includes(scope)) ||
    (client === 'external' && scopes.includes('chat'))) {
  console.error('Usage: node api/tools/generate-token.mjs <id> <android|external> <read|write|chat>...');
  process.exit(2);
}
const token = randomBytes(32).toString('hex');
const sha256 = createHash('sha256').update(token).digest('hex');
console.log('Store privately in the client:', token);
console.log('Add this entry to the server token JSON array:', JSON.stringify({ id, client, scopes, sha256 }));
