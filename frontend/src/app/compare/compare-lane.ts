import { signal } from '@angular/core';
import {
  scriptFinished,
  scriptStarted,
  thought,
  toolFinished,
  toolStarted,
  writing,
} from '../chat/activity';
import { ChatService, Message, RunSettings, ToolMode, Usage } from '../chat/chat.service';

/** A message of one side of a comparison; a reply also says what it cost. */
export interface LaneMessage extends Message {
  /** How long the reply took, in seconds, from the message sent to its last event. */
  seconds?: number;
  /** The tokens of the reply, as the provider counted them. */
  usage?: Usage;
}

/**
 * One side of a comparison: a conversation of its own, whose every message is answered
 * in one tool mode. The two sides of a comparison are two conversations on the backend,
 * so their runs go on side by side, each in its own session.
 */
export class CompareLane {
  /** The conversation of this side; null until its first message is sent. */
  readonly sessionId = signal<string | null>(null);
  readonly messages = signal<LaneMessage[]>([]);
  /** A reply is being generated. */
  readonly streaming = signal(false);

  private unwatch?: () => void;
  /** The request that starts a run is in flight: there is no run to stop yet. */
  private starting = false;
  private stopWhenStarted = false;
  /** When the message being answered was sent, from performance.now(). */
  private sentAt = 0;

  constructor(
    readonly mode: ToolMode,
    private readonly api: ChatService,
  ) {}

  /** Sends a message to this side and follows its reply. Ignored while one is being written. */
  async send(message: string, settings: RunSettings | null): Promise<void> {
    if (this.streaming()) {
      return;
    }
    this.messages.update((all) => [
      ...all,
      { role: 'user', content: message },
      { role: 'assistant', content: '' },
    ]);
    this.streaming.set(true);
    this.starting = true;
    this.stopWhenStarted = false;
    this.sentAt = performance.now();
    try {
      const started = await this.api.start(message, this.sessionId(), settings, this.mode);
      this.sessionId.set(started.session.id);
      if (this.stopWhenStarted) {
        void this.api.interrupt(started.session.id).catch(() => undefined);
      }
      this.follow(started.runId);
    } catch (error) {
      this.finish((reply) => ({ ...reply, content: reason(error), error: true }));
    } finally {
      this.starting = false;
    }
  }

  /** Stops the reply in progress; the backend ends the run and says so on its stream. */
  async stop(): Promise<void> {
    if (!this.streaming()) {
      return;
    }
    if (this.starting) {
      this.stopWhenStarted = true;
      return;
    }
    const sessionId = this.sessionId();
    if (sessionId === null) {
      return;
    }
    try {
      await this.api.interrupt(sessionId);
    } catch {
      // The backend cannot be reached: at least stop waiting for it.
      this.finish((reply) => ({ ...reply, interrupted: true }));
    }
  }

  /** Stops following the run; the run itself goes on in the background. */
  dispose(): void {
    this.unwatch?.();
    this.unwatch = undefined;
  }

  private follow(runId: string): void {
    this.unwatch = this.api.watch(runId, {
      text: (text) =>
        this.update((reply) => ({
          ...reply,
          content: reply.content + text,
          activity: writing(reply.activity),
        })),
      thinking: (text) =>
        this.update((reply) => ({ ...reply, activity: thought(reply.activity, text) })),
      tool: (call) =>
        this.update((reply) => ({ ...reply, activity: toolStarted(reply.activity, call) })),
      toolResult: (id, output, failed) =>
        this.update((reply) => ({
          ...reply,
          activity: toolFinished(reply.activity, id, output, failed),
        })),
      script: (script) =>
        this.update((reply) => ({ ...reply, activity: scriptStarted(reply.activity, script) })),
      scriptResult: (id, output, logs, failed) =>
        this.update((reply) => ({
          ...reply,
          activity: scriptFinished(reply.activity, id, output, logs, failed),
        })),
      usage: (usage) => this.update((reply) => ({ ...reply, usage })),
      done: (interrupted) =>
        this.finish((reply) => (interrupted ? { ...reply, interrupted: true } : reply)),
      failed: (message) => this.finish((reply) => ({ ...reply, content: message, error: true })),
      lost: () =>
        this.finish((reply) => ({
          ...reply,
          content: 'Le flux de la réponse a été perdu. Elle est dans la conversation, à rouvrir.',
          error: true,
        })),
    });
  }

