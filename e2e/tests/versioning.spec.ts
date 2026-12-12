import { expect, request as playwrightRequest, test, type Page } from '../csp-guard';

// #404: the API is versioned. A client asks the server which protocol
// versions it serves (`POST /api/versions`), selects one, and from then on
// uses only that version's routes (`/api/v10/…`). These specs hold the deployed
// stack to that from both ends: the server's side of the contract over plain
// HTTP, and the SPA's as a browser sees it.

const HANDSHAKE = '/api/versions';

test.describe('version handshake', () => {
  test('lists the served versions to anyone, whatever the client sends', async ({ baseURL }) => {
    // No token and no cookie: the handshake is the one route a client calls
    // before it can know how a version authenticates.
    const anonymous = await playwrightRequest.newContext({
      baseURL,
      ignoreHTTPSErrors: true,
      storageState: { cookies: [], origins: [] },
      extraHTTPHeaders: {},
    });
    try {
      const asked = await anonymous.post(HANDSHAKE, { data: { versions: ['v10'] } });
      expect(asked.status()).toBe(200);
      const answer = await asked.json();
      expect(answer.versions.map((v: { version: string }) => v.version)).toContain('v10');
      for (const served of answer.versions) {
        expect(served.version).toMatch(/^v[1-9][0-9]*$/);
      }

      // Never a rejection, and never an answer shaped by the client: a client
      // that speaks nothing the server serves, or sends nonsense, is told the
      // same list and decides for itself.
      for (const body of [{ versions: ['v1', 'v9000'] }, { versions: [] }, {}, 'not json']) {
        const res = await anonymous.post(HANDSHAKE, { data: body });
        expect(res.status(), `handshake sent ${JSON.stringify(body)}`).toBe(200);
        expect(await res.json()).toEqual(answer);
      }
    } finally {
      await anonymous.dispose();
    }
  });

  test('a version the server does not serve is refused by name, not as a missing route', async ({
    request,
  }) => {
    for (const [method, path, version] of [
      ['GET', '/api/v8/me', 'v8'],
      // Retired when v10 replaced it (#260): its clients are told so by name.
      ['GET', '/api/v9/pages', 'v9'],
      ['PATCH', '/api/v9/settings/drawing', 'v9'],
      ['GET', '/api/v9000/pages', 'v9000'],
      ['POST', '/api/v8/realtime-ticket', 'v8'],
      ['GET', '/api/v8/pages/page_0/realtime', 'v8'],
    ] as const) {
      const res = await request.fetch(path, { method });
      expect(res.status(), `${method} ${path}`).toBe(426);
      expect(await res.json()).toEqual({ error: 'version_not_served', version });
    }
    // A served version's unknown route is an ordinary 404: the client must
    // be able to tell the two apart.
    expect((await request.get('/api/v10/no-such-operation')).status()).toBe(404);
  });

  // Builds from before the handshake (the Android app up to 0.102) called the
  // API with no version in the path. They are unsupported (#690): that
  // address is no route at all — a 404, not the 426 that would tell them to
  // negotiate — while what a client reads before it has a version still
  // answers under `/api`.
  test('an operation path that names no version is not served', async ({ request }) => {
    for (const [method, path] of [
      ['GET', '/api/meta'],
      ['GET', '/api/pages'],
      ['POST', '/api/pages'],
      ['GET', '/api/bin'],
      ['POST', '/api/realtime-ticket'],
    ] as const) {
      const res = await request.fetch(path, { method, data: method === 'POST' ? {} : undefined });
      expect(res.status(), `${method} ${path}`).toBe(404);
    }
    expect((await request.get('/api/v10/meta')).status()).toBe(200);
    expect((await request.post(HANDSHAKE, { data: { versions: ['v10'] } })).status()).toBe(200);
    for (const path of ['/api/openapi.json', '/api/openapi/v10.json']) {
      expect((await request.get(path)).status(), path).toBe(200);
    }
  });
});

