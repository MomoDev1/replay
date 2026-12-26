import type { Terminal } from '@xterm/xterm';

/**
 * Keyboard edits as the shell must see them: how many characters to erase, then what to type.
 * The shell's cursor sits at the end of the typed text, so everything after the first difference is retyped.
 */
export function diffInput(prev: string, next: string): { erase: number; insert: string } {
  // By code point, so that half an emoji is never erased or sent.
  const a = Array.from(prev);
  const b = Array.from(next);
  let i = 0;
  while (i < a.length && i < b.length && a[i] === b[i]) i++;
  return { erase: a.length - i, insert: b.slice(i).join('') };
}

/**
 * Android keyboards do not send keys: they edit the text field (composition, suggestions, corrections, swipe).
 * xterm.js only sends a composed word once it is finished and cannot replace one already sent, so picking a
 * suggestion duplicated text and Tab ran before the word being typed. Here each edit of the field is sent
 * as it happens, as backspaces and text.
 *
 * `root` is an ancestor of xterm's textarea: capturing there keeps these events from xterm's own handlers.
 * `reset` must be called when the prompt changes by another way than typing (key bar, tab switch).
 */
export function attachAndroidInput(root: HTMLElement, t: Terminal, paste: (text: string) => void) {
  const field = t.textarea!;
  /** Field content the shell already has. */
  let sent = field.value;
  /** Word the keyboard is composing. */
  let composing = '';
  /** Word composed when the field was cleared: some keyboards keep it and write it back with the next letter. */
  let stale = '';

  const reset = () => {
    stale = composing;
    composing = '';
    field.value = '';
    sent = '';
  };

  /** xterm.js also writes to the field (cleared on Enter, blur and paste): that is not typing. */
  const sync = () => {
    sent = field.value;
  };

  const onInput = (e: Event) => {
    e.stopPropagation();
    const value = field.value;
    if (stale) {
      if (!sent && value.length > stale.length && value.startsWith(stale)) sent = stale;
      stale = '';
    }
    const { erase, insert } = diffInput(sent, value);
    sent = value;
    if (erase) t.input('\x7f'.repeat(erase));
    if (!insert) return;
    if (/[\r\n]/.test(insert)) {
      // Enter sent as text by some keyboards, or several lines from the keyboard's clipboard.
      reset();
      if (/^[\r\n]+$/.test(insert)) t.input('\r');
      else paste(insert);
      return;
    }
    t.input(insert);
  };

  const onKeyDown = (e: KeyboardEvent) => {
    if (e.keyCode === 229) {
      e.stopPropagation();
      sync();
      return;
    }
    // Backspace as a real key: let it edit the field, so that suggestions keep matching the prompt.
    const plain = !e.ctrlKey && !e.altKey && !e.metaKey;
    if (e.key === 'Backspace' && plain && field.value && field.selectionStart === field.value.length) {
      e.stopPropagation();
      sync();
    }
  };

  const onComposition = (e: CompositionEvent) => {
    e.stopPropagation();
    composing = e.type === 'compositionend' ? '' : e.data;
  };

  const events = [
    ['input', onInput],
    ['beforeinput', sync],
    ['keydown', onKeyDown],
    ['compositionstart', onComposition],
    ['compositionupdate', onComposition],
    ['compositionend', onComposition],
  ] as [string, EventListener][];
  for (const [type, fn] of events) root.addEventListener(type, fn, true);
  // Keys xterm.js handles itself (Enter, arrows, physical keyboard) move away from the text in the field.
  const keys = t.onKey(reset);

  return {
    reset,
    dispose() {
      for (const [type, fn] of events) root.removeEventListener(type, fn, true);
      keys.dispose();
    },
  };
}
