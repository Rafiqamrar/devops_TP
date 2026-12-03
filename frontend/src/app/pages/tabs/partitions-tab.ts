import { Component, computed, input } from '@angular/core';
import { CollectionDetails } from '../../core/models';
import { BytesPipe, NumPipe } from '../../shared/pipes';

/** La répartition des documents entre les partitions, et ce que la stratégie permet d'écarter. */
@Component({
  selector: 'app-partitions-tab',
  imports: [BytesPipe, NumPipe],
  template: `
    @let d = details();
    <div class="stack">
      <section class="card">
        <div class="card-head">
          <h2>Répartition</h2>
          @if (spread() !== null) {
            <span class="badge" [class.badge-good]="spread()! < 20" [class.badge-warn]="spread()! >= 20">
              écart {{ spread() }} %
            </span>
          }
        </div>
        <p class="muted"><small>{{ d.strategy }} · clé <code>{{ d.partitioning?.key }}</code></small></p>
        <div class="bars">
          @for (p of d.partitions; track p.partition) {
            <div class="bar-row">
              <code class="bar-name">{{ p.partition }}</code>
              <div class="bar-track"><div class="bar-fill" [style.width.%]="max() ? (p.liveDocs / max()) * 100 : 0"
                [class.null]="p.partition === 'p_null'"></div></div>
              <span class="bar-value">{{ p.liveDocs | num }} docs · {{ p.fileSizeBytes | bytes }}</span>
            </div>
          } @empty {
            <p class="empty">Aucune partition encore : elles sont créées au premier document.</p>
          }
        </div>
        <p class="muted" style="margin-top: 8px"><small>
          Écart = (plus grosse − plus petite) / plus grosse, hors <code>p_null</code> (documents sans la clé).
        </small></p>
      </section>

      <section class="card">
        <h2>Quelles partitions sont lues ?</h2>
        <div class="table-wrap">
          <table>
            <thead><tr><th>Filtre</th><th>Partitions lues</th></tr></thead>
            <tbody>
              <tr><td>égalité ou <code>$in</code> sur <code>{{ d.partitioning?.key }}</code></td><td>celles des valeurs (partition pruning)</td></tr>
              <tr><td>plage sur la clé (<code>$gt</code>, <code>$lt</code>…)</td>
                <td>{{ d.partitioning?.strategy === 'range' ? 'les partitions de la plage' : 'toutes (le hachage ne garde pas l\\'ordre)' }}</td></tr>
              <tr><td>sans condition sur la clé</td><td>toutes, en parallèle (scatter-gather)</td></tr>
              <tr><td>égalité sur <code>_id</code></td><td>une seule, par l'index global <code>_id_global</code></td></tr>
            </tbody>
          </table>
        </div>
        <p class="muted" style="margin-top: 8px"><small>
          Essayez dans l'onglet « Requête &amp; explain » : la ligne <strong>partitions</strong> du plan montre lesquelles ont été lues.
        </small></p>
      </section>
    </div>
  `,
  styles: `
    .bars { display: flex; flex-direction: column; gap: 8px; }
    .bar-row { display: grid; grid-template-columns: 90px 1fr minmax(150px, auto); gap: 10px; align-items: center; }
    .bar-value { font-size: 13px; color: var(--text-2); font-variant-numeric: tabular-nums; text-align: right; }
    .bar-fill.null { background: var(--text-2); }
    @media (max-width: 600px) { .bar-row { grid-template-columns: 70px 1fr; } .bar-value { grid-column: 2; text-align: left; } }
  `,
})
export class PartitionsTab {
  readonly details = input.required<CollectionDetails>();

  private readonly keyed = computed(() => this.details().partitions.filter((p) => p.partition !== 'p_null'));

  protected readonly max = computed(() => Math.max(0, ...this.details().partitions.map((p) => p.liveDocs)));

  protected readonly spread = computed(() => {
    const docs = this.keyed().map((p) => p.liveDocs);
    if (docs.length < 2) {
      return null;
    }
    const hi = Math.max(...docs);
    const lo = Math.min(...docs);
    return hi === 0 ? 0 : Math.round(((hi - lo) / hi) * 1000) / 10;
  });
}
