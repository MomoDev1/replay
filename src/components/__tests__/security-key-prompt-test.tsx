import { beforeEach, expect, it, jest } from '@jest/globals';
import { act, fireEvent, render, screen } from '@testing-library/react-native';
import type { SecurityKeyEvent } from 'relay-ssh';

import { SecurityKeyPrompt } from '@/components/security-key-prompt';

// The native module only exists in a dev build: replace it with one whose events the test emits.
type Listener = (e: SecurityKeyEvent) => void;
const mockListeners = new Set<Listener>();
const mockProvidePin = jest.fn();

jest.mock('relay-ssh', () => ({
  __esModule: true,
  default: {
    addListener: (_name: string, l: Listener) => {
      mockListeners.add(l);
      return { remove: () => mockListeners.delete(l) };
    },
    providePin: (...args: unknown[]) => mockProvidePin(...args),
  },
}));

// Icons are ESM-only (.mjs) and irrelevant here.
jest.mock('lucide-react-native', () => ({ KeyRound: () => null }));

const emit = (e: SecurityKeyEvent) => act(() => mockListeners.forEach((l) => l(e)));
const pinInput = () => screen.getByPlaceholderText('PIN');

async function setup(sessionId: string | null = 's1') {
  const session = { current: sessionId };
  const view = await render(<SecurityKeyPrompt session={session} />);
  return { session, ...view };
}

beforeEach(() => {
  mockListeners.clear();
  mockProvidePin.mockClear();
});

it('shows nothing until the YubiKey asks for something', async () => {
  await setup();
  expect(screen.toJSON()).toBeNull();
});

it('walks through plug in → touch → done', async () => {
  await setup();
  await emit({ sessionId: 's1', state: 'insert' });
  expect(screen.getByText('Branche ta YubiKey en USB-C…')).toBeTruthy();
  await emit({ sessionId: 's1', state: 'touch' });
  expect(screen.getByText('Touche ta YubiKey pour confirmer')).toBeTruthy();
  await emit({ sessionId: 's1', state: 'done' });
  expect(screen.toJSON()).toBeNull();
});

it('ignores events of another session', async () => {
  await setup('s1');
  await emit({ sessionId: 'other', state: 'insert' });
  await emit({ sessionId: 'other', state: 'pin', retries: 8, wrongPin: false });
  expect(screen.toJSON()).toBeNull();
});

it('follows the session ref once connect has resolved', async () => {
  const { session } = await setup(null);
  await emit({ sessionId: 's2', state: 'insert' });
  expect(screen.toJSON()).toBeNull();
  session.current = 's2';
  await emit({ sessionId: 's2', state: 'insert' });
  expect(screen.getByText('Branche ta YubiKey en USB-C…')).toBeTruthy();
});

it('sends the typed PIN with Valider, then waits for the touch', async () => {
  await setup();
  await emit({ sessionId: 's1', state: 'pin', retries: 8, wrongPin: false });
  expect(screen.getByText('Code PIN de la YubiKey')).toBeTruthy();
  expect(screen.getByText('8 essais restants.')).toBeTruthy();
  expect(pinInput().props.secureTextEntry).toBe(true);
  await fireEvent.changeText(pinInput(), '123456');
  await fireEvent.press(screen.getByText('Valider'));
  expect(mockProvidePin).toHaveBeenCalledWith('s1', '123456');
  expect(screen.getByText('Touche ta YubiKey pour confirmer')).toBeTruthy();
});

it('sends the PIN with the keyboard “done” key too', async () => {
  await setup();
  await emit({ sessionId: 's1', state: 'pin', retries: 8, wrongPin: false });
  await fireEvent.changeText(pinInput(), '4321');
  await fireEvent(pinInput(), 'submitEditing');
  expect(mockProvidePin).toHaveBeenCalledWith('s1', '4321');
});

it('refuses a PIN shorter than 4 characters (FIDO minimum)', async () => {
  await setup();
  await emit({ sessionId: 's1', state: 'pin', retries: 8, wrongPin: false });
  await fireEvent.changeText(pinInput(), '123');
  await fireEvent.press(screen.getByText('Valider'));
  await fireEvent(pinInput(), 'submitEditing');
  expect(mockProvidePin).not.toHaveBeenCalled();
});

it('Annuler sends null so the login stops', async () => {
  await setup();
  await emit({ sessionId: 's1', state: 'pin', retries: 8, wrongPin: false });
  await fireEvent.press(screen.getByText('Annuler'));
  expect(mockProvidePin).toHaveBeenCalledWith('s1', null);
});

it('says the PIN was wrong, with the tries left, and clears the field', async () => {
  await setup();
  await emit({ sessionId: 's1', state: 'pin', retries: 8, wrongPin: false });
  await fireEvent.changeText(pinInput(), '0000');
  await fireEvent.press(screen.getByText('Valider'));
  await emit({ sessionId: 's1', state: 'pin', retries: 1, wrongPin: true });
  expect(screen.getByText('Code PIN incorrect. 1 essai restant.')).toBeTruthy();
  expect(pinInput().props.value).toBe('');
});

it('stops listening when unmounted', async () => {
  const { unmount } = await setup();
  expect(mockListeners.size).toBe(1);
  await unmount();
  expect(mockListeners.size).toBe(0);
});
