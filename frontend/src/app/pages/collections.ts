import { Component, inject, signal } from '@angular/core';
import { FormsModule } from '@angular/forms';
import { Router, RouterLink } from '@angular/router';
import { ApiService } from '../core/api.service';
import { CollectionsStore } from '../core/collections.store';
import { CreateCollectionRequest, Partitioning } from '../core/models';
import { ToastService } from '../core/toast.service';

/** La liste des collections, leur création (simple ou partitionnée) et leur suppression. */
@Component({
  selector: 'app-collections',
  imports: [FormsModule, RouterLink],
  templateUrl: './collections.html',
})
export class Collections {
  private readonly api = inject(ApiService);
  private readonly router = inject(Router);
  private readonly toast = inject(ToastService);
  protected readonly store = inject(CollectionsStore);

  // formulaire de création
  protected name = '';
  protected partitioned = false;
  protected strategy: Partitioning['strategy'] = 'hash';
  protected key = 'OwnerUserId';
  protected partitions = 8;
  protected bounds = '2011,2012,2013';
  protected readonly busy = signal(false);

  constructor() {
    this.store.reload();
  }

  protected async create(): Promise<void> {
    const request: CreateCollectionRequest = { name: this.name.trim() };
    if (this.partitioned) {
      request.partitioning = { strategy: this.strategy, key: this.key.trim() };
      if (this.strategy === 'hash') {
        request.partitioning.partitions = this.partitions;
      }
      if (this.strategy === 'range') {
        request.partitioning.bounds = parseBounds(this.bounds);
      }
    }
    this.busy.set(true);
    try {
      const created = await this.api.createCollection(request);
      this.toast.success(`Collection ${created.name} créée${created.partitioned ? ' (' + created.strategy + ')' : ''}`);
      await this.store.reload();
      this.router.navigate(['/collections', created.name]);
    } catch (e) {
      this.toast.error(e);
    } finally {
      this.busy.set(false);
    }
  }

  protected async drop(name: string): Promise<void> {
    if (!confirm(`Supprimer la collection « ${name} » et tous ses fichiers ? C'est définitif.`)) {
      return;
    }
    try {
      await this.api.dropCollection(name);
      this.toast.success(`Collection ${name} supprimée`);
      await this.store.reload();
    } catch (e) {
      this.toast.error(e);
    }
  }
}

/** « 2011,2012 » → chaînes ; « [0, 100] » → JSON (pour des bornes numériques). */
function parseBounds(text: string): (string | number)[] {
  const t = text.trim();
  if (t.startsWith('[')) {
    return JSON.parse(t) as (string | number)[];
  }
  return t.split(',').map((b) => b.trim()).filter((b) => b.length > 0);
}
