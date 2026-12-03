import { Component, effect, inject, input, output, signal, untracked, viewChild } from '@angular/core';
import { FormsModule } from '@angular/forms';
import { ApiService } from '../../core/api.service';
import { Doc, DocumentResponse, FindResponse } from '../../core/models';
import { ToastService } from '../../core/toast.service';
import { JsonEditor } from '../../shared/json-editor';
import { PrettyJsonPipe } from '../../shared/pipes';
import { StatsPanel } from '../../shared/stats-panel';

/** Parcourir, lire par _id, insérer, modifier et supprimer des documents. */
@Component({
  selector: 'app-documents-tab',
  imports: [FormsModule, JsonEditor, StatsPanel, PrettyJsonPipe],
  template: `
    <div class="stack">
      <section class="card">
        <div class="card-head">
          <h2>Lire par _id</h2>
        </div>
        <form class="row" (ngSubmit)="lookup()">
          <input type="text" name="id" [(ngModel)]="lookupId" placeholder="42" />
          <button class="btn" type="submit" [disabled]="!lookupId.trim()">Lire</button>
        </form>
        @if (found(); as f) {
          <div class="stack" style="margin-top: 12px">
            <app-stats [stats]="f.stats" label="lecture par _id" />
            @if (f.doc) {
              <pre class="json">{{ f.doc | pretty }}</pre>
            } @else {
              <p class="muted">Aucun document avec cet _id.</p>
            }
          </div>
        }
      </section>

      <section class="card">
        <div class="card-head">
          <h2>Nouveau document</h2>
          <div class="actions">
            <button class="btn btn-sm" (click)="creating.set(!creating())">{{ creating() ? 'Fermer' : 'Ouvrir' }}</button>
          </div>
        </div>
        @if (creating()) {
          <div class="stack">
            <p class="muted"><small>Un objet, ou un tableau d'objets pour une insertion en lot. Sans _id, un UUID est généré.</small></p>
            <app-json-editor #newDoc [(value)]="newText" [rows]="7" label="nouveau document" />
            <div class="row">
              <button class="btn btn-primary" (click)="insert()" [disabled]="!!newDoc.error()">Insérer</button>
            </div>
          </div>
        }
      </section>

      <section class="card">
        <div class="card-head">
          <h2>Documents</h2>
          <div class="actions">
            <label class="inline">par page
              <select [ngModel]="limit()" (ngModelChange)="setLimit($event)">
                <option [ngValue]="10">10</option>
                <option [ngValue]="20">20</option>
                <option [ngValue]="50">50</option>
              </select>
            </label>
            <button class="btn btn-sm" (click)="page(-1)" [disabled]="skip() === 0">← Précédents</button>
            <button class="btn btn-sm" (click)="page(1)" [disabled]="!result()?.hasMore">Suivants →</button>
          </div>
        </div>
        @if (result(); as r) {
          <p class="muted"><small>
            {{ r.docs.length ? (skip() + 1) + '–' + (skip() + r.docs.length) : '0' }} ·
            {{ r.stats.plan }} · {{ r.stats.docsExamined }} lignes examinées pour cette page
          </small></p>
          <div class="stack">
            @for (doc of r.docs; track doc._id) {
              <article class="doc">
                <div class="doc-head">
                  <code class="doc-id">{{ doc._id }}</code>
                  <span class="badge">_v {{ doc._v }}</span>
                  <span class="spacer"></span>
                  @if (editing() !== doc._id) {
                    <button class="btn btn-sm" (click)="edit(doc)">Modifier</button>
                    <button class="btn btn-sm btn-danger" (click)="remove(doc._id)">Supprimer</button>
                  }
                </div>
                @if (editing() === doc._id) {
                  <app-json-editor #editor [(value)]="editText" [rows]="10" label="document" />
                  <div class="row">
                    <button class="btn btn-primary btn-sm" (click)="save(doc._id)" [disabled]="!!editor.error()">Enregistrer (replace)</button>
                    <button class="btn btn-sm" (click)="editing.set(null)">Annuler</button>
                  </div>
                } @else {
                  <pre class="json">{{ doc | pretty }}</pre>
                }
              </article>
            } @empty {
              <p class="empty">Aucun document. Insérez-en un, ou importez un fichier dans l'onglet Maintenance.</p>
            }
          </div>
        } @else {
          <p class="muted">Chargement…</p>
        }
      </section>
    </div>
  `,
  styles: `
    .doc { border: 1px solid var(--border); border-radius: var(--radius); padding: 10px 12px; }
    .doc-head { display: flex; align-items: center; gap: 8px; margin-bottom: 8px; }
    .doc-id { font-weight: 600; }
  `,
})
export class DocumentsTab {
  private readonly api = inject(ApiService);
  private readonly toast = inject(ToastService);

