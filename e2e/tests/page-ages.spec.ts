import { expect, test, type APIRequestContext, type Page } from '../csp-guard';
import * as path from 'path';

// #672: page ages in the SPA move on while their screen stays open, and the
// open page's name — an untitled page is named by its age — follows
// `page-updated` while another session edits it. The browser's clock is the
// test's (`page.clock`), so nothing waits out real minutes.

const storageState = path.resolve(__dirname, '..', '.auth-state.json');

test.describe('page ages', () => {
  test('library card ages move on while the library stays open', async ({ page, request }) => {
    const title = uniqueTitle('card-age');
    const pageId = (await createPage(request, { title })).id;

    await page.clock.install();
    await page.goto('/', { waitUntil: 'load' });
    const age = page
      .locator('li.page-tile', { has: page.getByRole('button', { name: `Open ${title}`, exact: true }) })
      .locator('.page-age');
    await expect(age).toHaveText('just now');

    // The library's tick fires once on the far side of the jump.
    await page.clock.fastForward('10:00');
    await expect(age).toHaveText('10 minutes ago');

    await deletePage(request, pageId);
  });

  test("the open page's name ages and follows page-updated from another session", async ({ page, request, browser }) => {
    const created = await createPage(request, {});
    const madeAt = Date.parse(created.updated_at);

    await page.clock.install();
    await page.goto(`/p/${created.id}`, { waitUntil: 'load' });
    const name = page.locator('.canvas-shell .page-name');
    await expect(name).toHaveText('just now');
    // The library channel is what carries `page-updated`; it opened before
    // the page did, so the page's own channel going live means both are.
    await expect(page.getByText(/Live · seq|Synced · seq/)).toBeVisible({ timeout: 5_000 });

    // Ages: the viewer's tick fires once on the far side of the jump, and
    // time then stands still at exactly 90 s after the page was made.
    await page.clock.pauseAt(madeAt + 90_000);
    await expect(name).toHaveText('2 minutes ago');

    // Another session edits the page. Its new time is at least a couple of
    // seconds after it was made, so against the stopped clock it is under
    // 90 s old: only `page-updated` can make the name "just now" now.
    const sinceMade = Date.now() - madeAt;
    if (sinceMade < 2_000) await new Promise((resolve) => setTimeout(resolve, 2_000 - sinceMade));
    const editor = await browser.newContext({
      baseURL: process.env.BASE_URL,
      ignoreHTTPSErrors: true,
      storageState,
    });
    const editorPage = await editor.newPage();
    await editorPage.goto('/', { waitUntil: 'load' });
    await commitBatch(editorPage, created.id, await realtimeTicket(request));
    await editor.close();

    await expect(name).toHaveText('just now', { timeout: 5_000 });

    await deletePage(request, created.id);
  });
});

async function createPage(ctx: APIRequestContext, data: { title?: string }): Promise<{ id: string; updated_at: string }> {
  const created = await ctx.post('/api/v10/pages', { data });
  expect(created.status()).toBe(201);
  return (await created.json()).page;
}

async function deletePage(ctx: APIRequestContext, pageId: string): Promise<void> {
  const deleted = await ctx.delete(`/api/v10/pages/${pageId}`);
  expect(deleted.status()).toBe(204);
}

async function realtimeTicket(ctx: APIRequestContext): Promise<string> {
  const res = await ctx.post('/api/v10/realtime-ticket');
  expect(res.status()).toBe(200);
  return (await res.json()).ticket;
}

// Commits one stroke over the page channel from `page` (a session of its own,
// with its own real clock) and waits for the server to confirm it.
async function commitBatch(page: Page, pageId: string, ticket: string): Promise<void> {
  const confirmed = await page.evaluate(
    async ({ pageId, ticket, stroke }) => {
      const url = `${location.origin.replace(/^http/, 'ws')}/api/v10/pages/${pageId}/realtime?ticket=${encodeURIComponent(ticket)}`;
      const ws = new WebSocket(url);
      const clientBatchId = `age-edit-${crypto.randomUUID()}`;
      const result = await new Promise<boolean>((resolve) => {
        const timer = setTimeout(() => resolve(false), 5_000);
        ws.addEventListener('error', () => resolve(false));
        ws.addEventListener('message', (event) => {
          const message = JSON.parse(event.data);
          if (message.type === 'welcome') {
            ws.send(JSON.stringify({ type: 'commit-batch', client_batch_id: clientBatchId, strokes: [stroke] }));
          } else if (message.type === 'stroke-batch' && message.client_batch_id === clientBatchId) {
            clearTimeout(timer);
            resolve(true);
          }
        });
      });
      ws.close();
      return result;
    },
    {
      pageId,
      ticket,
      stroke: {
        id: `stroke-${crypto.randomUUID()}`,
        style: {
          tool_kind: 'solid_round',
          style_version: 2,
          parameters: { color: '#006400', width: 2.0, cap_style: 'round', join_style: 'round' },
        },
        points: [
          { x: 5.0, y: 6.0, t: 0 },
          { x: 7.0, y: 8.0, t: 12 },
        ],
      },
    },
  );
  expect(confirmed, 'the edit was committed').toBeTruthy();
}

function uniqueTitle(prefix: string): string {
  return `${prefix}-${Date.now()}-${Math.random().toString(16).slice(2)}`;
}
