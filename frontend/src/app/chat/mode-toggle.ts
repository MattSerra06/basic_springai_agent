import { ChangeDetectionStrategy, Component, computed, inject } from '@angular/core';
import { ToolMode } from './chat.service';
import { ChatStore } from './chat.store';

const OPTIONS: { value: ToolMode; label: string; hint: string }[] = [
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
];

/**
 * Two radios in a row, as small as the theme's: how the model calls its tools on the
 * next message. Classic, the trail shows each tool call; code mode, the programs the
 * model writes and the requests they make.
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
            [checked]="store.mode() === option.value"
            (change)="store.chooseMode(option.value)"
          />
          <span class="kicker">{{ option.label }}</span>
        </label>
      }
    </fieldset>
  `,
})
export class ModeToggle {
  protected readonly store = inject(ChatStore);
  protected readonly options = OPTIONS;
  /** The position of the chosen option: the underline slides to it. */
  protected readonly index = computed(() =>
    OPTIONS.findIndex((option) => option.value === this.store.mode()),
  );
}
