import { Component, effect, inject, input, signal, untracked } from '@angular/core';
import { Router, RouterLink } from '@angular/router';
import { ApiService } from '../core/api.service';
import { CollectionDetails } from '../core/models';
import { ToastService } from '../core/toast.service';
import { BytesPipe, NumPipe } from '../shared/pipes';
import { DocumentsTab } from './tabs/documents-tab';
import { IndexesTab } from './tabs/indexes-tab';
import { MaintenanceTab } from './tabs/maintenance-tab';
import { PartitionsTab } from './tabs/partitions-tab';
import { QueryTab } from './tabs/query-tab';

type Tab = 'documents' | 'query' | 'indexes' | 'partitions' | 'maintenance';

/** Une collection : ses chiffres en tête, puis un onglet par activité (l'onglet est dans l'URL : ?tab=query). */
@Component({
  selector: 'app-collection-detail',
  imports: [RouterLink, BytesPipe, NumPipe, DocumentsTab, QueryTab, IndexesTab, PartitionsTab, MaintenanceTab],
  template: `
    <div class="page">
      <div class="page-head">
        <a routerLink="/collections" class="muted">Collections</a>
        <span class="muted">/</span>
        <h1>{{ name() }}</h1>
        @if (details(); as d) {
          @if (d.partitioned) {
            <span class="badge badge-info">{{ d.strategy }}</span>
          } @else {
            <span class="badge">un fichier</span>
          }
        }
        <div class="actions">
          <button class="btn" (click)="load()">Actualiser</button>
        </div>
      </div>

      @if (missing()) {
        <div class="notice warn">Cette collection n'existe pas (ou plus). <a routerLink="/collections">Retour aux collections</a></div>
      } @else if (details(); as d) {
        <div class="grid summary">
          <div class="card"><span class="muted">Documents vivants</span><div class="big-number">{{ d.stats.liveDocs | num }}</div></div>
          <div class="card"><span class="muted">Sur disque (data.jsonl)</span><div class="big-number">{{ d.stats.fileSizeBytes | bytes }}</div></div>
          <div class="card"><span class="muted">Lignes mortes</span><div class="big-number">{{ d.stats.deadLines | num }}</div></div>
          <div class="card"><span class="muted">Index</span><div class="big-number">{{ d.indexes.length }}</div></div>
          @if (d.partitioned) {
            <div class="card"><span class="muted">Partitions</span><div class="big-number">{{ d.partitions.length }}</div></div>
          }
        </div>

        <nav class="tabs" role="tablist">
          <button [class.active]="current() === 'documents'" (click)="select('documents')">Documents</button>
          <button [class.active]="current() === 'query'" (click)="select('query')">Requête &amp; explain</button>
          <button [class.active]="current() === 'indexes'" (click)="select('indexes')">Index</button>
          @if (d.partitioned) {
            <button [class.active]="current() === 'partitions'" (click)="select('partitions')">Partitions</button>
          }
          <button [class.active]="current() === 'maintenance'" (click)="select('maintenance')">Maintenance</button>
        </nav>

        @switch (current()) {
          @case ('documents') { <app-documents-tab [collection]="name()" (changed)="load()" /> }
          @case ('query') { <app-query-tab [collection]="name()" [indexes]="d.indexes" [partitioning]="d.partitioning" /> }
          @case ('indexes') { <app-indexes-tab [collection]="name()" [details]="d" (changed)="load()" /> }
          @case ('partitions') { <app-partitions-tab [details]="d" /> }
          @case ('maintenance') { <app-maintenance-tab [collection]="name()" [details]="d" (changed)="load()" (dropped)="dropped()" /> }
        }
      } @else {
        <p class="muted">Chargement…</p>
      }
    </div>
  `,
  styles: `.summary { grid-template-columns: repeat(auto-fit, minmax(170px, 1fr)); }`,
})
export class CollectionDetail {
  private readonly api = inject(ApiService);
  private readonly router = inject(Router);
  private readonly toast = inject(ToastService);

  /** Paramètre de route :name et paramètre d'URL ?tab=… (liés par withComponentInputBinding). */
  readonly name = input.required<string>();
  readonly tab = input<string | undefined>(undefined);

  protected readonly details = signal<CollectionDetails | null>(null);
  protected readonly missing = signal(false);
  protected readonly current = signal<Tab>('documents');

  constructor() {
    effect(() => {
      this.name(); // recharge quand on change de collection
      untracked(() => {
        this.details.set(null);
        this.load();
      });
    });
    effect(() => {
      const t = this.tab();
      if (t === 'documents' || t === 'query' || t === 'indexes' || t === 'partitions' || t === 'maintenance') {
        this.current.set(t);
      }
    });
  }

  protected async load(): Promise<void> {
    try {
      this.details.set(await this.api.collection(this.name()));
      this.missing.set(false);
    } catch (e) {
      this.missing.set(true);
      this.toast.error(e);
    }
  }

  protected select(tab: Tab): void {
    this.current.set(tab);
    this.router.navigate([], { queryParams: { tab }, replaceUrl: true });
  }

  protected dropped(): void {
    this.router.navigate(['/collections']);
  }
}
