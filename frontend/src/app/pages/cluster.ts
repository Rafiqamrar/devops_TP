import { Component, inject, signal } from '@angular/core';
import { FormsModule } from '@angular/forms';
import { ApiService } from '../core/api.service';
import { ClusterInfo, NodeInfo, NodeStatus } from '../core/models';
import { ToastService } from '../core/toast.service';

/**
 * L'état du cluster, tel que le décrit GET /cluster.
 *
 * Aujourd'hui : un seul nœud (standalone). La page est déjà construite pour la suite : à l'étape 5, /cluster
 * renverra le leader, les followers, leur dernier LSN et le write concern ; à l'étape 6, un nœud par pod
 * Kubernetes. On peut aussi choisir le nœud que l'interface interroge.
 */
@Component({
  selector: 'app-cluster',
  imports: [FormsModule],
  template: `
    <div class="page">
      <div class="page-head">
        <h1>Cluster</h1>
        <div class="actions"><button class="btn" (click)="load()">Actualiser</button></div>
      </div>

      @if (cluster(); as c) {
        <div class="grid">
          <section class="card">
            <h2>Topologie</h2>
            <dl class="kv">
              <dt>Mode</dt><dd><span class="badge badge-accent">{{ c.mode }}</span></dd>
              <dt>Leader</dt><dd class="mono">{{ c.leader ?? '—' }}</dd>
              <dt>Write concern</dt><dd>{{ c.writeConcern ?? '—' }}</dd>
              <dt>Nœuds</dt><dd>{{ c.nodes.length }} ({{ upCount(c.nodes) }} en ligne)</dd>
            </dl>
          </section>

          <section class="card">
            <h2>Nœud interrogé par l'interface</h2>
            <p class="muted"><small>
              Par défaut, celui qui sert l'interface. Avec la réplication, viser un follower permettra de lire sur un
              autre pod (readPreference=secondary). Le nœud visé doit autoriser cette origine (<code>DOCDB_CORS_ORIGINS</code>).
            </small></p>
            <div class="row">
              <input type="text" [(ngModel)]="target" placeholder="http://docdb-1.docdb:8080" />
              <button class="btn" (click)="use(target)" [disabled]="!target.trim()">Utiliser</button>
              <button class="btn btn-ghost" (click)="use('')" [disabled]="!api.baseUrl()">Revenir au nœud local</button>
            </div>
            <p class="muted" style="margin-top: 6px"><small>Actuellement : <code>{{ api.baseUrl() || 'nœud local' }}</code></small></p>
          </section>
        </div>

        <section class="card">
          <div class="card-head"><h2>Nœuds</h2></div>
          <div class="table-wrap">
            <table>
              <thead><tr><th>Nœud</th><th>URL</th><th>Rôle</th><th>État</th><th class="num">Dernier LSN</th><th></th></tr></thead>
              <tbody>
                @for (n of c.nodes; track n.id) {
                  <tr>
                    <td><code>{{ n.id }}</code> @if (n.self) { <span class="badge">ce nœud</span> }</td>
                    <td class="mono">{{ n.url }}</td>
                    <td><span class="badge" [class.badge-accent]="n.role === 'leader'">{{ n.role }}</span></td>
                    <td><span class="dot" [class.up]="n.status === 'UP'" [class.down]="n.status === 'DOWN'"></span> {{ n.status }}</td>
                    <td class="num">{{ n.lastLsn ?? '—' }}</td>
                    <td class="num"><button class="btn btn-sm" (click)="use(n.self ? '' : n.url)">Interroger</button></td>
                  </tr>
                }
              </tbody>
            </table>
          </div>
        </section>

        @if (c.mode === 'standalone') {
          <section class="card">
            <h2>Ce qui s'affichera ici</h2>
            <ul class="roadmap">
              <li><strong>Étape 5, réplication</strong> : un leader et des followers, le LSN appliqué par chacun (donc leur
                retard), le write concern (<code>w=1</code> ou <code>w=majority</code>), et le rattrapage d'un nœud relancé.</li>
              <li><strong>Étape 5b, sharding</strong> : la carte des shards (quelle partition sur quel nœud).</li>
              <li><strong>Étape 6, Kubernetes</strong> : un nœud par pod (<code>docdb-0</code>, <code>docdb-1</code>,
                <code>docdb-2</code>), qui revient avec le même nom après un <code>kubectl delete pod</code>.</li>
            </ul>
            @if (node(); as n) {
              <p class="muted"><small>Fonctionnalités annoncées par ce nœud :
                @for (f of n.features; track f) { <code>{{ f }}</code>{{ $last ? '' : ', ' }} }
              </small></p>
            }
          </section>
        }
      } @else {
        <p class="muted">Chargement…</p>
      }
    </div>
  `,
  styles: `.roadmap { margin: 0; padding-left: 18px; display: flex; flex-direction: column; gap: 6px; }`,
})
export class Cluster {
  protected readonly api = inject(ApiService);
  private readonly toast = inject(ToastService);

  protected readonly cluster = signal<ClusterInfo | null>(null);
  protected readonly node = signal<NodeInfo | null>(null);
  protected target = '';

  constructor() {
    this.load();
  }

  protected async load(): Promise<void> {
    try {
      const [cluster, node] = await Promise.all([this.api.cluster(), this.api.node()]);
      this.cluster.set(cluster);
      this.node.set(node);
    } catch (e) {
      this.toast.error(e);
    }
  }

  protected upCount(nodes: NodeStatus[]): number {
    return nodes.filter((n) => n.status === 'UP').length;
  }

  protected use(url: string): void {
    this.api.useNode(url.trim());
    this.toast.info(url.trim() ? `L'interface interroge maintenant ${url.trim()}` : "L'interface interroge le nœud local");
    this.load();
  }
}
