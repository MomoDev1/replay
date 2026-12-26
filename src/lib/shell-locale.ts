import { ssh } from '@/lib/ssh';

const PROBE = 'locale charmap; locale -a';
const PROBE_TIMEOUT_MS = 3000;

/**
 * Picks the LC_CTYPE to start the shell with from the output of `PROBE`, or null to leave the server's as is.
 * Only locales the server lists are used: an unknown name would make its programs fall back to ASCII.
 */
export function pickUtf8Locale(probe: string): string | null {
  const [charmap, ...locales] = probe.split('\n').map((l) => l.trim());
  if (/^utf-?8$/i.test(charmap)) return null;
  const utf8 = locales.filter((l) => /^[\w-]+\.utf-?8$/i.test(l));
  return utf8.find((l) => /^C\./i.test(l)) ?? utf8.find((l) => l.startsWith('en_US.')) ?? utf8[0] ?? null;
}

/**
 * On a server whose locale is not UTF-8, the shell counts the bytes of `➜` or `é` as columns and garbles the
 * line when it redraws it (Tab completion). Call before startShell. Best effort: never fails the connection.
 */
export async function prepareUtf8Shell(sessionId: string) {
  try {
    const native = ssh();
    if (!native.setShellLocale) return;
    const { stdout } = await native.exec(sessionId, PROBE, PROBE_TIMEOUT_MS);
    const locale = pickUtf8Locale(stdout);
    if (locale) native.setShellLocale(sessionId, locale);
  } catch {
    // No `locale` command, exec refused, timeout…: open the shell with the server's own settings.
  }
}
