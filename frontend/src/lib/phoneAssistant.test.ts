import { beforeEach, describe, expect, it, vi } from 'vitest';
import buildRs from '../../../android/src-tauri/build.rs?raw';
import src from './phoneAssistant.ts?raw';

const invoke = vi.fn();
const addPluginListener = vi.fn();
vi.mock('@tauri-apps/api/core', () => ({ invoke: (...a: unknown[]) => invoke(...a), addPluginListener: (...a: unknown[]) => addPluginListener(...a) }));

import {
  emergencyStop,
  errText,
  onWakeEvent,
  runAction,
  takeWakeCommand,
  wakeLabel,
  wakeStart,
  wakeStop,
  type WakeStatus,
} from './phoneAssistant';

const status = (over: Partial<WakeStatus> = {}): WakeStatus => ({
  enabled: true,
  running: true,
  state: 'listening',
  detail: '',
  onDevice: true,
  microphone: true,
  notifications: true,
  accessibility: false,
  financialAppInFront: false,
  pendingActions: 0,
  ...over,
});

beforeEach(() => {
  invoke.mockReset();
  addPluginListener.mockReset();
});

describe('background listening commands', () => {
  it('uses the plugin commands the native side and the ACL know', async () => {
    invoke.mockResolvedValue(status());
    await wakeStart();
    await wakeStop();
    await emergencyStop();
    expect(invoke.mock.calls.map((c) => c[0])).toEqual([
      'plugin:ultronvoice|wake_start',
      'plugin:ultronvoice|wake_stop',
      'plugin:ultronvoice|emergency_stop',
    ]);
  });

  it('every command used here is allowed by the Rust ACL (build.rs)', () => {
    const used = [...src.matchAll(/\$\{P\}([a-z_]+)/g)].map((m) => m[1]);
    expect(used.length).toBeGreaterThan(5);
    for (const cmd of [...used, 'register_listener', 'remove_listener']) expect(buildRs).toContain(`"${cmd}"`);
  });

  it('surfaces the native refusal text (e.g. notifications denied)', async () => {
    invoke.mockRejectedValue('Allow notifications for Ultron: it only listens in the background while its notification is visible.');
    const err = await wakeStart().catch(errText);
    expect(err).toContain('notification is visible');
  });

  it('returns a pending wake command once, and null when there is none', async () => {
    invoke.mockResolvedValueOnce({ pending: true, command: "what's the weather" });
    invoke.mockResolvedValueOnce({ pending: true, command: '' });
    invoke.mockResolvedValueOnce({ pending: false });
    expect(await takeWakeCommand()).toBe("what's the weather");
    expect(await takeWakeCommand()).toBe(''); // just "Ultron": start listening
    expect(await takeWakeCommand()).toBeNull();
  });

  it('subscribes to native wake events and unsubscribes', async () => {
    const unregister = vi.fn().mockResolvedValue(undefined);
    addPluginListener.mockResolvedValue({ unregister });
    const cb = vi.fn();
    const off = await onWakeEvent(cb);
    expect(addPluginListener).toHaveBeenCalledWith('ultronvoice', 'wake', cb);
    off();
    expect(unregister).toHaveBeenCalled();
  });
});

describe('wakeLabel (visible status in the HUD)', () => {
  it('is empty when the user has not opted in', () => {
    expect(wakeLabel(null)).toBe('');
    expect(wakeLabel(status({ enabled: false, running: false, state: 'off' }))).toBe('');
  });
  it('describes each state', () => {
    expect(wakeLabel(status())).toBe('Background listening on');
    expect(wakeLabel(status({ state: 'paused' }))).toContain('paused');
    expect(wakeLabel(status({ state: 'backoff' }))).toContain('retrying');
    expect(wakeLabel(status({ state: 'error' }))).toContain('stopped');
    expect(wakeLabel(status({ running: false, state: 'starting' }))).toContain('starting');
  });
});

describe('runAction (confirmed phone control)', () => {
  it('asks the user with the native summary before performing', async () => {
    invoke.mockResolvedValueOnce({ token: 't1', summary: 'Open the dialer with 123 (you press Call)', sensitive: true });
    invoke.mockResolvedValueOnce({ message: 'Open the dialer with 123 (you press Call)' });
    const confirm = vi.fn((_q: string) => true);
    const msg = await runAction('dial', '123', '', confirm);
    expect(confirm.mock.calls[0][0]).toContain('you press Call');
    expect(confirm.mock.calls[0][0]).toContain('sensitive');
    expect(invoke.mock.calls[0]).toEqual(['plugin:ultronvoice|control_request', { kind: 'dial', target: '123', text: '' }]);
    expect(invoke.mock.calls[1]).toEqual(['plugin:ultronvoice|control_perform', { token: 't1', confirmed: true }]);
    expect(msg).toContain('dialer');
  });

  it('never performs when the user declines', async () => {
    invoke.mockResolvedValueOnce({ token: 't2', summary: 'Press Back', sensitive: false });
    await expect(runAction('back', '', '', () => false)).rejects.toThrow('Cancelled');
    expect(invoke).toHaveBeenCalledTimes(1);
  });

  it('passes on native refusals (financial apps)', async () => {
    invoke.mockRejectedValueOnce('A financial app is open. Ultron does not act while banking or payment apps are in use.');
    const err = await runAction('home', '', '', () => true).catch(errText);
    expect(err).toContain('financial app');
    expect(invoke).toHaveBeenCalledTimes(1);
  });
});
