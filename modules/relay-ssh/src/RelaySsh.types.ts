export type SshErrorCode = 'DNS' | 'TIMEOUT' | 'REFUSED' | 'AUTH_FAILED' | 'HOST_KEY_MISMATCH' | 'BAD_KEY' | 'NO_SESSION' | 'NO_SHELL' | 'UNSUPPORTED' | 'SSH' | 'PIN_REQUIRED' | 'PIN_INVALID' | 'PIN_BLOCKED' | 'PIN_NOT_SET';

export type ConnectOptions = { host: string; port: number; knownFingerprint?: string | null; timeoutMs?: number };
export type ConnectResult = { sessionId: string; fingerprint: string; latencyMs: number };
export type AuthOptions = { user: string; password?: string; privateKey?: string; passphrase?: string };
export type GeneratedKey = { privateKey: string; publicKey: string; fingerprint: string };
export type ExecResult = { stdout: string; stderr: string; exitCode: number };
export type KeyInfo ={ type: string; publicKey: string; fingerprint: string };

export type SecurityKeyState = 'insert' | 'pin' | 'touch' | 'done';

/** `retries` and `wrongPin` come with the `pin` state. */
export type SecurityKeyEvent = { sessionId: string; state: SecurityKeyState; retries?: number | null; wrongPin?: boolean };

export type RelaySshModuleEvents = {
  onData: (e: { sessionId: string; data: string }) => void;
  onClose: (e: { sessionId: string; reason: string | null }) => void;
  /** Android only: progress of a YubiKey (FIDO `sk-` key) signature during `authenticate`. */
  onSecurityKey: (e: SecurityKeyEvent) => void;
};
