import { afterEach, describe, expect, it, vi } from 'vitest';
import { ChatService, RunHandlers, Usage } from '../chat/chat.service';
import { CompareLane, LaneMessage, metrics, saving, totals } from './compare-lane';

const USAGE: Usage = {
  modelCalls: 2,
  inputTokens: 12000,
  cachedTokens: 8000,
  outputTokens: 450,
  reasoningTokens: 300,
};

/** A ChatService whose runs are driven by the test. */
function fakeApi() {
  const runs: RunHandlers[] = [];
  const api = {
    start: vi.fn(async (_message: string, sessionId: string | null) => ({
      runId: `r${api.start.mock.calls.length}`,
      session: { id: sessionId ?? 'new', title: 'T', createdAt: '' },
    })),
    watch: vi.fn((_runId: string, handlers: RunHandlers) => {
      runs.push(handlers);
      return () => undefined;
    }),
    interrupt: vi.fn(async () => undefined),
  };
  return { api: api as unknown as ChatService, calls: api, runs };
}

describe('CompareLane', () => {
  afterEach(() => vi.restoreAllMocks());

  it('answers every message in its own mode, in a conversation of its own', async () => {
    const { api, calls, runs } = fakeApi();
    const lane = new CompareLane('code', api);

    await lane.send('Bonjour', { model: 'm', reasoningEffort: 'low' });
    runs[0].text('Salut');
    runs[0].usage!(USAGE);
    runs[0].done(false);
    await lane.send('Encore', null);

    expect(calls.start.mock.calls[0]).toEqual([
      'Bonjour',
      null,
      { model: 'm', reasoningEffort: 'low' },
      'code',
    ]);
    expect(calls.start.mock.calls[1]).toEqual(['Encore', 'new', null, 'code']);
    const reply = lane.messages()[1];
    expect(reply.content).toBe('Salut');
    expect(reply.usage).toEqual(USAGE);
    expect(reply.seconds).toBeGreaterThanOrEqual(0);
  });

  it('stops following its run once the run is over', async () => {
    const { api, runs } = fakeApi();
    const lane = new CompareLane('classic', api);

    await lane.send('Bonjour', null);
    expect(lane.streaming()).toBe(true);
    runs[0].failed('Le modèle a échoué.');

    expect(lane.streaming()).toBe(false);
    expect(lane.messages()[1]).toMatchObject({ content: 'Le modèle a échoué.', error: true });
  });
});

describe('what a reply cost', () => {
  it('shows the time, the calls and the tokens the provider counted', () => {
    const reply: LaneMessage = {
      role: 'assistant',
      content: 'ok',
      seconds: 12.43,
      usage: USAGE,
      activity: {
        steps: [
          { kind: 'script', id: 's1', code: '' },
          { kind: 'tool', id: '1', name: 'a', activity: '', input: '{}' },
          { kind: 'tool', id: '2', name: 'b', activity: '', input: '{}' },
        ],
        now: 'writing',
      },
    };

    expect(metrics(reply).map((metric) => [metric.label, metric.value, metric.detail])).toEqual([
      ['Durée', '12,4 s', undefined],
      ['Appels au modèle', '2', undefined],
      ['Appels d’outils', '2', '1 script'],
      ['Tokens en entrée', '12 000', 'dont 8 000 en cache'],
      ['Tokens en sortie', '450', 'dont 300 de raisonnement'],
      ['Tokens au total', '12 450', undefined],
    ]);
  });

  it('says which side spent less, once both have answered the same messages', () => {
    const reply = (tokens: number, seconds: number): LaneMessage => ({
      role: 'assistant',
      content: '',
      seconds,
      usage: { ...USAGE, inputTokens: tokens, outputTokens: 0 },
    });
    const classic = totals([{ role: 'user', content: 'q' }, reply(10000, 20)]);
    const code = totals([{ role: 'user', content: 'q' }, reply(6000, 25)]);

    expect(code).toEqual({ replies: 1, seconds: 25, tokens: 6000, complete: true });
    expect(saving(code, classic, 'tokens')).toBe('−40 % de tokens');
    expect(saving(classic, code, 'tokens')).toBeNull();
    expect(saving(classic, code, 'seconds')).toBe('−20 % de temps');
    // One side still answering: nothing to compare yet
    expect(saving(code, totals([]), 'tokens')).toBeNull();
  });
});
