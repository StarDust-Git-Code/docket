# Taskdeck SDK

This package is private-handoff source. Build its npm tarball from the repository root with
`npm ci && npm pack --workspace sdk`, then install that tarball in the authorized integration.
Use a distinct scoped credential and an HTTPS origin.

```ts
import { randomUUID } from 'node:crypto';
import { Taskdeck } from 'taskdeck-sdk';

const agenda = new Taskdeck({
  baseUrl: process.env.TASKDECK_URL!,
  token: process.env.TASKDECK_TOKEN!,
});

// Persist these UUIDs with the host action before calling, including through process restarts.
const taskId = randomUUID();
const addRequest = randomUUID();
const updateRequest = randomUUID();

const added = await agenda.add({
  id: taskId,
  title: 'Review the PCB',
  due: { kind: 'date', date: '2027-01-15' },
}, addRequest);
await agenda.update(added.id, added.revision, { done: true }, updateRequest);
```

For a time-specific deadline supply an ISO timestamp with an offset and the IANA zone,
for example `{ kind: 'time', at: '2027-01-15T18:00:00+05:30', zone: 'Asia/Kolkata' }`.
Use `due: null` to clear a deadline and omit `due` from a patch to keep it.
The server normalizes time-specific timestamps to UTC and retains the original zone.
A date-only value has no time or zone.

A `write` token can add and update tasks by known ID and revision. Add `read` only
if the integration must list or resolve existing tasks. A write response returns
the tasks that action touched. Pass the exact same request ID and payload if the
outcome was uncertain. On a revision conflict, obtain the latest version from
an authorized source and have the host review the intended edit before retrying
with a new request ID. A mutation batch is atomic.

To expose this to an assistant, use the SDK from a trusted tool server. Give the
host two tools with narrowly typed inputs, one for adding tasks and one for
updating known tasks. Keep the token in the tool server's secret store. Have the
host validate user authorization and confirm ambiguous dates before calling.
Keep tool-call IDs mapped to persistent request IDs and add-task IDs. Installing
this package alone does not connect a Dot or grant any assistant access.
