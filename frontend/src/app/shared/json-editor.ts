import { Component, computed, input, model } from '@angular/core';

/** Une zone de saisie JSON : signale une erreur de syntaxe et sait reformater le texte. */
@Component({
  selector: 'app-json-editor',
  template: `
    <div class="json-editor" [class.invalid]="error()">
      <textarea
        [rows]="rows()"
        [value]="value()"
        (input)="value.set($any($event.target).value)"
        spellcheck="false"
        [attr.aria-label]="label()"
        [placeholder]="placeholder()"
      ></textarea>
      <div class="json-editor-bar">
        @if (error(); as e) {
          <span class="json-error">JSON invalide : {{ e }}</span>
        } @else {
          <span class="muted">JSON valide</span>
        }
        <button type="button" class="btn btn-ghost btn-sm" (click)="format()" [disabled]="!!error()">Formater</button>
      </div>
    </div>
  `,
  styles: `
    .json-editor textarea { width: 100%; font-family: var(--mono); font-size: 13px; resize: vertical; }
    .json-editor.invalid textarea { border-color: var(--danger); }
    .json-editor-bar { display: flex; justify-content: space-between; align-items: center; margin-top: 4px; font-size: 12px; }
    .json-error { color: var(--danger); }
  `,
})
export class JsonEditor {
  readonly value = model<string>('{}');
  readonly rows = input<number>(8);
  readonly label = input<string>('JSON');
  readonly placeholder = input<string>('');

  /** Le message d'erreur de JSON.parse, ou null si le texte est valide. */
  readonly error = computed(() => {
    const text = this.value().trim();
    if (!text) {
      return null;
    }
    try {
      JSON.parse(text);
      return null;
    } catch (e) {
      return e instanceof Error ? e.message : String(e);
    }
  });

  /** La valeur parsée (à appeler seulement si `error()` est null). */
  parsed(): unknown {
    const text = this.value().trim();
    return text ? JSON.parse(text) : {};
  }

  format(): void {
    if (!this.error()) {
      this.value.set(JSON.stringify(this.parsed(), null, 2));
    }
  }
}
