import { Component, DestroyRef, inject, signal } from '@angular/core';
import { RouterLink, RouterLinkActive, RouterOutlet } from '@angular/router';
import { ApiService } from './core/api.service';
import { CollectionsStore } from './core/collections.store';
import { NodeInfo } from './core/models';
import { ToastService } from './core/toast.service';

/** La coquille : barre latérale (navigation, collections), barre du haut (nœud, santé), notifications. */
@Component({
  selector: 'app-root',
  imports: [RouterOutlet, RouterLink, RouterLinkActive],
  templateUrl: './app.html',
  styleUrl: './app.css',
})
export class App {
  protected readonly api = inject(ApiService);
  protected readonly store = inject(CollectionsStore);
  protected readonly toasts = inject(ToastService);

  protected readonly node = signal<NodeInfo | null>(null);
  protected readonly health = signal<'UP' | 'DOWN' | 'UNKNOWN'>('UNKNOWN');

  constructor() {
    this.refresh();
    this.store.reload();
    const timer = setInterval(() => this.refresh(), 10_000);
    inject(DestroyRef).onDestroy(() => clearInterval(timer));
  }

  /** Santé et identité du nœud, toutes les 10 secondes. */
  private async refresh(): Promise<void> {
    try {
      const h = await this.api.health();
      this.health.set(h.status === 'UP' ? 'UP' : 'DOWN');
      this.node.set(await this.api.node());
    } catch {
      this.health.set('DOWN');
    }
  }
}