  readonly collection = input.required<string>();
  readonly changed = output<void>();

  protected readonly result = signal<FindResponse | null>(null);
  protected readonly skip = signal(0);
  protected readonly limit = signal(20);
  protected readonly found = signal<DocumentResponse | null>(null);
  protected readonly creating = signal(false);
  protected readonly editing = signal<string | null>(null);
  protected readonly newText = signal('{\n  "Title": "Hello",\n  "Score": 3\n}');
  protected readonly editText = signal('');
  protected lookupId = '';

  private readonly newDoc = viewChild<JsonEditor>('newDoc');
  private readonly editor = viewChild<JsonEditor>('editor');

  constructor() {
    effect(() => {
      this.collection(); // seule dépendance : changer de collection recharge depuis la première page
      untracked(() => {
        this.skip.set(0);
        this.load();
      });
    });
  }

  protected async load(): Promise<void> {
    try {
      this.result.set(await this.api.listDocs(this.collection(), this.limit(), this.skip()));
    } catch (e) {
      this.toast.error(e);
    }
  }

  protected page(direction: number): void {
    this.skip.set(Math.max(0, this.skip() + direction * this.limit()));
    this.load();
  }

  protected setLimit(limit: number): void {
    this.limit.set(limit);
    this.skip.set(0);
    this.load();
  }

  protected async lookup(): Promise<void> {
    try {
      this.found.set(await this.api.getDoc(this.collection(), this.lookupId.trim()));
    } catch (e) {
      this.toast.error(e);
    }
  }

  protected async insert(): Promise<void> {
    const editor = this.newDoc();
    if (!editor || editor.error()) {
      return;
    }
    try {
      const r = await this.api.insert(this.collection(), editor.parsed());
      this.toast.success(r.count != null ? `${r.count} documents insérés` : `Document ${r._id} inséré`);
      this.creating.set(false);
      await this.load();
      this.changed.emit();
    } catch (e) {
      this.toast.error(e);
    }
  }

  protected edit(doc: Doc): void {
    const copy: Record<string, unknown> = { ...doc };
    delete copy['_v']; // calculé par le moteur
    this.editText.set(JSON.stringify(copy, null, 2));
    this.editing.set(doc._id);
  }

  protected async save(id: string): Promise<void> {
    const editor = this.editor();
    if (!editor || editor.error()) {
      return;
    }
    try {
      await this.api.replace(this.collection(), id, editor.parsed());
      this.toast.success(`Document ${id} remplacé`);
      this.editing.set(null);
      await this.load();
      this.changed.emit();
    } catch (e) {
      this.toast.error(e);
    }
  }

  protected async remove(id: string): Promise<void> {
    if (!confirm(`Supprimer le document ${id} ?`)) {
      return;
    }
    try {
      await this.api.remove(this.collection(), id);
      this.toast.success(`Document ${id} supprimé (tombstone)`);
      await this.load();
      this.changed.emit();
    } catch (e) {
      this.toast.error(e);
    }
  }
}
