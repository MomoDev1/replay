import { beforeEach, describe, expect, it, jest } from '@jest/globals';

import { pickUtf8Locale, prepareUtf8Shell } from '../shell-locale';

type Exec = (id: string, command: string, timeoutMs: number) => Promise<{ stdout: string; stderr: string; exitCode: number }>;
type SetShellLocale = (id: string, locale: string) => void;
const mockExec = jest.fn<Exec>();
const mockSetShellLocale = jest.fn<SetShellLocale>();
const mockNative: { exec: Exec; setShellLocale?: SetShellLocale } = { exec: mockExec };
jest.mock('@/lib/ssh', () => ({ ssh: () => mockNative }));

describe('pickUtf8Locale', () => {
  it.each([
    ['already UTF-8', 'UTF-8\nC\nC.utf8\nfr_FR.utf8\n', null],
    ['Debian/Ubuntu in C', 'ANSI_X3.4-1968\nC\nC.utf8\nen_US.utf8\nPOSIX\n', 'C.utf8'],
    ['macOS', 'US-ASCII\nfr_FR.UTF-8\nen_US.UTF-8\nC\nPOSIX\n', 'en_US.UTF-8'],
    ['only another language', 'ANSI_X3.4-1968\nC\nPOSIX\nfr_FR.utf8\n', 'fr_FR.utf8'],
    ['no UTF-8 locale installed', 'ANSI_X3.4-1968\nC\nPOSIX\n', null],
    ['no locale command', '', null],
    ['unrelated output', 'Welcome!\nuse C.utf8 please\n', null],
  ])('%s', (_name, probe, expected) => {
    expect(pickUtf8Locale(probe)).toBe(expected);
  });
});

describe('prepareUtf8Shell', () => {
  beforeEach(() => {
    mockExec.mockReset().mockResolvedValue({ stdout: 'ANSI_X3.4-1968\nC.utf8\n', stderr: '', exitCode: 0 });
    mockSetShellLocale.mockReset();
    mockNative.setShellLocale = mockSetShellLocale;
  });

  it('sets the locale of a non UTF-8 server', async () => {
    await prepareUtf8Shell('s1');
    expect(mockSetShellLocale).toHaveBeenCalledWith('s1', 'C.utf8');
  });

  it('does not fail the connection when the probe fails', async () => {
    mockExec.mockRejectedValue(new Error('refused'));
    await expect(prepareUtf8Shell('s1')).resolves.toBeUndefined();
    expect(mockSetShellLocale).not.toHaveBeenCalled();
  });

  it('skips the probe on builds without setShellLocale', async () => {
    delete mockNative.setShellLocale;
    await prepareUtf8Shell('s1');
    expect(mockExec).not.toHaveBeenCalled();
  });
});
