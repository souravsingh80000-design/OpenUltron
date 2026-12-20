/**
 * The Android app's link to the desktop Ultron.
 *
 * Synced: the PC answered at the saved Tailscale address with the pairing key,
 * so the phone uses the PC's brain, tools, voice and shared history.
 * Standalone: no PC in reach, so the phone talks to a cloud model with the
 * user's own key, speaks with Android's voice, and queues chat lines to upload
 * to the PC's history on the next sync.
 *
 * On the PC (browser HUD or desktop app) none of this applies: hub() is '' and
 * every call stays same-origin, exactly as before.
 */
import { invoke } from '@tauri-apps/api/core';
import { authHeaders, isTauri } from './api';
import { NEMOTRON_MODEL, NVIDIA_BASE } from './cloudChat';

export type PhoneLink = {
  address: string; // https://my-pc.tail1234.ts.net (from Settings on the PC)
  key: string; // pairing key shown on the PC
  cloudBase: string; // OpenAI-compatible endpoint for standalone mode
  cloudKey: string;
  cloudModel: string;
};

const LINK = 'ultron.phone';
const QUEUE = 'ultron.phone.queue';
const LOCAL = 'ultron.phone.history'; // the phone's own copy, kept across restarts
const LOCAL_MAX = 1000;
const DEFAULTS: PhoneLink = {
  address: '',
  key: '',
  // Fresh installs: NVIDIA Nemotron. Saved settings always win (see loadLink).
  cloudBase: NVIDIA_BASE,
  cloudKey: '',
  cloudModel: NEMOTRON_MODEL,
};

export const onPhone = (): boolean => isTauri() && /Android/i.test(navigator.userAgent);

export function loadLink(): PhoneLink {
  try {
    return { ...DEFAULTS, ...JSON.parse(localStorage.getItem(LINK) || '{}') };
  } catch {
    return DEFAULTS;
  }
}

export function saveLink(l: PhoneLink): void {
  localStorage.setItem(LINK, JSON.stringify({ ...l, address: l.address.trim().replace(/\/+$/, '') }));
}

let synced = false;
export const isSynced = (): boolean => !onPhone() || synced;

/** Prefix for Ultron API calls: '' on the PC, the PC's address on a synced phone. */
export const hub = (): string => (onPhone() && synced ? loadLink().address : '');

/** Is the PC reachable right now? Updates hub(). On sync, uploads queued chat. */
export async function checkLink(): Promise<boolean> {
  if (!onPhone()) return true;
  const { address, key } = loadLink();
  let ok = false;
  if (address && key) {
    try {
      const r = await fetch(`${address}/v1/ultron/phone`, {
        headers: { 'X-Ultron-Phone': key },
        signal: AbortSignal.timeout(3000),
      });
      ok = r.ok;
    } catch {
      ok = false;
    }
  }
  const was = synced;
  synced = ok;
  if (ok && !was) await flushQueue();
  return ok;
}

// ------------------------------------------------------------- shared history
export type HistoryEntry = { id: string; ts: number; role: 'user' | 'ultron'; text: string; from?: string };

function readList(key: string): HistoryEntry[] {
  try {
    const v = JSON.parse(localStorage.getItem(key) || '[]');
    return Array.isArray(v) ? v : [];
  } catch {
    return [];
  }
}

const readQueue = (): HistoryEntry[] => readList(QUEUE);

/** The phone's on-device history: survives restarts and works with no PC. */
export function readLocalHistory(): HistoryEntry[] {
  // Older builds kept standalone chat only in the upload queue: fold it in.
  const seen = new Set<string>();
  return [...readList(LOCAL), ...readQueue()]
    .filter((e) => e && typeof e.text === 'string' && !seen.has(e.id) && seen.add(e.id))
    .sort((a, b) => a.ts - b.ts)
    .slice(-LOCAL_MAX);
}

function appendLocal(entries: HistoryEntry[]): void {
  try {
    localStorage.setItem(LOCAL, JSON.stringify([...readLocalHistory(), ...entries].slice(-LOCAL_MAX)));
  } catch {
    // Storage full: drop the oldest half and try once more.
    const keep = readLocalHistory().slice(-LOCAL_MAX / 2);
    try {
      localStorage.setItem(LOCAL, JSON.stringify([...keep, ...entries]));
    } catch {
      /* give up quietly: chat still works, it just is not remembered */
    }
  }
}

export function clearLocalHistory(): void {
  localStorage.removeItem(LOCAL);
}

async function postHistory(entries: HistoryEntry[], headers: Record<string, string>): Promise<boolean> {
  try {
    const r = await fetch(`${hub()}/v1/ultron/history`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', ...headers },
      body: JSON.stringify({ entries }),
    });
    return r.ok;
  } catch {
    return false;
  }
}

async function flushQueue(): Promise<void> {
  const q = readQueue();
  if (q.length && (await postHistory(q, authHeaders()))) localStorage.removeItem(QUEUE);
}

/** Store one exchange in the shared history (or queue it until the PC is back). */
export async function logTurn(user: string, reply: string): Promise<void> {
  const ts = Date.now() / 1000;
  const from = onPhone() ? 'phone' : 'pc';
  const id = () => `${from}-${crypto.randomUUID()}`;
  const entries: HistoryEntry[] = [
    { id: id(), ts, role: 'user', text: user, from },
    { id: id(), ts: ts + 0.001, role: 'ultron', text: reply, from },
  ];
  if (onPhone()) appendLocal(entries);
  if (isSynced() && (await postHistory(entries, authHeaders()))) return;
  if (onPhone()) localStorage.setItem(QUEUE, JSON.stringify([...readQueue(), ...entries].slice(-400)));
}

export async function fetchHistory(limit = 30): Promise<HistoryEntry[]> {
  if (!isSynced()) return readLocalHistory().slice(-limit);
  try {
    const r = await fetch(`${hub()}/v1/ultron/history?limit=${limit}`, { headers: authHeaders() });
    if (r.ok) return (await r.json()).entries as HistoryEntry[];
  } catch {
    /* fall through */
  }
  return onPhone() ? readLocalHistory().slice(-limit) : [];
}

// ------------------------------------------------- Android speech in and out
// Android's WebView has no Web Speech API, so the app's VoicePlugin (Kotlin)
// uses the phone's own recognizer and text-to-speech.

/** Listen for one sentence. Resolves '' on silence or no match. */
export async function listenOnce(lang: string): Promise<string> {
  const r = await invoke<{ text?: string }>('plugin:ultronvoice|listen', { lang });
  return r?.text ?? '';
}

export async function speakNative(text: string, lang: string): Promise<void> {
  await invoke('plugin:ultronvoice|speak', { text, lang });
}

export function stopNative(): void {
  void invoke('plugin:ultronvoice|stop').catch(() => undefined);
}
