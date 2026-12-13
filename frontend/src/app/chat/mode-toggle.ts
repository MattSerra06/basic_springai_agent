import { ChangeDetectionStrategy, Component, computed, inject, input } from '@angular/core';
import { Router } from '@angular/router';
import { ToolMode } from './chat.service';
import { ChatStore } from './chat.store';

const OPTIONS: { value: ToolMode | 'compare'; label: string; hint: string }[] = [
  {
    value: 'classic',
    label: 'Classique',
    hint: 'Le modèle appelle ses outils un par un : le détail montre chaque appel.',
  },
  {
    value: 'code',
    label: 'Code',
    hint: 'Le modèle écrit un script qui appelle les outils : le détail montre le script et ses requêtes.',
  },
  {
    value: 'compare',
    label: 'Comparer',
    hint: 'Chaque message part dans les deux modes en même temps, côte à côte, avec le temps et les tokens de chacun.',
  },
];

/**
 * Three radios in a row, as small as the theme's: how the model calls its tools on the
 * next message. Classic, the trail shows each tool call; code mode, the programs the
 * model writes and the requests they make. Compare opens the page where every message
 * is answered in both modes at once.
 */
@Component({
  changeDetection: ChangeDetectionStrategy.OnPush,
  selector: 'app-mode-toggle',
  styleUrl: '../theme/theme-toggle.css',
  template: `
    <fieldset [style.--index]="index()" [style.--count]="options.length">
      <legend class="visually-hidden">Appel des outils</legend>
      @for (option of options; track option.value) {
        <label [title]="option.hint">
          <input
            class="visually-hidden"
            type="radio"
            name="tool-mode"
            [value]="option.value"
            [checked]="chosen() === option.value"
            (change)="choose(option.value)"
          />
          <span class="kicker">{{ option.label }}</span>
        </label>
      }
    </fieldset>
  `,
})
export class ModeToggle {
  private readonly store = inject(ChatStore);
  private readonly router = inject(Router);
  /** The toggle is on the comparison page. */
  readonly comparing = input(false);

  protected readonly options = OPTIONS;
  protected readonly chosen = computed(() => (this.comparing() ? 'compare' : this.store.mode()));
  /** The position of the chosen option: the underline slides to it. */
  protected readonly index = computed(() =>
    OPTIONS.findIndex((option) => option.value === this.chosen()),
  );

  protected choose(value: ToolMode | 'compare'): void {
    if (value === 'compare') {
      void this.router.navigate(['/comparer']);
      return;
    }
    this.store.chooseMode(value);
    if (this.comparing()) {
      void this.router.navigate(['/']);
    }
  }
}
