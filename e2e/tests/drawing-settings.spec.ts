import { expect, test, type APIRequestContext, type Page } from '../csp-guard';

// The user's drawing settings (#260), against the running stack: the pen and
// the paper new pages start with belong to the user, not to a device. The
// Android app is the only client that uses them, so its side is driven here
// the way it drives the server — the real HTTP API for a device that changes
// a setting, and a real library channel, opened as the app opens it
// (`drawing_settings=true`), for a device that is merely open.
//
// The stack's database outlives a test and the settings are the test user's,
// so each test names its own client and puts the defaults back when it ends.

const SETTINGS = '/api/v10/settings/drawing';

test.describe('drawing settings', () => {
  test('a change on one device reaches the user\'s other open device, and a new one', async ({ page, request }) => {
    const deviceA = clientId();
    await page.goto('/', { waitUntil: 'load' });
    try {
      // Device B is open and does nothing from here on.
      await openLibraryChannel(page, request, 'b', '?drawing_settings=true');
      const before = await settings(request);

      // The pen, changed on device A.
      const penChanged = await request.patch(SETTINGS, { data: { client_id: deviceA, client_seq: 1, tools: [pen('#B91C1C', 8.0)] } });
      expect(penChanged.status()).toBe(200);
      expect((await penChanged.json()).revision, 'the change was applied').toBe(before.revision + 1);
      const penEvent = await awaitMessage(page, 'b', (m) => m.type === 'drawing-settings-changed');
      expect(penEvent.settings.tools, 'device B has the new pen with no action there').toEqual([pen('#B91C1C', 8.0)]);
      expect(penEvent.settings.new_page_paper, 'and the paper it had').toBe(before.new_page_paper);
      expect(penEvent.settings.revision).toBe(before.revision + 1);

      // The paper new pages start with, changed on device A.
      const paperChanged = await request.patch(SETTINGS, { data: { client_id: deviceA, client_seq: 2, new_page_paper: 'squared-large' } });
      expect(paperChanged.status()).toBe(200);
      const paperEvent = await awaitMessage(page, 'b', (m) => m.type === 'drawing-settings-changed');
      expect(paperEvent.settings.new_page_paper, 'device B has the new paper').toBe('squared-large');
      expect(paperEvent.settings.tools, 'and still the new pen').toEqual([pen('#B91C1C', 8.0)]);
      expect(paperEvent.settings.revision).toBe(before.revision + 2);

      // A device that has never seen them — a fresh install, or one whose
      // app data was cleared — reads both from the server.
      expect(await settings(request)).toEqual({
        revision: before.revision + 2,
        tools: [pen('#B91C1C', 8.0)],
        new_page_paper: 'squared-large',
      });
    } finally {
      await restoreDefaults(request);
    }
  });

  test('an older update arriving late, or an invalid one, changes nothing', async ({ request }) => {
    const device = clientId();
    try {
      const newer = await request.patch(SETTINGS, { data: { client_id: device, client_seq: 5, tools: [pen('#1E3A8A', 2.5)] } });
      expect(newer.status()).toBe(200);
      const held = await newer.json();

      // The update the device made before that one, delivered after it.
      const late = await request.patch(SETTINGS, {
        data: { client_id: device, client_seq: 4, tools: [pen('#B91C1C', 8.0)], new_page_paper: 'ruled-wide' },
      });
      expect(late.status(), 'answered, not refused: the device is told what stands').toBe(200);
      expect(await late.json()).toEqual(held);
      // The same update again, as a retry whose answer was lost sends it.
      const retried = await request.patch(SETTINGS, { data: { client_id: device, client_seq: 5, tools: [pen('#B91C1C', 8.0)] } });
      expect(await retried.json()).toEqual(held);

      for (const [why, body] of [
        ['a colour that is not canonical', { client_id: device, client_seq: 6, tools: [pen('red', 4.0)] }],
        ['a width out of range', { client_id: device, client_seq: 6, tools: [pen('#B91C1C', 400.0)] }],
        ['a paper that does not exist', { client_id: device, client_seq: 6, new_page_paper: 'graph' }],
        ['a tool that does not exist', { client_id: device, client_seq: 6, tools: [{ ...pen('#B91C1C', 4.0), id: 'crayon' }] }],
        ['nothing to change', { client_id: device, client_seq: 6 }],
      ] as const) {
        const refused = await request.patch(SETTINGS, { data: body });
        expect(refused.status(), why).toBe(422);
      }
      expect(await settings(request), 'the server still has what it had').toEqual(held);
    } finally {
      await restoreDefaults(request);
    }
  });

  test('the web app neither loads the settings nor subscribes to them', async ({ page, request }) => {
    const device = clientId();
    const requests: string[] = [];
    const channels: string[] = [];
    const frames: Message[] = [];
    page.on('request', (req) => requests.push(new URL(req.url()).pathname));
    page.on('websocket', (socket) => {
      const url = new URL(socket.url());
      if (url.pathname !== '/api/v10/realtime') return;
      channels.push(url.search);
      socket.on('framereceived', (frame) => frames.push(JSON.parse(String(frame.payload))));
    });
    let pageId: string | undefined;
    try {
      await page.goto('/', { waitUntil: 'load' });
      await expect.poll(() => channels.length, 'the library channel opens').toBeGreaterThan(0);

      // The user changes both settings on a device while the web app is open…
      const changed = await request.patch(SETTINGS, {
        data: { client_id: device, client_seq: 1, tools: [pen('#B91C1C', 8.0)], new_page_paper: 'ruled-narrow' },
      });
      expect(changed.status()).toBe(200);
      // …and then makes a page, which the web app is told about. The settings
      // change was published first, so had the web app been sent it, it would
      // have arrived by now.
      const title = `settings-sentinel-${Date.now()}`;
      const created = await request.post('/api/v10/pages', { data: { title } });
      expect(created.status()).toBe(201);
      pageId = (await created.json()).page.id;
      await expect(page.getByRole('button', { name: `Open ${title}`, exact: true })).toBeVisible();
      await expect.poll(() => frames.some((m) => m.type === 'page-created' && m.page.id === pageId)).toBe(true);

      expect(frames.filter((m) => m.type === 'drawing-settings-changed'), 'settings events sent to the web app').toEqual([]);
      for (const search of channels) {
        expect(search, 'the web app does not ask for settings events').not.toContain('drawing_settings');
      }
      expect(requests.filter((path) => path.includes('/settings')), 'settings requests made by the web app').toEqual([]);
    } finally {
      if (pageId) {
        await request.delete(`/api/v10/pages/${pageId}`);
        await request.delete(`/api/v10/bin/${pageId}`);
      }
      await restoreDefaults(request);
    }
  });
});

