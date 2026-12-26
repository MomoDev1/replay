/** A terminal size: [cols, rows]. */
export type Size = [cols: number, rows: number];
/** What a tab received, in order: base64 output, and the sizes the screen took in between. */
export type ReplayEntry = string | Size;

const MAX_BUFFER = 256 * 1024;
/** Size of a shell until the terminal view reports its own (see startShell). */
export const INITIAL_SIZE: Size = [80, 24];

/**
 * Recent output of a tab. Shells redraw their line at every resize with cursor moves that only make sense at
 * the size of that moment, so sizes are recorded too: replayed at another size, each redraw piles up as a copy.
 */
export class ReplayBuffer {
  private entries: ReplayEntry[] = [];
  private bytes = 0;
  /** Size in force before the first entry. */
  private start: Size = INITIAL_SIZE;
  private last: Size = INITIAL_SIZE;

  push(b64: string) {
    this.entries.push(b64);
    this.bytes += b64.length;
    while (this.bytes > MAX_BUFFER && this.entries.length > 1) {
      const dropped = this.entries.shift()!;
      if (typeof dropped === 'string') this.bytes -= dropped.length;
      else this.start = dropped;
    }
  }

  resize(cols: number, rows: number) {
    if (cols === this.last[0] && rows === this.last[1]) return;
    this.last = [cols, rows];
    // Nothing was printed since the previous size (keyboard animation): only the latest one matters.
    if (Array.isArray(this.entries.at(-1))) this.entries.pop();
    this.entries.push(this.last);
  }

  snapshot(): ReplayEntry[] {
    return [this.start, ...this.entries];
  }
}

type ReplayTarget = {
  write(data: string | Uint8Array, callback?: () => void): void;
  resize(cols: number, rows: number): void;
  reset(): void;
};

/**
 * Wipes the terminal and plays the entries back. xterm queues writes but resizes at once: every step goes
 * through the write queue to stay in order, also with output still pending or arriving meanwhile.
 */
export function replayInto(t: ReplayTarget, entries: ReplayEntry[], decode: (b64: string) => Uint8Array, done: () => void) {
  t.write('', () => t.reset());
  for (const e of entries) {
    if (typeof e === 'string') t.write(decode(e));
    else t.write('', () => t.resize(e[0], e[1]));
  }
  t.write('', done);
}
