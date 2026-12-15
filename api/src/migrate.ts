import { database, migrate } from './store.js';

const url = process.env.DATABASE_URL;
if (!url) throw new Error('DATABASE_URL is required.');
const pool = database(url);
try {
  await migrate(pool);
  console.log('Taskdeck database migration complete.');
} catch {
  console.error('Taskdeck database migration failed. Check DATABASE_URL and connectivity.');
  process.exitCode = 1;
} finally {
  await pool.end();
}
