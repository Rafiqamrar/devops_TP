import { Component, computed, inject, signal } from '@angular/core';
import { RouterLink } from '@angular/router';
import { ApiService } from '../core/api.service';
import { CollectionsStore } from '../core/collections.store';
import { ClusterInfo, CollectionDetails, NodeInfo } from '../core/models';
import { BytesPipe, NumPipe, UptimePipe } from '../shared/pipes';

/** Vue d'ensemble : le nœud, le cluster, les collections et leurs tailles. */
@Component({
  selector: 'app-dashboard',
  imports: [RouterLink, BytesPipe, NumPipe, UptimePipe],
  templateUrl: './dashboard.html',
})
export class Dashboard {
  private readonly api = inject(ApiService);
  protected readonly store = inject(CollectionsStore);

  protected readonly node = signal<NodeInfo | null>(null);
  protected readonly cluster = signal<ClusterInfo | null>(null);
  protected readonly details = signal<Record<string, CollectionDetails>>({});
  protected readonly loading = signal(true);
  protected readonly offline = signal(false);

  protected readonly totals = computed(() => {
    const all = Object.values(this.details());
    return {
      docs: all.reduce((n, d) => n + d.stats.liveDocs, 0),
      bytes: all.reduce((n, d) => n + d.stats.fileSizeBytes, 0),
      indexes: all.reduce((n, d) => n + d.indexes.length, 0),
    };
  });

  constructor() {
    this.load();
  }

  protected async load(): Promise<void> {
    this.loading.set(true);
    try {
      const [node, cluster, list] = await Promise.all([this.api.node(), this.api.cluster(), this.store.reload()]);
      this.node.set(node);
      this.cluster.set(cluster);
      this.offline.set(false);
      // les détails demandent un parcours de chaque collection : on les charge en parallèle, au fil de l'eau
      await Promise.all(
        list.map(async (c) => {
          const d = await this.api.collection(c.name);
          this.details.update((m) => ({ ...m, [c.name]: d }));
        }),
      );
    } catch {
      this.offline.set(true);
    } finally {
      this.loading.set(false);
    }
  }

  protected has(feature: string): boolean {
    return this.node()?.features.includes(feature) ?? false;
  }
}
