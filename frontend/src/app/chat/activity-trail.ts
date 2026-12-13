import { NgTemplateOutlet } from '@angular/common';
import { ChangeDetectionStrategy, Component, computed, input } from '@angular/core';
import { highlighted, loadHighlighter } from '../openui/highlight';
import { Activity, ToolUse, activityLine, readable, thoughtBlocks, toolLabel } from './activity';

/** A tool call as the trail shows it. */
interface ToolEntry {
  kind: 'tool';
  label: string;
  what: string;
  input: string;
  output: string | null;
  failed: boolean;
}

/**
 * The line of a reply that says what the agent is doing, in place of a loader, then the
 * tools it ran. When the run told something, the line unfolds, with hardly a sign that it
 * does, into what happened in order: what the model thought, each tool it called, what it
 * gave it and what came back. In code mode, each program the model wrote, with the
 * requests it made under it, what it wrote to the console and what it returned.
 */
@Component({
  changeDetection: ChangeDetectionStrategy.OnPush,
  imports: [NgTemplateOutlet],
  selector: 'app-activity',
  styleUrl: './activity-trail.css',
  templateUrl: './activity-trail.html',
})
export class ActivityTrail {
  readonly activity = input<Activity>();
  /** The reply is being generated. */
  readonly live = input(false);
  /** The reply has some text already. */
  readonly started = input(false);

  constructor() {
    void loadHighlighter();
  }

  protected readonly line = computed(() =>
    activityLine(this.activity(), this.live(), this.started()),
  );

  protected readonly entries = computed(() => {
    const steps = this.activity()?.steps ?? [];
    return (
      steps
        // A call made by a program is shown under that program
        .filter((step) => !(step.kind === 'tool' && step.script))
        .map((step) => {
          switch (step.kind) {
            case 'thought':
              return { kind: 'thought' as const, blocks: thoughtBlocks(step.text) };
            case 'tool':
              return toolEntry(step);
            case 'script':
              return {
                kind: 'script' as const,
                code: step.code,
                html: highlighted(step.code, 'javascript'),
                calls: steps
                  .filter(
                    (call): call is ToolUse => call.kind === 'tool' && call.script === step.id,
                  )
                  .map(toolEntry),
                logs: step.logs ?? [],
                output: step.output === undefined ? null : readable(step.output),
                failed: step.failed === true,
              };
          }
        })
    );
  });
}

function toolEntry(step: ToolUse): ToolEntry {
  return {
    kind: 'tool',
    label: toolLabel(step.name),
    what: step.activity,
    input: readable(step.input),
    output: step.output === undefined ? null : readable(step.output),
    failed: step.failed === true,
  };
}
