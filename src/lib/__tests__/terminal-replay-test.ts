import { describe, expect, it } from '@jest/globals';

import { ReplayBuffer, replayInto } from '../terminal-replay';

describe('ReplayBuffer', () => {
  it('keeps output and sizes in order, starting at the size of a new shell', () => {
    const b = new ReplayBuffer();
    b.push('a');
    b.resize(50, 40);
    b.push('b');
    expect(b.snapshot()).toEqual([[80, 24], 'a', [50, 40], 'b']);
  });

  it('merges sizes without output in between and ignores unchanged ones', () => {
    const b = new ReplayBuffer();
    b.resize(50, 40);
    b.resize(50, 30);
    b.resize(50, 22);
    b.push('a');
    b.resize(50, 22);
    expect(b.snapshot()).toEqual([[80, 24], [50, 22], 'a']);
  });

  it('remembers the size in force when old output is dropped', () => {
    const b = new ReplayBuffer();
    b.push('a');
    b.resize(50, 40);
    const big = 'x'.repeat(200 * 1024);
    b.push(big);
    b.push(big);
    expect(b.snapshot()).toEqual([[50, 40], big]);
  });
});

it('replayInto runs resizes through the write queue, after output still pending', () => {
  const log: string[] = [];
  const queue: (() => void)[] = [() => log.push('pending')];
  const target = {
    write: (d: string | Uint8Array, cb?: () => void) => void queue.push(() => (d.length && log.push(`write ${d}`), cb?.())),
    resize: (c: number, r: number) => void log.push(`resize ${c}x${r}`),
    reset: () => void log.push('reset'),
  };
  replayInto(target, [[80, 24], 'a', [50, 40], 'b'], (s) => Uint8Array.of(s.charCodeAt(0)), () => log.push('done'));
  queue.push(() => log.push('live'));
  queue.forEach((run) => run());
  expect(log).toEqual(['pending', 'reset', 'resize 80x24', 'write 97', 'resize 50x40', 'write 98', 'done', 'live']);
});