type Message = Record<string, any>;

/// An installation id as the app mints one: fresh per test, so its counter
/// starts over whatever earlier runs left in the stack's database.
function clientId(): string {
  return crypto.randomUUID();
}

function pen(color: string, width: number): Message {
  return {
    id: 'pen',
    style: {
      tool_kind: 'solid_round',
      style_version: 2,
      parameters: { color, width, cap_style: 'round', join_style: 'round' },
    },
  };
}

async function settings(request: APIRequestContext): Promise<Message> {
  const res = await request.get(SETTINGS);
  expect(res.status()).toBe(200);
  return res.json();
}

/// What a user who never changed anything has, for the tests that follow.
async function restoreDefaults(request: APIRequestContext) {
  await request.patch(SETTINGS, {
    data: { client_id: clientId(), client_seq: 1, tools: [pen('#006400', 4.0)], new_page_paper: 'none' },
  });
}

/// Opens a library channel named `name` in the page's context (a ticket, as a
/// browser must), collecting its messages on `window.__settingsMessages[name]`.
async function openLibraryChannel(page: Page, request: APIRequestContext, name: string, query: string) {
  const res = await request.post('/api/v10/realtime-ticket');
  expect(res.status()).toBe(200);
  const ticket: string = (await res.json()).ticket;
  const opened = await page.evaluate(
    async ({ name, query, ticket }) => {
      const w = window as any;
      w.__settingsMessages ??= {};
      w.__settingsMessages[name] = [];
      const ws = new WebSocket(
        `${location.origin.replace(/^http/, 'ws')}/api/v10/realtime${query}&ticket=${encodeURIComponent(ticket)}`,
      );
      ws.addEventListener('message', (event) => w.__settingsMessages[name].push(JSON.parse(event.data)));
      return new Promise<boolean>((resolve) => {
        ws.addEventListener('open', () => resolve(true));
        ws.addEventListener('error', () => resolve(false));
      });
    },
    { name, query, ticket },
  );
  expect(opened, `library channel ${name} opens`).toBe(true);
}

/// The first message on channel `name` that `matches` accepts, removed from
/// its queue so a later wait sees the next one.
async function awaitMessage(page: Page, name: string, matches: (message: Message) => boolean): Promise<Message> {
  let found: Message | undefined;
  await expect
    .poll(
      async () => {
        const messages: Message[] = await page.evaluate((name) => (window as any).__settingsMessages[name], name);
        const index = messages.findIndex(matches);
        if (index < 0) return false;
        found = messages[index];
        await page.evaluate(({ name, index }) => (window as any).__settingsMessages[name].splice(index, 1), { name, index });
        return true;
      },
      { timeout: 10_000 },
    )
    .toBe(true);
  return found!;
}
