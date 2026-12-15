import { auth } from '../dist/auth.js';
import { database, migrate, Store } from '../dist/store.js';
import { serve } from '../dist/server.js';

const { TASKDECK_TOKENS, TASKDECK_TEST_DATABASE_URL, PORT = 8080 } = process.env;
if (!TASKDECK_TOKENS || !TASKDECK_TEST_DATABASE_URL) throw new Error('Supply private fixture tokens and a disposable local Postgres database.');
const pool = database(TASKDECK_TEST_DATABASE_URL);
await migrate(pool);
const server = serve({
  authenticate: auth(TASKDECK_TOKENS),
  store: new Store(pool),
  provider: async ({ messages }) => {
    const answer = messages.at(-1);
    if (!/6 pm/i.test(answer)) return { question: 'Did you mean 6 AM or 6 PM?', changes: [] };
    return { question: null, changes: [
      {
        kind: 'add', targetId: null, title: 'Review the S-POD PCB', notes: null,
        done: null, deadline: 'time', datePhrase: 'tomorrow', timePhrase: '6 PM',
      },
      {
        kind: 'add', targetId: null, title: 'Send the enclosure photos', notes: null,
        done: null, deadline: 'none', datePhrase: null, timePhrase: null,
      },
    ] };
  },
});
server.listen(Number(PORT), '127.0.0.1', () => console.log('Taskdeck device fixture listening on loopback.'));
for (const signal of ['SIGTERM', 'SIGINT']) {
  process.once(signal, () => server.close(() => void pool.end()));
}
