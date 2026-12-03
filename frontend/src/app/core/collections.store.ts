import { Injectable, inject, signal } from '@angular/core';
import { ApiService } from './api.service';
import { CollectionSummary } from './models';

/** La liste des collections, partagée par la barre latérale et les pages (rechargée après une création ou une suppression). */
@Injectable({ providedIn: 'root' })
export class CollectionsStore {
  private readonly api = inject(ApiService);

  readonly list = signal<CollectionSummary[]>([]);
  readonly error = signal<string | null>(null);

  async reload(): Promise<CollectionSummary[]> {
    try {
      const list = await this.api.collections();
      this.list.set(list);
      this.error.set(null);
      return list;
    } catch (e) {
      this.error.set(String(e));
      this.list.set([]);
      return [];
    }
  }
}
