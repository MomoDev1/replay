import { describe, expect, it } from '@jest/globals';
import type { Terminal } from '@xterm/xterm';

import { attachAndroidInput, diffInput } from '../android-input';

describe('diffInput', () => {
  it('sends only what was added', () => {
    expect(diffInput('hel', 'hello ')).toEqual({ erase: 0, insert: 'lo ' });
  });

  it('erases then retypes a word replaced by a suggestion', () => {
    expect(diffInput('git statsu', 'git status ')).toEqual({ erase: 2, insert: 'us ' });
  });

  it('counts an emoji as one character', () => {
    expect(diffInput('a😁', 'a😀')).toEqual({ erase: 1, insert: '😀' });
  });
});

describe('attachAndroidInput', () => {
  function setup() {
    const handlers: Record<string, (e: unknown) => void> = {};
    const field = { value: '', selectionStart: 0 };
    const out: string[] = [];
    const pasted: string[] = [];
    const root = { addEventListener: (type: string, fn: (e: unknown) => void) => (handlers[type] = fn), removeEventListener: () => {} };
    const term = { textarea: field, input: (d: string) => out.push(d), onKey: () => ({ dispose: () => {} }) };
    const keyboard = attachAndroidInput(root as unknown as HTMLElement, term as unknown as Terminal, (s) => pasted.push(s));
    const fire = (type: string, data = '') => handlers[type]({ type, data, stopPropagation: () => {} });
    const compose = (word: string, value = word) => {
      fire('beforeinput');
      fire('compositionupdate', word);
      field.value = value;
      fire('input');
    };
    return { field, out, pasted, keyboard, fire, compose };
  }

  it('sends the word while it is being composed, then its replacement', () => {
    const { out, compose } = setup();
    compose('hl');
    compose('hello');
    expect(out).toEqual(['hl', '\x7f', 'ello']);
  });

  it('does not resend a word the keyboard writes back after a reset', () => {
    const { out, keyboard, compose } = setup();
    compose('he');
    keyboard.reset();
    compose('hex');
    expect(out).toEqual(['he', 'x']);
  });

  it('sends a newline as Enter and several lines as a paste', () => {
    const { field, out, pasted, fire } = setup();
    field.value = '\n';
    fire('input');
    field.value = 'a\nb';
    fire('input');
    expect(out).toEqual(['\r']);
    expect(pasted).toEqual(['a\nb']);
    expect(field.value).toBe('');
  });
});
