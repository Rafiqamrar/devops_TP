import { Component, computed, inject, input, signal, viewChild } from '@angular/core';
import { FormsModule } from '@angular/forms';
import { ApiService } from '../../core/api.service';
import { FindRequest, FindResponse, IndexInfo, Partitioning, QueryStats } from '../../core/models';
import { ToastService } from '../../core/toast.service';
import { JsonEditor } from '../../shared/json-editor';
import { BytesPipe, MicrosPipe, NumPipe, PrettyJsonPipe } from '../../shared/pipes';
import { StatsPanel } from '../../shared/stats-panel';

type Mode = 'auto' | 'collscan' | 'hint';

/**
 * Le bac à sable des requêtes : un filtre façon MongoDB, le plan choisi (explain), et la comparaison
 * avec / sans index — la démonstration de l'étape 2 (et du partition pruning de l'étape 3) en un clic.
 */
@Component({
  selector: 'app-query-tab',
  imports: [FormsModule, JsonEditor, StatsPanel, PrettyJsonPipe, BytesPipe, NumPipe, MicrosPipe],
  template: `
    <div class="stack">
      <section class="card">
        <div class="card-head"><h2>Filtre</h2></div>
        <div class="chips examples">
          @for (ex of examples(); track ex) {
            <button type="button" class="chip" (click)="filterText.set(ex)">{{ ex }}</button>
          }
        </div>
        <app-json-editor #filter [(value)]="filterText" [rows]="5" label="filtre" placeholder="{}" />
        <div class="row" style="margin-top: 8px">
          <label>Mode
            <select [(ngModel)]="mode">
              <option value="auto">planificateur (auto)</option>
              <option value="collscan">sans index (COLLSCAN forcé)</option>
              <option value="hint">forcer un index</option>
            </select>
          </label>
          @if (mode === 'hint') {
            <label>Index
              <select [(ngModel)]="hint">
                @for (i of indexes(); track i.field) {
                  <option [value]="i.field">{{ i.field }}</option>
                }
              </select>
            </label>
          }
          <label>Limite
            <input type="number" [(ngModel)]="limit" min="0" style="width: 90px" />
          </label>
          <span class="spacer"></span>
          <button class="btn" (click)="explain()" [disabled]="busy() || !!filter.error()">Explain</button>
          <button class="btn" (click)="compare()" [disabled]="busy() || !!filter.error()">Comparer avec / sans index</button>
          <button class="btn btn-primary" (click)="run()" [disabled]="busy() || !!filter.error()">Exécuter</button>
        </div>
        <p class="muted" style="margin-top: 8px"><small>
          Opérateurs : égalité, <code>$gt $gte $lt $lte $ne $in</code>, notation pointée (<code>owner.name</code>).
          @if (partitioning(); as p) {
            Collection partitionnée sur <code>{{ p.key }}</code> : un filtre sur cette clé ne lit que les partitions concernées.
          }
        </small></p>
      </section>

      @if (comparison(); as c) {
        <section class="card">
          <div class="card-head"><h2>Avec / sans index</h2></div>
          <div class="grid">
            <app-stats [stats]="c.planned" label="planificateur" />
            <app-stats [stats]="c.scan" label="sans index" />
          </div>
          <div class="gains">
            <div><span class="muted">Octets lus</span><strong>{{ ratio(c.scan.bytesRead, c.planned.bytesRead) }}</strong>
              <small class="muted">{{ c.planned.bytesRead | bytes }} au lieu de {{ c.scan.bytesRead | bytes }}</small></div>
            <div><span class="muted">Documents examinés</span><strong>{{ ratio(c.scan.docsExamined, c.planned.docsExamined) }}</strong>
              <small class="muted">{{ c.planned.docsExamined | num }} au lieu de {{ c.scan.docsExamined | num }}</small></div>
            <div><span class="muted">Temps</span><strong>{{ ratio(c.scan.micros, c.planned.micros) }}</strong>
              <small class="muted">{{ c.planned.micros | micros }} au lieu de {{ c.scan.micros | micros }}</small></div>
          </div>
        </section>
      }

      @if (stats(); as s) {
        <section class="card">
          <div class="card-head"><h2>Plan d'exécution</h2></div>
          <app-stats [stats]="s" />
        </section>
      }

      @if (result(); as r) {
        <section class="card">
          <div class="card-head">
            <h2>Résultats</h2>
            <span class="muted">{{ r.docs.length }}{{ r.hasMore ? '+' : '' }} document(s)</span>
          </div>
          <div class="stack">
            @for (doc of r.docs; track doc._id) {
              <pre class="json">{{ doc | pretty }}</pre>
            } @empty {
              <p class="empty">Aucun document ne correspond.</p>
            }
          </div>
        </section>
      }
    </div>
  `,
  styles: `
    .examples { margin-bottom: 8px; }
    .examples .chip { border: none; cursor: pointer; }
    .gains { display: grid; grid-template-columns: repeat(auto-fit, minmax(180px, 1fr)); gap: 12px; margin-top: 12px; }
    .gains div { display: flex; flex-direction: column; }
    .gains strong { font-size: 22px; color: var(--good); }
  `,
})
export class QueryTab {
  private readonly api = inject(ApiService);
  private readonly toast = inject(ToastService);