  /** The reply is over: it is timed, and the run no longer followed. */
  private finish(change: (reply: LaneMessage) => LaneMessage): void {
    const seconds = (performance.now() - this.sentAt) / 1000;
    this.update((reply) => ({ ...change(reply), seconds }));
    this.dispose();
    this.streaming.set(false);
  }

  private update(change: (reply: LaneMessage) => LaneMessage): void {
    this.messages.update((all) =>
      all.length ? [...all.slice(0, -1), change(all[all.length - 1])] : all,
    );
  }
}

/** One figure of what a reply cost. */
export interface Metric {
  label: string;
  value: string;
  /** What part of the value is what, e.g. "dont 800 en cache". */
  detail?: string;
}

/** What a reply cost: time, calls, and tokens as the provider counted them. */
export function metrics(message: LaneMessage): Metric[] {
  const steps = message.activity?.steps ?? [];
  const tools = steps.filter((step) => step.kind === 'tool').length;
  const scripts = steps.filter((step) => step.kind === 'script').length;
  const usage = message.usage;
  const all: Metric[] = [];
  if (message.seconds !== undefined) {
    all.push({ label: 'Durée', value: seconds(message.seconds) });
  }
  if (usage) {
    all.push({ label: 'Appels au modèle', value: count(usage.modelCalls) });
  }
  all.push({
    label: 'Appels d’outils',
    value: count(tools),
    detail: scripts ? `${scripts === 1 ? '1 script' : `${count(scripts)} scripts`}` : undefined,
  });
  if (usage) {
    all.push(
      {
        label: 'Tokens en entrée',
        value: count(usage.inputTokens),
        detail: usage.cachedTokens ? `dont ${count(usage.cachedTokens)} en cache` : undefined,
      },
      {
        label: 'Tokens en sortie',
        value: count(usage.outputTokens),
        detail: usage.reasoningTokens
          ? `dont ${count(usage.reasoningTokens)} de raisonnement`
          : undefined,
      },
      { label: 'Tokens au total', value: count(usage.inputTokens + usage.outputTokens) },
    );
  }
  return all;
}

/** What all the replies of one side cost together. */
export interface Totals {
  replies: number;
  seconds: number;
  tokens: number;
  /** Every reply counted its tokens: the total is exact. */
  complete: boolean;
}

export function totals(messages: LaneMessage[]): Totals {
  const replies = messages.filter(
    (message) => message.role === 'assistant' && message.seconds !== undefined,
  );
  return {
    replies: replies.length,
    seconds: replies.reduce((sum, reply) => sum + (reply.seconds ?? 0), 0),
    tokens: replies.reduce(
      (sum, reply) => sum + (reply.usage ? reply.usage.inputTokens + reply.usage.outputTokens : 0),
      0,
    ),
    complete: replies.every((reply) => reply.usage),
  };
}

/**
 * How much less this side spent than the other, e.g. "−38 % de tokens"; null when it
 * did not spend less, or the two cannot be compared yet.
 */
export function saving(mine: Totals, theirs: Totals, what: 'tokens' | 'seconds'): string | null {
  if (!mine.replies || mine.replies !== theirs.replies || !mine.complete || !theirs.complete) {
    return null;
  }
  const a = mine[what];
  const b = theirs[what];
  if (!b || a >= b) {
    return null;
  }
  const percent = Math.round(((b - a) / b) * 100);
  return percent ? `−${percent} % ${what === 'tokens' ? 'de tokens' : 'de temps'}` : null;
}

export function seconds(value: number): string {
  return `${value.toLocaleString('fr-FR', { maximumFractionDigits: 1, minimumFractionDigits: 1 })} s`;
}

export function count(value: number): string {
  return value.toLocaleString('fr-FR');
}

function reason(error: unknown): string {
  return error instanceof Error ? error.message : String(error);
}
