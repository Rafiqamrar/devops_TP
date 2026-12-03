import { Component, inject, input, output, signal } from '@angular/core';
import { ApiService } from '../../core/api.service';
import { CollectionDetails, CompactionReport, ImportReport } from '../../core/models';
import { ToastService } from '../../core/toast.service';
import { BytesPipe, MicrosPipe, NumPipe } from '../../shared/pipes';

/** État du fichier, compaction, import d'un fichier (books.json, Posts.xml) et suppression de la collection. */
@Component({
  selector: 'app-maintenance-tab',
  imports: [BytesPipe, NumPipe, MicrosPipe],
  template: `
    @let s = details().stats;
    <div class="grid">
      <section class="card">
        <h2>Fichier de données</h2>
        <dl class="kv">
          <dt>Documents vivants</dt><dd>{{ s.liveDocs | num }}</dd>
          <dt>Lignes (data.jsonl)</dt><dd>{{ s.totalLines | num }}</dd>
          <dt>Lignes mortes</dt><dd>{{ s.deadLines | num }} <small class="muted">anciennes versions, tombstones</small></dd>
          <dt>Lignes corrompues</dt><dd>{{ s.corruptLines | num }} <small class="muted">CRC invalide</small></dd>
          <dt>Taille</dt><dd>{{ s.fileSizeBytes | bytes }}</dd>
        </dl>
      </section>

      <section class="card">
        <h2>Compaction</h2>
        <p class="muted"><small>
          Réécrit le fichier en ne gardant que la dernière version de chaque document vivant, puis le renomme de façon
          atomique. Les index sont reconstruits (les offsets changent).
        </small></p>
        <button class="btn" (click)="compact()" [disabled]="busy() || s.deadLines === 0">
          Compacter{{ s.deadLines ? ' (' + s.deadLines + ' lignes mortes)' : '' }}
        </button>
        @if (compaction(); as c) {
          <dl class="kv" style="margin-top: 10px">
            <dt>Lignes</dt><dd>{{ c.linesBefore | num }} → {{ c.linesAfter | num }}</dd>
            <dt>Taille</dt><dd>{{ c.bytesBefore | bytes }} → {{ c.bytesAfter | bytes }}</dd>
            <dt>Durée</dt><dd>{{ c.micros | micros }}</dd>
          </dl>
        }
      </section>

      <section class="card">
        <h2>Importer un fichier</h2>
        <p class="muted"><small>
          JSON (tableau ou un document par ligne, MongoDB Extended JSON accepté : <code>test_data/books.json</code>)
          ou dump Stack Exchange <code>Posts.xml</code>.
        </small></p>
        <input type="file" accept=".json,.jsonl,.ndjson,.xml" (change)="pick($event)" />
        <div class="row" style="margin-top: 8px">
          <button class="btn btn-primary" (click)="upload()" [disabled]="busy() || !file()">Importer</button>
          @if (busy() && file()) { <span class="muted">import en cours…</span> }
        </div>
        @if (imported(); as r) {
          <dl class="kv" style="margin-top: 10px">
            <dt>Fichier</dt><dd>{{ r.file }}</dd>
            <dt>Documents</dt><dd>{{ r.rows | num }}</dd>
            <dt>Durée</dt><dd>{{ r.micros | micros }}</dd>
            <dt>Octets écrits</dt><dd>données {{ r.dataBytes | bytes }} · index {{ r.indexBytes | bytes }}</dd>
          </dl>
        }
      </section>

      <section class="card danger">
        <h2>Zone dangereuse</h2>
        <p class="muted"><small>Supprime la collection et tous ses fichiers (données, index, partitions).</small></p>
        <button class="btn btn-danger" (click)="drop()" [disabled]="busy()">Supprimer la collection</button>
      </section>
    </div>
  `,
  styles: `.danger { border-color: var(--danger); }`,
})
export class MaintenanceTab {
  private readonly api = inject(ApiService);
  private readonly toast = inject(ToastService);

  readonly collection = input.required<string>();
  readonly details = input.required<CollectionDetails>();
  readonly changed = output<void>();
  readonly dropped = output<void>();

  protected readonly busy = signal(false);
  protected readonly file = signal<File | null>(null);
  protected readonly compaction = signal<CompactionReport | null>(null);
  protected readonly imported = signal<ImportReport | null>(null);

  protected pick(event: Event): void {
    const input = event.target as HTMLInputElement;
    this.file.set(input.files?.[0] ?? null);
  }

  protected async compact(): Promise<void> {
    await this.act(async () => {
      const r = await this.api.compact(this.collection());
      this.compaction.set(r);
      this.toast.success(`Compaction : ${r.linesBefore} → ${r.linesAfter} lignes`);
      this.changed.emit();
    });
  }

  protected async upload(): Promise<void> {
    const f = this.file();
    if (!f) {
      return;
    }
    await this.act(async () => {
      const r = await this.api.importFile(this.collection(), f);
      this.imported.set(r);
      this.toast.success(`${r.rows} documents importés depuis ${r.file}`);
      this.changed.emit();
    });
  }

  protected async drop(): Promise<void> {
    if (!confirm(`Supprimer définitivement la collection « ${this.collection()} » ?`)) {
      return;
    }
    await this.act(async () => {
      await this.api.dropCollection(this.collection());
      this.toast.success(`Collection ${this.collection()} supprimée`);
      this.dropped.emit();
    });
  }

  private async act(action: () => Promise<void>): Promise<void> {
    this.busy.set(true);
    try {
      await action();
    } catch (e) {
      this.toast.error(e);
    } finally {
      this.busy.set(false);
    }
  }
}
