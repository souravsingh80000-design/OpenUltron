/**
 * Android only: background listening switch, permission dashboard, confirmed
 * phone actions and the emergency stop. Rendered in Settings > Phone.
 */
import { useCallback, useEffect, useState } from 'react';
import {
  emergencyStop,
  errText,
  onWakeEvent,
  openSettings,
  runAction,
  wakeLabel,
  wakeStart,
  wakeStatus,
  wakeStop,
  type ActionKind,
  type WakeStatus,
} from '../lib/phoneAssistant';

/** Live wake-service status: polled while shown, plus native push events. */
export function useWakeStatus(enabled: boolean): [WakeStatus | null, () => void] {
  const [status, setStatus] = useState<WakeStatus | null>(null);
  const refresh = useCallback(() => {
    wakeStatus().then(setStatus, () => setStatus(null));
  }, []);
  useEffect(() => {
    if (!enabled) return;
    refresh();
    const id = setInterval(refresh, 4000);
    let off: (() => void) | undefined;
    let gone = false;
    onWakeEvent((e) => {
      if (e.type === 'state') setStatus((s) => (s ? { ...s, state: e.state, detail: e.detail } : s));
      refresh();
    }).then(
      (u) => (gone ? u() : (off = u)),
      () => undefined,
    );
    return () => {
      gone = true;
      clearInterval(id);
      off?.();
    };
  }, [enabled, refresh]);
  return [status, refresh];
}

/** One line in the HUD while background listening is enabled. */
export function WakePill({ status }: { status: WakeStatus | null }) {
  const label = wakeLabel(status);
  if (!label) return null;
  return (
    <div className={`jv-wake-pill ${status?.state === 'error' ? 'jv-wake-err' : ''}`} role="status" aria-live="polite">
      <span aria-hidden>●</span> {label}
    </div>
  );
}

const yes = (b?: boolean) => (b ? 'allowed' : 'not allowed');

export function PhoneAssistant() {
  const [status, refresh] = useWakeStatus(true);
  const [busy, setBusy] = useState(false);
  const [note, setNote] = useState('');
  const [number, setNumber] = useState('');

  const run = async (what: () => Promise<unknown>, ok?: string) => {
    setBusy(true);
    setNote('');
    try {
      const r = await what();
      setNote(ok ?? (typeof r === 'string' ? r : ''));
    } catch (e) {
      const msg = errText(e);
      if (msg !== 'Cancelled') setNote(msg);
    } finally {
      setBusy(false);
      refresh();
    }
  };

  const act = (kind: ActionKind, target = '') => run(() => runAction(kind, target));
  const on = !!status?.enabled;

  return (
    <div className="jv-phone-assistant">
      <h3>Background listening</h3>
      <label className="jv-check">
        <input
          type="checkbox"
          checked={on}
          disabled={busy || !status}
          onChange={(e) => void run(e.target.checked ? wakeStart : wakeStop)}
        />
        Listen for “Ultron” while I use other apps
      </label>
      <p className="jv-hint">
        {status
          ? `${wakeLabel(status) || 'Off'}${status.detail ? ` — ${status.detail}` : ''}`
          : 'Background listening is only available in the Android app.'}
      </p>
      <p className="jv-hint">
        While on, Android shows a notification with a Stop button. Say “Ultron” or “Ultron, get up”, then tap the
        notification to talk. It pauses while Ultron is open and during calls. Android may not allow the microphone
        when the phone is locked; it never opens itself over the lock screen. Continuous listening uses battery.
      </p>

      <h3>Permissions</h3>
      <ul className="jv-perms">
        <li>
          Microphone: {yes(status?.microphone)}{' '}
          <button className="jv-link-btn" onClick={() => void openSettings('app')}>
            App settings
          </button>
        </li>
        <li>
          Notifications: {yes(status?.notifications)}{' '}
          <button className="jv-link-btn" onClick={() => void openSettings('notifications')}>
            Notification settings
          </button>
        </li>
        <li>
          Battery: if listening stops on its own, set Ultron to “Unrestricted”.{' '}
          <button className="jv-link-btn" onClick={() => void openSettings('battery')}>
            Battery settings
          </button>
        </li>
        <li>
          Phone control (Accessibility): {status?.accessibility ? 'on' : 'off'}{' '}
          <button className="jv-link-btn" onClick={() => void openSettings('accessibility')}>
            Accessibility settings
          </button>
        </li>
      </ul>

      <h3>Phone control</h3>
      <p className="jv-hint">
        Optional, and off until you turn on “Ultron phone control” in Android Settings &gt; Accessibility. It can press
        Back, Home, Recents and open notifications, and it sees only which app is in front. It cannot read your screen,
        type, tap or see passwords. It never acts while a banking, payment, wallet or trading app is open. Calls and
        messages are only prepared: you press Call or Send yourself. Every action asks you first.
      </p>
      {status?.financialAppInFront && <p className="jv-hint">A financial app is in front: phone control is paused.</p>}
      <div className="jv-actions">
        <button className="jv-reset" disabled={busy} onClick={() => void act('back')}>
          Back
        </button>
        <button className="jv-reset" disabled={busy} onClick={() => void act('home')}>
          Home
        </button>
        <button className="jv-reset" disabled={busy} onClick={() => void act('recents')}>
          Recents
        </button>
        <button className="jv-reset" disabled={busy} onClick={() => void act('notifications')}>
          Notifications
        </button>
      </div>
      <label>
        Prepare a call (you press Call)
        <input value={number} onChange={(e) => setNumber(e.target.value)} inputMode="tel" placeholder="+91 98765 43210" />
      </label>
      <button className="jv-reset" disabled={busy || !number.trim()} onClick={() => void act('dial', number.trim())}>
        Open dialer
      </button>

      <button
        className="jv-reset jv-danger"
        disabled={busy}
        onClick={() => void run(emergencyStop, 'Stopped: background listening and phone control are off.')}
      >
        Emergency stop
      </button>
      {note && (
        <p className="jv-hint" role="alert">
          {note}
        </p>
      )}
    </div>
  );
}