test.describe('SPA on a negotiated version', () => {
  test('handshakes first and then uses only the selected version', async ({ page, request }) => {
    const title = `versioned-${Date.now()}`;
    const created = await request.post('/api/v10/pages', { data: { title } });
    expect(created.status()).toBe(201);
    const pageId = (await created.json()).page.id;
    const calls = recordApiCalls(page);
    try {
      await page.goto('/', { waitUntil: 'load' });
      const tile = page.getByRole('button', { name: `Open ${title}`, exact: true });
      await expect(tile).toBeVisible();
      await tile.click();
      await expect(page.getByLabel('Read-only ink canvas')).toBeVisible();
      // Both realtime channels have been opened by now: the library's on the
      // library, the page's on the viewer.
      await expect
        .poll(() => calls.filter((call) => call.startsWith('WS ')).length)
        .toBeGreaterThanOrEqual(2);

      expect(calls[0], 'the first API call of the page').toBe(`POST ${HANDSHAKE}`);
      expect(calls.filter((call) => call === `POST ${HANDSHAKE}`), 'one handshake').toHaveLength(1);
      const elsewhere = calls.slice(1).filter((call) => !/^(\w+) \/api\/v10\//.test(call));
      expect(elsewhere, 'API calls outside the negotiated version').toEqual([]);
      expect(calls).toContain('WS /api/v10/realtime');
      expect(calls).toContain(`WS /api/v10/pages/${pageId}/realtime`);
    } finally {
      await request.delete(`/api/v10/pages/${pageId}`);
      await request.delete(`/api/v10/bin/${pageId}`);
    }
  });

  test('with no version in common it says so and calls nothing', async ({ page }) => {
    // A server that has moved on to a version this build has never heard of
    // — what a tab left open across enough deploys would meet.
    await page.route(`**${HANDSHAKE}`, (route) =>
      route.fulfill({ json: { versions: [{ version: 'v9000' }] } }),
    );
    const calls = recordApiCalls(page);

    await page.goto('/', { waitUntil: 'load' });

    const banner = page.getByTestId('version-banner');
    await expect(banner).toBeVisible();
    await expect(banner).toContainText('out of date');
    // Both lists, so a report of this names what each side speaks.
    await expect(banner).toContainText('v10');
    await expect(banner).toContainText('v9000');
    await expect(banner.getByRole('button', { name: 'Reload' })).toBeVisible();
    expect(calls.filter((call) => call !== `POST ${HANDSHAKE}`), 'API calls without a version').toEqual([]);

    // Reload fetches the page again — here, against a server that serves v10.
    await page.unroute(`**${HANDSHAKE}`);
    await banner.getByRole('button', { name: 'Reload' }).click();
    await expect(page.getByLabel('Page library')).toBeVisible();
    await expect(page.getByTestId('version-banner')).toHaveCount(0);
  });

  // A server from before the handshake has no such route. Where it serves the
  // SPA its static fallback answers only GET, so the handshake's POST is a
  // 405 (a 404 where it serves no SPA). Either way it speaks only the
  // unversioned protocol, which this page does not.
  for (const status of [405, 404]) {
    test(`a server with no handshake (${status}) is an incompatible server`, async ({ page }) => {
      await page.route(`**${HANDSHAKE}`, (route) => route.fulfill({ status, body: '' }));
      const calls = recordApiCalls(page);

      await page.goto('/', { waitUntil: 'load' });

      await expect(page.getByTestId('version-banner')).toBeVisible();
      expect(calls.filter((call) => call !== `POST ${HANDSHAKE}`), 'API calls without a version').toEqual([]);
    });
  }

  test('a version retired mid-session is negotiated again, once, and the call repeated', async ({
    page,
  }) => {
    // The first library listing is refused as if v10 had just been retired;
    // the handshake still lists it (the deploy raced the request).
    let refused = 0;
    await page.route('**/api/v10/pages', async (route) => {
      if (route.request().method() === 'GET' && refused === 0) {
        refused += 1;
        await route.fulfill({ status: 426, json: { error: 'version_not_served', version: 'v10' } });
      } else {
        await route.fallback();
      }
    });
    const calls = recordApiCalls(page);

    await page.goto('/', { waitUntil: 'load' });

    await expect(page.getByLabel('Page library')).toBeVisible();
    await expect.poll(() => calls.filter((call) => call === 'GET /api/v10/pages').length).toBeGreaterThanOrEqual(2);
    expect(refused).toBe(1);
    expect(calls.filter((call) => call === `POST ${HANDSHAKE}`), 'the first handshake and one more').toHaveLength(2);
    await expect(page.getByTestId('version-banner')).toHaveCount(0);
  });

  test('a server that keeps refusing the version it lists stops the page instead of looping', async ({
    page,
  }) => {
    await page.route('**/api/v10/**', (route) =>
      route.fulfill({ status: 426, json: { error: 'version_not_served', version: 'v10' } }),
    );
    const calls = recordApiCalls(page);

    await page.goto('/', { waitUntil: 'load' });

    await expect(page.getByTestId('version-banner')).toBeVisible();
    // Settled: nothing keeps asking once the page has said it is out of date.
    const settled = calls.length;
    await page.waitForTimeout(3_000);
    expect(calls.length, `calls after the banner: ${calls.slice(settled).join(', ')}`).toBe(settled);
  });
});

/// Every request and WebSocket the page opens under `/api/`, as
/// `METHOD path` (`WS path` for a socket), in order.
function recordApiCalls(page: Page): string[] {
  const calls: string[] = [];
  page.on('request', (req) => {
    const path = new URL(req.url()).pathname;
    if (path.startsWith('/api/')) calls.push(`${req.method()} ${path}`);
  });
  page.on('websocket', (socket) => {
    const path = new URL(socket.url()).pathname;
    if (path.startsWith('/api/')) calls.push(`WS ${path}`);
  });
  return calls;
}
