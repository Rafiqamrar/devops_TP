import { Component, inject, input, output, signal } from '@angular/core';
import { FormsModule } from '@angular/forms';
import { ApiService } from '../../core/api.service';
import { CollectionDetails } from '../../core/models';
import { ToastService } from '../../core/toast.service';
import { BytesPipe, NumPipe } from '../../shared/pipes';

/** Les index : fichier trié <champ>.idx + journal, création (unique, multikey), suppression, reconstruction. */
@Component({
  selector: 'app-indexes-tab',
  imports: [FormsModule, BytesPipe, NumPipe],
  template: `
    <div class="stack">
      <section class="card">
        <div class="card-head">
          <h2>Index</h2>
          <div class="actions">
            <button class="btn btn-sm" (click)="reindex()" [disabled]="busy()">Reconstruire (reindex)</button>
          </div>
        </div>
        <div class="table-wrap">
          <table>
            <thead>
              <tr>
                <th>Champ</th><th>Type</th>
                <th class="num">Entrées (fichier trié)</th><th class="num">Journal</th><th class="num">Taille</th><th></th>
              </tr>
            </thead>
            <tbody>
              @for (i of details().indexes; track i.field) {
                <tr>
                  <td><code>{{ i.field }}</code></td>
                  <td>
                    @if (i.field === '_id') { <span class="badge badge-accent">primaire</span> }
                    @if (i.unique && i.field !== '_id') { <span class="badge badge-warn">unique</span> }
                    @if (i.multikey) { <span class="badge badge-info">multikey</span> }
                    @if (!i.unique && !i.multikey && i.field !== '_id') { <span class="badge">secondaire</span> }
                  </td>
                  <td class="num">{{ i.fileEntries | num }}</td>
                  <td class="num">{{ i.logEntries | num }}</td>
                  <td class="num">{{ i.fileBytes | bytes }}</td>
                  <td class="num">
                    @if (i.field !== '_id') {
                      <button class="btn btn-sm btn-danger" (click)="drop(i.field)">Supprimer</button>
                    }
                  </td>
                </tr>
              }
            </tbody>
          </table>
        </div>
        <p class="muted" style="margin-top: 8px"><small>
          Chaque index est un fichier trié sur disque (entrées de 32 octets, recherche dichotomique) et un journal.
          Le journal est fusionné dans le fichier au-delà de 10 000 entrées.
        </small></p>
      </section>

      <section class="card">
        <h2>Créer un index</h2>
        <form class="row" (ngSubmit)="create()">
          <label>Champ (notation pointée acceptée)
            <input type="text" name="field" [(ngModel)]="field" placeholder="OwnerUserId" required />
          </label>
          <label class="inline" [title]="details().partitioned ? 'refusé sur une collection partitionnée' : ''">
            <input type="checkbox" name="unique" [(ngModel)]="unique" [disabled]="details().partitioned" /> unique
          </label>
          <button class="btn btn-primary" type="submit" [disabled]="busy() || !field.trim()">Créer</button>
        </form>
        @if (details().partitioned) {
          <p class="muted"><small>
            Collection partitionnée : l'index est créé dans chaque partition. Un index unique est refusé (il ne serait
            vérifié que dans chaque partition, même règle que MongoDB).
          </small></p>
        }
      </section>
    </div>
  `,
})
export class IndexesTab {
  private readonly api = inject(ApiService);
  private readonly toast = inject(ToastService);

  readonly collection = input.required<string>();
  readonly details = input.required<CollectionDetails>();
  readonly changed = output<void>();

  protected field = '';
  protected unique = false;
  protected readonly busy = signal(false);

  protected async create(): Promise<void> {
    await this.act(async () => {
      const r = await this.api.createIndex(this.collection(), this.field.trim(), this.unique);
      this.toast.success(r.created ? `Index ${r.field} créé` : `L'index ${r.field} existait déjà`);
      this.field = '';
    });
  }

  protected async drop(field: string): Promise<void> {
    if (!confirm(`Supprimer l'index ${field} ?`)) {
      return;
    }
    await this.act(async () => {
      await this.api.dropIndex(this.collection(), field);
      this.toast.success(`Index ${field} supprimé`);
    });
  }

  protected async reindex(): Promise<void> {
    await this.act(async () => {
      await this.api.reindex(this.collection());
      this.toast.success('Index reconstruits depuis data.jsonl');
    });
  }

  private async act(action: () => Promise<void>): Promise<void> {
    this.busy.set(true);
    try {
      await action();
      this.changed.emit();
    } catch (e) {
      this.toast.error(e);
    } finally {
      this.busy.set(false);
    }
  }
}
