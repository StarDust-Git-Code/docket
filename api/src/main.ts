import { auth } from './auth.js';
import { gemini } from './chat.js';
import { serve } from './server.js';
import { database, Store } from './store.js';

const { DATABASE_URL, TASKDECK_TOKENS, GEMINI_API_KEY, GEMINI_MODEL } = process.env;
if (!DATABASE_URL || !TASKDECK_TOKENS) throw new Error('DATABASE_URL and TASKDECK_TOKENS are required.');
let authenticate;
try { authenticate = auth(TASKDECK_TOKENS); } catch { throw new Error('Invalid TASKDECK_TOKENS configuration.'); }
const pool = database(DATABASE_URL);
pool.on('error', () => console.error('Taskdeck lost an idle database connection.'));
const provider = GEMINI_API_KEY && GEMINI_MODEL ? gemini(GEMINI_API_KEY, GEMINI_MODEL) : undefined;
const server = serve({ authenticate, store: new Store(pool), provider });
server.listen(Number(process.env.PORT ?? 8080), process.env.HOST ?? '0.0.0.0', () =>
  console.log('Taskdeck API listening.'));
for (const signal of ['SIGINT', 'SIGTERM']) {
  process.once(signal, () => server.close(() => void pool.end()));
}
