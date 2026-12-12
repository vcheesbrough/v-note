import { expect, request as playwrightRequest, test } from '../csp-guard';

// #165: the running server publishes its own HTTP contract as OpenAPI — one
// document per protocol version it serves (`/api/openapi/v10.json`), and one
// for what is outside every version (`/api/openapi.json`). The documents are
// generated from the route tables and pinned in `contracts/openapi/`; the
// Rust suite holds them to the code. These specs hold the *deployed image* to
// serving them, to anyone, at the addresses the handshake leads to.

const HANDSHAKE = '/api/versions';

type Operation = { security?: unknown[]; responses: Record<string, unknown> };
type Document = {
  openapi: string;
  info: { title: string; version: string };
  paths: Record<string, Record<string, Operation>>;
  components?: { schemas?: Record<string, unknown>; securitySchemes?: Record<string, unknown> };
};

async function anonymousContext(baseURL: string | undefined) {
  // No token and no cookie: a contract is read before a client can sign in.
  return playwrightRequest.newContext({
    baseURL,
    ignoreHTTPSErrors: true,
    storageState: { cookies: [], origins: [] },
    extraHTTPHeaders: {},
  });
}

test.describe('OpenAPI documents', () => {
  test('the unversioned document describes the handshake and what never belongs to a version', async ({
    baseURL,
  }) => {
    const anonymous = await anonymousContext(baseURL);
    try {
      const res = await anonymous.get('/api/openapi.json');
      expect(res.status()).toBe(200);
      expect(res.headers()['content-type']).toContain('application/json');
      const document: Document = await res.json();

      expect(document.openapi).toMatch(/^3\.1\./);
      expect(document.info.version).toBe('unversioned');
      for (const path of [
        HANDSHAKE,
        '/health',
        '/auth/login',
        '/auth/callback',
        '/.well-known/assetlinks.json',
        '/api/openapi.json',
        '/api/openapi/{document}',
      ]) {
        expect(document.paths[path], `${path} should be documented`).toBeTruthy();
      }
      expect(document.paths[HANDSHAKE].post).toBeTruthy();
      for (const schema of ['VersionsRequest', 'VersionsResponse', 'VersionNotServed']) {
        expect(document.components?.schemas?.[schema], schema).toBeTruthy();
      }
      // No version's operation lives here: those are in the version's own document.
      for (const path of Object.keys(document.paths)) {
        expect(path, 'a versioned route in the unversioned document').not.toMatch(/^\/api\/v\d/);
      }
    } finally {
      await anonymous.dispose();
    }
  });

  test('every version the handshake lists has its own document, covering its routes', async ({
    baseURL,
  }) => {
    const anonymous = await anonymousContext(baseURL);
    try {
      const handshake = await anonymous.post(HANDSHAKE, { data: { versions: ['v10'] } });
      const served: string[] = (await handshake.json()).versions.map(
        (v: { version: string }) => v.version,
      );
      expect(served).toContain('v10');

      for (const version of served) {
        const res = await anonymous.get(`/api/openapi/${version}.json`);
        expect(res.status(), `${version}'s document`).toBe(200);
        expect(res.headers()['content-type']).toContain('application/json');
        const document: Document = await res.json();

        expect(document.openapi).toMatch(/^3\.1\./);
        expect(document.info.version).toBe(version);
        const root = `/api/${version}`;
        for (const path of Object.keys(document.paths)) {
          expect(path.startsWith(`${root}/`), `${path} belongs to ${version}`).toBeTruthy();
        }
        // The core paths, with the methods the clients use.
        expect(document.paths[`${root}/meta`].get).toBeTruthy();
        expect(document.paths[`${root}/me`].get).toBeTruthy();
        expect(document.paths[`${root}/pages`].get).toBeTruthy();
        expect(document.paths[`${root}/pages`].post).toBeTruthy();
        expect(document.paths[`${root}/pages/{page_id}`].get).toBeTruthy();
        expect(document.paths[`${root}/pages/{page_id}`].delete).toBeTruthy();
        expect(document.paths[`${root}/realtime-ticket`].post).toBeTruthy();

        for (const schema of [
          'MetaResponse',
          'MeResponse',
          'ListPagesResponse',
          'PageResponse',
          'CreatePageRequest',
          'RealtimeTicketResponse',
        ]) {
          expect(document.components?.schemas?.[schema], schema).toBeTruthy();
        }
        // Who may call what: meta is public, the library is not.
        expect(document.paths[`${root}/meta`].get.security).toBeUndefined();
        const listPages = document.paths[`${root}/pages`].get;
        expect(listPages.security).toEqual([{ bearer: [] }, { session_cookie: [] }]);
        expect(Object.keys(listPages.responses)).toEqual(
          expect.arrayContaining(['200', '401', '403', '500']),
        );
      }
    } finally {
      await anonymous.dispose();
    }
  });

  test('what a version document says of a route is what the server does', async ({ baseURL }) => {
    const anonymous = await anonymousContext(baseURL);
    try {
      const document: Document = await (await anonymous.get('/api/openapi/v10.json')).json();
      // Read-only operations with no path parameter, called with no
      // credentials: one that declares credentials refuses, one that does not
      // answers.
      let refused = 0;
      let answered = 0;
      for (const [path, item] of Object.entries(document.paths)) {
        const operation = item.get;
        if (!operation || path.includes('{') || '101' in operation.responses) continue;
        const res = await anonymous.get(path);
        if (operation.security?.length) {
          expect(res.status(), `GET ${path}`).toBe(401);
          refused += 1;
        } else {
          expect(res.status(), `GET ${path}`).toBe(200);
          answered += 1;
        }
      }
      expect(refused).toBeGreaterThan(0);
      expect(answered).toBeGreaterThan(0);
    } finally {
      await anonymous.dispose();
    }
  });

  test('a version that is not served has no document, by name', async ({ request }) => {
    // The same answer the version's routes give, so a retired version's
    // document is never mistaken for a mistyped address.
    const retired = await request.get('/api/openapi/v8.json');
    expect(retired.status()).toBe(426);
    expect(await retired.json()).toEqual({ error: 'version_not_served', version: 'v8' });

    expect((await request.get('/api/openapi/nonsense.json')).status()).toBe(404);
    // Documents are not operations of a version: v10 gained no route for one.
    expect((await request.get('/api/v10/openapi.json')).status()).toBe(404);
  });
});
