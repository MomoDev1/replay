import { NativeModule, requireOptionalNativeModule } from 'expo';

import type { AuthOptions, ConnectOptions, ConnectResult, ExecResult, GeneratedKey, KeyInfo, RelaySshModuleEvents } from './RelaySsh.types';

declare class RelaySshModule extends NativeModule<RelaySshModuleEvents> {
  connect(opts: ConnectOptions): Promise<ConnectResult>;
  authenticate(sessionId: string, opts: AuthOptions): Promise<void>;
  /** LC_CTYPE sent by the next startShell; the server may ignore it (AcceptEnv). Absent on older builds. */
  setShellLocale?(sessionId: string, locale: string): void;
  startShell(sessionId: string, cols: number, rows: number): Promise<void>;
  /** `data` is base64. */
  write(sessionId: string, data: string): Promise<void>;
  resize(sessionId: string, cols: number, rows: number): Promise<void>;
  /** Runs a command on a separate channel of the connection and waits for it to exit. */
  exec(sessionId: string, command: string, timeoutMs: number | null): Promise<ExecResult>;
  disconnect(sessionId: string): Promise<void>;
  /** Android only: closes shells idle for `minutes`, even in the background where JS timers are paused; null = never. */
  setIdleTimeout?(minutes: number | null): void;
  /** Android only: answers an `onSecurityKey` "pin" event with the YubiKey PIN; null cancels. */
  providePin(sessionId: string, pin: string | null): void;
  /** Android only: runs `command` with the device's /system/bin/sh in `cwd`. Absent on iOS and older builds. */
  localExec?(token: string, command: string, cwd: string, timeoutMs: number | null): Promise<ExecResult>;
  /** Android only: kills a running localExec. */
  localKill?(token: string): Promise<void>;
  generateKey(comment: string): Promise<GeneratedKey>;
  inspectKey(privateKey: string, passphrase: string | null): Promise<KeyInfo>;
  /** Android only: creates a FIDO key on the YubiKey plugged in over USB (progress: onSecurityKey, sessionId "generate"). */
  generateSecurityKey(comment: string, pin: string | null): Promise<GeneratedKey & { type: string }>;
}

// Implemented on Android (sshj) and iOS (SwiftNIO SSH); null on web and in Expo Go so the app still boots.
export default requireOptionalNativeModule<RelaySshModule>('RelaySsh');
