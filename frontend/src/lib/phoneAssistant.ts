/**
 * The Android app's native assistant features (Kotlin VoicePlugin):
 *  - opt-in background listening for "Ultron" (a microphone foreground
 *    service with a visible notification and a Stop action), and
 *  - permission-based phone control through an opt-in accessibility service,
 *    where every action is confirmed and financial apps are off limits.
 *
 * Only meaningful when onPhone(). The native side enforces the rules; this
 * module only asks, and shows the user what will happen.
 */
import { addPluginListener, invoke } from '@tauri-apps/api/core';

const P = 'plugin:ultronvoice|';

export type WakeStatus = {
  enabled: boolean; // the user's switch (remembered across restarts)
  running: boolean; // the foreground service is alive
  state: 'off' | 'starting' | 'listening' | 'paused' | 'backoff' | 'error' | string;
  detail: string;
  onDevice: boolean;
  microphone: boolean;
  notifications: boolean;
  accessibility: boolean;
  financialAppInFront: boolean;
  pendingActions: number;
};

export type WakeEvent =
  | { type: 'state'; state: string; detail: string }
  | { type: 'wake'; command: string };

/** Tauri rejects with the native message as a plain string. */
export const errText = (e: unknown): string =>
  typeof e === 'string' ? e : e instanceof Error ? e.message : String(e ?? 'unknown error');

export const wakeStart = () => invoke<WakeStatus>(`${P}wake_start`);
export const wakeStop = () => invoke<WakeStatus>(`${P}wake_stop`);
export const wakeStatus = () => invoke<WakeStatus>(`${P}wake_status`);
export const emergencyStop = () => invoke<WakeStatus>(`${P}emergency_stop`);

export type SettingsTarget = 'app' | 'notifications' | 'accessibility' | 'battery';
export const openSettings = (target: SettingsTarget) => invoke<void>(`${P}open_settings`, { target });

/**
 * What was said after "Ultron" while the app was in the background, once.
 * null: nothing pending. '': just the wake phrase (start listening).
 */
export async function takeWakeCommand(): Promise<string | null> {
  const r = await invoke<{ pending: boolean; command?: string }>(`${P}wake_take_pending`);
  return r?.pending ? (r.command ?? '') : null;
}

/** Subscribe to native wake-service events. Returns an unsubscribe function. */
export async function onWakeEvent(cb: (e: WakeEvent) => void): Promise<() => void> {
  const listener = await addPluginListener<WakeEvent>('ultronvoice', 'wake', cb);
  return () => void listener.unregister().catch(() => undefined);
}

export type ActionKind = 'home' | 'back' | 'recents' | 'notifications' | 'open_app' | 'dial' | 'message' | 'open_settings';

/**
 * Ask for an action, show the user exactly what it does, and perform it only
 * if they say yes. The native side refuses financial apps, malformed numbers
 * and codes/PINs in messages, and expires the confirmation after a minute.
 */
export async function runAction(
  kind: ActionKind,
  target = '',
  text = '',
  confirm: (question: string) => boolean = (q) => window.confirm(q),
): Promise<string> {
  const req = await invoke<{ token: string; summary: string; sensitive: boolean }>(`${P}control_request`, {
    kind,
    target,
    text,
  });
  const question = `${req.summary}\n\n${req.sensitive ? 'This is a sensitive action. ' : ''}Allow Ultron to do this?`;
  if (!confirm(question)) throw new Error('Cancelled');
  const r = await invoke<{ message: string }>(`${P}control_perform`, { token: req.token, confirmed: true });
  return r?.message ?? 'Done';
}

/** A short line for the HUD. */
export function wakeLabel(s: WakeStatus | null): string {
  if (!s || !s.enabled) return '';
  if (s.state === 'error') return 'Background listening stopped';
  if (!s.running) return 'Background listening: starting';
  if (s.state === 'paused') return 'Background listening: paused while open';
  if (s.state === 'backoff') return 'Background listening: retrying';
  return 'Background listening on';
}