  readonly collection = input.required<string>();
  readonly indexes = input<IndexInfo[]>([]);
  readonly partitioning = input<Partitioning | null>(null);

  protected readonly filterText = signal('{}');
  protected mode: Mode = 'auto';
  protected hint = '_id';
  protected limit = 20;

  protected readonly busy = signal(false);
  protected readonly result = signal<FindResponse | null>(null);
  protected readonly stats = signal<QueryStats | null>(null);
  protected readonly comparison = signal<{ planned: QueryStats; scan: QueryStats } | null>(null);

  private readonly filter = viewChild.required<JsonEditor>('filter');

  /** Des exemples cliquables : les champs indexés de la collection, puis des filtres classiques. */
  protected readonly examples = computed(() => {
    const fromIndexes = this.indexes()
      .filter((i) => i.field !== '_id')
      .map((i) => `{ "${i.field}": ${i.multikey ? '"Java"' : '41'} }`);
    const key = this.partitioning()?.key;
    const fromKey = key ? [`{ "${key}": 41 }`] : [];
    return [...new Set(['{}', ...fromKey, ...fromIndexes, '{ "Score": { "$gt": 100 } }', '{ "OwnerUserId": 41 }'])].slice(0, 7);
  });

  protected async run(): Promise<void> {
    await this.exec(async (req) => {
      const r = await this.api.find(this.collection(), req);
      this.result.set(r);
      this.stats.set(r.stats);
    });
  }

  protected async explain(): Promise<void> {
    await this.exec(async (req) => {
      this.stats.set((await this.api.explain(this.collection(), req)).stats);
      this.result.set(null);
    });
  }

  /** La même requête deux fois : plan choisi par le moteur, puis COLLSCAN forcé. */
  protected async compare(): Promise<void> {
    await this.exec(async (req) => {
      const planned = (await this.api.explain(this.collection(), { ...req, collscan: false, hint: this.mode === 'hint' ? this.hint : null })).stats;
      const scan = (await this.api.explain(this.collection(), { ...req, collscan: true, hint: null })).stats;
      this.comparison.set({ planned, scan });
    });
  }

  /** « ÷ 1 000 » : combien de fois moins avec le plan choisi qu'avec le parcours complet. */
  protected ratio(without: number, withIndex: number): string {
    if (withIndex <= 0) {
      return without > 0 ? '∞' : '=';
    }
    const r = without / withIndex;
    if (r >= 1.05) {
      return `÷ ${r >= 100 ? Math.round(r).toLocaleString('fr-FR') : r.toLocaleString('fr-FR', { maximumFractionDigits: 1 })}`;
    }
    if (r <= 0.95) {
      return `× ${(1 / r).toLocaleString('fr-FR', { maximumFractionDigits: 1 })}`;
    }
    return '≈';
  }

  private async exec(action: (req: FindRequest) => Promise<void>): Promise<void> {
    const editor = this.filter();
    if (editor.error()) {
      return;
    }
    const req: FindRequest = {
      filter: editor.parsed(),
      limit: this.limit,
      collscan: this.mode === 'collscan',
      hint: this.mode === 'hint' ? this.hint : null,
    };
    this.busy.set(true);
    try {
      await action(req);
    } catch (e) {
      this.toast.error(e);
    } finally {
      this.busy.set(false);
    }
  }
}
