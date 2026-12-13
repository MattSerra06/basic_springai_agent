import {
  ChangeDetectionStrategy,
  Component,
  DestroyRef,
  ElementRef,
  afterNextRender,
  afterRenderEffect,
  computed,
  inject,
  signal,
  untracked,
  viewChildren,
} from '@angular/core';
import { RouterLink } from '@angular/router';
import { ActivityTrail } from '../chat/activity-trail';
import { ChatService, RunSettings } from '../chat/chat.service';
import { ChatStore } from '../chat/chat.store';
import { ModeToggle } from '../chat/mode-toggle';
import { ReplyPartsPipe } from '../chat/reply-parts';
import { RunSettingsBar } from '../chat/run-settings';
import { GeneratedUi } from '../openui/generated-ui';
import { ThemeToggle } from '../theme/theme-toggle';
import { CompareLane, count, metrics, saving, seconds, totals } from './compare-lane';

/** How each side is named at its head. */
const SIDES = {
  classic: {
    title: 'Classique',
    hint: 'Le modèle appelle ses outils un par un.',
  },
  code: {
    title: 'Code mode',
    hint: 'Le modèle écrit un script qui appelle les outils.',
  },
} as const;

/**
 * Every message is answered twice at once, in classic mode on the left and in code mode
 * on the right, with the same model and effort, each side in a conversation of its own.
 * Each reply shows what it did and what it cost: time, calls, and the tokens as the
 * provider counted them; the head of each side adds them up.
 */
@Component({
  changeDetection: ChangeDetectionStrategy.OnPush,
  imports: [
    ActivityTrail,
    GeneratedUi,
    ModeToggle,
    ReplyPartsPipe,
    RouterLink,
    RunSettingsBar,
    ThemeToggle,
  ],
  selector: 'app-compare',
  styleUrls: ['../chat/thread.css', '../chat/composer.css', './compare.css'],
  templateUrl: './compare.html',
})
export class ComparePage {
  protected readonly store = inject(ChatStore);
  private readonly api = inject(ChatService);
  private readonly destroyRef = inject(DestroyRef);
  private readonly scrollers = viewChildren<ElementRef<HTMLElement>>('scroller');

  protected readonly lanes = [
    new CompareLane('classic', this.api),
    new CompareLane('code', this.api),
  ];
  protected readonly sides = SIDES;
  protected readonly draft = signal('');
  protected readonly streaming = computed(() => this.lanes.some((lane) => lane.streaming()));
  protected readonly blank = computed(() => this.lanes.every((lane) => !lane.messages().length));
  protected readonly metrics = metrics;
  protected readonly seconds = seconds;
  protected readonly count = count;

  /** What each side spent so far, and what it saved on the other one. */
  protected readonly heads = computed(() => {
    const [classic, code] = this.lanes.map((lane) => totals(lane.messages()));
    return [
      {
        totals: classic,
        tokens: saving(classic, code, 'tokens'),
        time: saving(classic, code, 'seconds'),
      },
      {
        totals: code,
        tokens: saving(code, classic, 'tokens'),
        time: saving(code, classic, 'seconds'),
      },
    ];
  });

  /** A side follows the end of its replies as they grow, until the reader scrolls it back up. */
  private readonly following = [true, true];

  constructor() {
    if (!this.store.options()) {
      void this.store.loadOptions();
    }
    this.destroyRef.onDestroy(() => this.lanes.forEach((lane) => lane.dispose()));

    afterRenderEffect(() => {
      this.lanes.forEach((lane) => lane.messages());
      untracked(() => this.follow());
    });
    // A reply's interface is drawn after its text: the sides grow without a render here.
    afterNextRender(() => {
      if (typeof ResizeObserver !== 'function') {
        return;
      }
      const observer = new ResizeObserver(() => this.follow());
      this.scrollers().forEach((scroller) =>
        observer.observe(scroller.nativeElement.firstElementChild ?? scroller.nativeElement),
      );
      this.destroyRef.onDestroy(() => observer.disconnect());
    });
  }

  protected send(): void {
    const text = this.draft().trim();
    if (!text || this.streaming()) {
      return;
    }
    this.draft.set('');
    this.sendText(text);
  }

  /** Sends a message to both sides: the one typed, or one a click in a reply's interface asks for. */
  protected sendText(text: string): void {
    if (this.streaming()) {
      return;
    }
    this.following.fill(true);
    const settings = this.settings();
    for (const lane of this.lanes) {
      void lane.send(text, settings);
    }
  }

  protected stop(): void {
    for (const lane of this.lanes) {
      void lane.stop();
    }
  }

  protected onKeydown(event: KeyboardEvent): void {
    if (event.key === 'Enter' && !event.shiftKey && !event.isComposing) {
      event.preventDefault();
      this.send();
    }
  }

  protected onScroll(index: number, event: Event): void {
    const el = event.target as HTMLElement;
    this.following[index] = el.scrollHeight - el.scrollTop - el.clientHeight < FAR_FROM_END;
  }

  private follow(): void {
    this.scrollers().forEach((scroller, index) => {
      if (this.following[index]) {
        const el = scroller.nativeElement;
        el.scrollTop = el.scrollHeight;
      }
    });
  }

  /** The same model and effort for both sides; null while the options are not known. */
  private settings(): RunSettings | null {
    const model = this.store.model();
    const reasoningEffort = this.store.reasoningEffort();
    return this.store.options() && model && reasoningEffort ? { model, reasoningEffort } : null;
  }
}

/** How far from its end, in pixels, a side is said to be scrolled back. */
const FAR_FROM_END = 48;
