// Tests for api(). fetch is replaced with a fake, so no backend is needed.
import { describe, expect, it, vi } from 'vitest';
import { ApiError, api, apiDownload, setLoggedOutHandler, tokenStore } from './client';

function fakeFetch(status: number, body: unknown) {
  const fetch = vi.fn().mockResolvedValue(new Response(JSON.stringify(body), { status }));
  vi.stubGlobal('fetch', fetch);
  return fetch;
}

describe('api', () => {
  it('adds the /api prefix and returns the answer', async () => {
    const fetch = fakeFetch(200, { status: 'UP' });

    await expect(api('/health')).resolves.toEqual({ status: 'UP' });
    expect(fetch.mock.calls[0][0]).toBe('/api/health');
  });

  it('sends the sign-in token when there is one', async () => {
    const fetch = fakeFetch(200, {});
    tokenStore.set('abc123');

    await api('/portfolios');

    const headers = fetch.mock.calls[0][1].headers as Headers;
    expect(headers.get('Authorization')).toBe('Bearer abc123');
  });

  it("turns the backend's error into an ApiError with the backend's message", async () => {
    fakeFetch(400, { message: 'The file needs a ticker column.' });

    const error = await api('/portfolios/1/holdings/upload').catch((e) => e);

    expect(error).toBeInstanceOf(ApiError);
    expect(error.message).toBe('The file needs a ticker column.');
    expect(error.status).toBe(400);
  });

  it('forgets an expired login and says so, when the backend answers 401', async () => {
    fakeFetch(401, { message: 'Please log in.' });
    tokenStore.set('expired-token');
    const loggedOut = vi.fn();
    setLoggedOutHandler(loggedOut);

    await expect(api('/portfolios')).rejects.toThrow('Please log in.');

    expect(tokenStore.get()).toBeNull();
    expect(loggedOut).toHaveBeenCalledOnce();
  });

  it('does not treat a wrong password as an expired login', async () => {
    fakeFetch(401, { message: 'Wrong email or password.' });
    const loggedOut = vi.fn();
    setLoggedOutHandler(loggedOut);

    await expect(api('/auth/login', { method: 'POST', body: '{}' })).rejects.toThrow('Wrong email or password.');

    expect(loggedOut).not.toHaveBeenCalled();
  });

  it('explains when the backend cannot be reached at all', async () => {
    vi.stubGlobal('fetch', vi.fn().mockRejectedValue(new TypeError('Failed to fetch')));

    await expect(api('/health')).rejects.toThrow('TrueSight could not be reached. Check your connection and try again.');
  });

  it('downloads a file under the given name with the sign-in token', async () => {
    const fetch = vi.fn().mockResolvedValue(new Response('one,two', { status: 200 }));
    vi.stubGlobal('fetch', fetch);
    tokenStore.set('download-token');
    Object.defineProperty(URL, 'createObjectURL', { configurable: true, value: vi.fn() });
    Object.defineProperty(URL, 'revokeObjectURL', { configurable: true, value: vi.fn() });
    const createObjectURL = vi.spyOn(URL, 'createObjectURL').mockReturnValue('blob:csv');
    const revokeObjectURL = vi.spyOn(URL, 'revokeObjectURL').mockImplementation(() => {});
    const click = vi.spyOn(HTMLAnchorElement.prototype, 'click').mockImplementation(() => {});

    await apiDownload('/ai-calls/export?purpose=COMMON_NAMES', 'ai-calls.csv');

    const headers = fetch.mock.calls[0][1].headers as Headers;
    expect(fetch.mock.calls[0][0]).toBe('/api/ai-calls/export?purpose=COMMON_NAMES');
    expect(headers.get('Authorization')).toBe('Bearer download-token');
    expect(createObjectURL).toHaveBeenCalledOnce();
    expect(click).toHaveBeenCalledOnce();
    expect(revokeObjectURL).toHaveBeenCalledWith('blob:csv');
  });

  it('sends what it is given with a download, so a download can ask with a POST', async () => {
    const fetch = vi.fn().mockResolvedValue(new Response('%PDF', { status: 200 }));
    vi.stubGlobal('fetch', fetch);
    Object.defineProperty(URL, 'createObjectURL', { configurable: true, value: vi.fn() });
    Object.defineProperty(URL, 'revokeObjectURL', { configurable: true, value: vi.fn() });
    vi.spyOn(URL, 'createObjectURL').mockReturnValue('blob:pdf');
    vi.spyOn(URL, 'revokeObjectURL').mockImplementation(() => {});
    vi.spyOn(HTMLAnchorElement.prototype, 'click').mockImplementation(() => {});

    await apiDownload('/portfolios/7/briefing', 'Briefing.pdf', { method: 'POST', body: JSON.stringify({ graphPng: 'x' }) });

    const [address, init] = fetch.mock.calls[0];
    expect(address).toBe('/api/portfolios/7/briefing');
    expect(init.method).toBe('POST');
    expect(init.body).toBe('{"graphPng":"x"}');
    expect((init.headers as Headers).get('Content-Type')).toBe('application/json');
  });

  it('saves a download under the name the backend asks for, or the given name when it asks for none', async () => {
    Object.defineProperty(URL, 'createObjectURL', { configurable: true, value: vi.fn() });
    Object.defineProperty(URL, 'revokeObjectURL', { configurable: true, value: vi.fn() });
    vi.spyOn(URL, 'createObjectURL').mockReturnValue('blob:pdf');
    vi.spyOn(URL, 'revokeObjectURL').mockImplementation(() => {});
    const saved: string[] = [];
    vi.spyOn(HTMLAnchorElement.prototype, 'click').mockImplementation(function (this: HTMLAnchorElement) {
      saved.push(this.download);
    });

    vi.stubGlobal(
      'fetch',
      vi.fn().mockResolvedValue(
        new Response('%PDF', { headers: { 'Content-Disposition': 'attachment; filename="Tech-Briefing-2026-11-06.pdf"' } }),
      ),
    );
    await apiDownload('/portfolios/7/briefing', 'Briefing.pdf');
    vi.stubGlobal('fetch', vi.fn().mockResolvedValue(new Response('%PDF')));
    await apiDownload('/portfolios/7/briefing', 'Briefing.pdf');

    expect(saved).toEqual(['Tech-Briefing-2026-11-06.pdf', 'Briefing.pdf']);
  });

  it('turns a refused download into the same ApiError', async () => {
    fakeFetch(403, { message: 'Only analysts can do this.' });

    await expect(apiDownload('/ai-calls/export', 'ai-calls.csv')).rejects.toMatchObject({
      name: 'ApiError',
      status: 403,
      message: 'Only analysts can do this.',
    });
  });
});
