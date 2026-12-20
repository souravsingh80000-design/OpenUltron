import { beforeEach, describe, expect, it, vi } from 'vitest';

vi.mock('@tauri-apps/api/core', () => ({ invoke: vi.fn() }));
vi.mock('./api', () => ({ isTauri: () => true, authHeaders: () => ({}) }));

class MemoryStorage {
  store = new Map<string, string>();
  getItem(key: string): string | null {
    return this.store.get(key) ?? null;
  }
  setItem(key: string, value: string): void {
    this.store.set(key, value);
  }
  removeItem(key: string): void {
    this.store.delete(key);
  }
}

let storage: MemoryStorage;

beforeEach(() => {
  vi.resetModules();
  storage = new MemoryStorage();
  vi.stubGlobal('localStorage', storage);
  vi.stubGlobal('navigator', { userAgent: 'Mozilla/5.0 (Linux; Android 14; SM-F721B) wv' });
  // Standalone: no PC paired, so nothing is fetched.
  vi.stubGlobal('fetch', vi.fn(async () => new Response('', { status: 503 })));
});

describe('phone history (standalone)', () => {
  it('keeps chat on the device across reloads', async () => {
    const phone = await import('./phone');
    expect(phone.onPhone()).toBe(true);
    await phone.logTurn('hello', 'hi there');
    await phone.logTurn('time?', 'noon');

    vi.resetModules(); // simulate an app restart: fresh module state, same storage
    const again = await import('./phone');
    const past = await again.fetchHistory(10);
    expect(past.map((e) => e.text)).toEqual(['hello', 'hi there', 'time?', 'noon']);
    expect(past.every((e) => e.from === 'phone')).toBe(true);
  });

  it('keeps local history after the upload queue is flushed', async () => {
    const phone = await import('./phone');
    await phone.logTurn('a', 'b');
    storage.removeItem('ultron.phone.queue'); // what a successful sync does
    expect((await phone.fetchHistory()).map((e) => e.text)).toEqual(['a', 'b']);
  });

  it('folds in chat that older builds only kept in the queue, without duplicates', async () => {
    const old = [{ id: 'phone-1', ts: 1, role: 'user', text: 'legacy', from: 'phone' }];
    storage.setItem('ultron.phone.queue', JSON.stringify(old));
    storage.setItem('ultron.phone.history', JSON.stringify(old));
    const phone = await import('./phone');
    expect(phone.readLocalHistory().map((e) => e.text)).toEqual(['legacy']);
  });

  it('caps the stored history and can be cleared', async () => {
    const many = Array.from({ length: 1200 }, (_, i) => ({ id: `p-${i}`, ts: i, role: 'user', text: `m${i}` }));
    storage.setItem('ultron.phone.history', JSON.stringify(many));
    const phone = await import('./phone');
    const kept = phone.readLocalHistory();
    expect(kept).toHaveLength(1000);
    expect(kept[kept.length - 1]?.text).toBe('m1199');
    phone.clearLocalHistory();
    expect(phone.readLocalHistory()).toEqual([]);
  });

  it('survives corrupt storage', async () => {
    storage.setItem('ultron.phone.history', '{not json');
    const phone = await import('./phone');
    expect(phone.readLocalHistory()).toEqual([]);
  });
});

describe('phone cloud settings', () => {
  it('fresh installs default to NVIDIA Nemotron', async () => {
    const phone = await import('./phone');
    const link = phone.loadLink();
    expect(link.cloudBase).toBe('https://integrate.api.nvidia.com/v1');
    expect(link.cloudModel).toBe('nvidia/nemotron-3.5-lightning-30b-a3b');
    expect(link.cloudKey).toBe('');
  });

  it('never overwrites settings the user already saved', async () => {
    const saved = {
      address: 'https://pc.example.ts.net',
      key: 'pair',
      cloudBase: 'https://openrouter.ai/api/v1',
      cloudKey: 'saved-key',
      cloudModel: 'google/gemini-2.5-flash',
    };
    storage.setItem('ultron.phone', JSON.stringify(saved));
    const phone = await import('./phone');
    expect(phone.loadLink()).toEqual(saved);
  });

  it('keeps a saved key when only some fields were stored', async () => {
    storage.setItem('ultron.phone', JSON.stringify({ cloudKey: 'saved-key' }));
    const phone = await import('./phone');
    const link = phone.loadLink();
    expect(link.cloudKey).toBe('saved-key');
    expect(link.cloudModel).toBe('nvidia/nemotron-3.5-lightning-30b-a3b');
  });
});
