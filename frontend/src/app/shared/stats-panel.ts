import { Component, computed, input } from '@angular/core';
import { QueryStats } from '../core/models';
import { BytesPipe, MicrosPipe, NumPipe } from './pipes';

/**
 * Ce qu'une lecture a coûté (QueryStats) : l'équivalent de explain("executionStats") de MongoDB.
 * Plan, index, partitions lues, documents et clés examinés, octets lus, temps.
 */
@Component({
  selector: 'app-stats',
  imports: [BytesPipe, NumPipe, MicrosPipe],
  template: `
    @let s = stats();
    <div class="stats">
      <div class="stats-head">
        <span class="badge" [class]="planClass()">{{ s.plan }}</span>
        @if (s.index) {
          <span class="muted">index <code>{{ s.index }}</code></span>
        }
        @if (s.partitionsTotal > 0) {
          <span class="muted">partitions <strong>{{ s.partitions.length }}/{{ s.partitionsTotal }}</strong></span>
        }
        @if (label()) {
          <span class="stats-label">{{ label() }}</span>
        }
      </div>
      <div class="metrics">
        <div><span>Résultats</span><strong>{{ s.returned | num }}</strong></div>
        <div><span>Docs examinés</span><strong>{{ s.docsExamined | num }}</strong></div>
        <div><span>Clés examinées</span><strong>{{ s.keysExamined | num }}</strong></div>
        <div>
          <span>Octets lus</span><strong>{{ s.bytesRead | bytes }}</strong>
          @if (s.indexBytesRead > 0) {
            <small class="muted">dont index {{ s.indexBytesRead | bytes }}</small>
          }
        </div>
        <div><span>Fichiers</span><strong>{{ s.filesOpened }}</strong></div>
        <div><span>Temps</span><strong>{{ s.micros | micros }}</strong></div>
      </div>
      @if (s.partitions.length > 0) {
        <div class="chips">
          @for (p of s.partitions; track p) {
            <span class="chip">{{ p }}</span>
          }
        </div>
      }
      @if (s.considered.length > 0) {
        <details>
          <summary>Plans envisagés ({{ s.considered.length }})</summary>
          <ul class="considered">
            @for (c of s.considered; track $index) {
              <li><code>{{ c }}</code></li>
            }
          </ul>
        </details>
      }
    </div>
  `,
  styles: `
    .stats { border: 1px solid var(--border); border-radius: var(--radius); padding: 12px 14px; background: var(--surface-2); }
    .stats-head { display: flex; gap: 12px; align-items: center; flex-wrap: wrap; margin-bottom: 10px; }
    .stats-label { margin-left: auto; font-weight: 600; color: var(--text-2); }
    .metrics { display: grid; grid-template-columns: repeat(auto-fit, minmax(120px, 1fr)); gap: 8px; }
    .metrics div { display: flex; flex-direction: column; }
    .metrics span { font-size: 12px; color: var(--text-2); }
    .metrics strong { font-size: 18px; font-variant-numeric: tabular-nums; }
    .chips { margin-top: 10px; }
    details { margin-top: 10px; }
    summary { cursor: pointer; color: var(--text-2); font-size: 13px; }
    .considered { margin: 6px 0 0; padding-left: 18px; font-size: 13px; }
  `,
})
export class StatsPanel {
  readonly stats = input.required<QueryStats>();
  readonly label = input<string>('');

  protected readonly planClass = computed(() => {
    const plan = this.stats().plan;
    return plan === 'IXSCAN' ? 'badge-good' : plan === 'COLLSCAN' ? 'badge-warn' : 'badge-info';
  });
}
