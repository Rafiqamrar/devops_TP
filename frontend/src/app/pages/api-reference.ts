import { Component } from '@angular/core';

interface Endpoint {
  method: 'GET' | 'POST' | 'PUT' | 'PATCH' | 'DELETE';
  path: string;
  role: string;
  later?: boolean;
}

/** Le contrat de l'API REST, tel qu'il est exposé par le serveur (et ce qui arrivera aux étapes suivantes). */
@Component({
  selector: 'app-api-reference',
  template: `
    <div class="page">
      <div class="page-head"><h1>API REST</h1></div>
      <p class="muted">L'interface n'utilise que ces routes : tout ce qu'elle fait est aussi faisable avec <code>curl</code>.</p>

      @for (group of groups; track group.title) {
        <section class="card">
          <h2>{{ group.title }}</h2>
          <div class="table-wrap">
            <table>
              <tbody>
                @for (e of group.endpoints; track e.method + e.path) {
                  <tr [class.later]="e.later">
                    <td class="method"><span class="badge" [class]="'badge m-' + e.method.toLowerCase()">{{ e.method }}</span></td>
                    <td><code>{{ e.path }}</code></td>
                    <td>{{ e.role }} @if (e.later) { <span class="badge">étape 5</span> }</td>
                  </tr>
                }
              </tbody>
            </table>
          </div>
        </section>
      }

      <section class="card">
        <h2>Exemples</h2>
        <pre class="json">{{ examples }}</pre>
      </section>
    </div>
  `,
  styles: `
    .method { width: 90px; }
    .m-get { background: var(--good-soft); color: var(--good); border-color: transparent; }
    .m-post { background: var(--accent-soft); color: var(--accent); border-color: transparent; }
    .m-put, .m-patch { background: var(--warn-soft); color: var(--warn); border-color: transparent; }
    .m-delete { background: var(--danger-soft); color: var(--danger); border-color: transparent; }
    tr.later { opacity: 0.6; }
  `,
})
export class ApiReference {
  protected readonly groups: { title: string; endpoints: Endpoint[] }[] = [
    {
      title: 'Documents',
      endpoints: [
        { method: 'POST', path: '/collections/{c}/docs', role: 'insérer un document, ou un tableau (insertMany) → 201' },
        { method: 'GET', path: '/collections/{c}/docs?limit=&skip=', role: 'parcourir les documents' },
        { method: 'GET', path: '/collections/{c}/docs/{id}', role: 'lire par _id (?explain=true : avec le plan)' },
        { method: 'PUT', path: '/collections/{c}/docs/{id}', role: 'remplacer le document' },
        { method: 'PATCH', path: '/collections/{c}/docs/{id}', role: 'modifier certains champs ($set)' },
        { method: 'DELETE', path: '/collections/{c}/docs/{id}', role: 'supprimer (tombstone)' },
        { method: 'POST', path: '/collections/{c}/find', role: 'requête : {"filter", "limit", "skip", "hint", "collscan"}' },
        { method: 'POST', path: '/collections/{c}/find?explain=true', role: "plan d'exécution : index, partitions, octets lus" },
      ],
    },
    {
      title: 'Collections, index, partitions',
      endpoints: [
        { method: 'GET', path: '/collections', role: 'liste des collections' },
        { method: 'POST', path: '/collections', role: 'créer : {"name", "partitioning": {"strategy", "key", "partitions", "bounds"}}' },
        { method: 'GET', path: '/collections/{c}/stats', role: 'statistiques, index et partitions' },
        { method: 'DELETE', path: '/collections/{c}', role: 'supprimer la collection' },
        { method: 'GET', path: '/collections/{c}/indexes', role: 'liste des index' },
        { method: 'POST', path: '/collections/{c}/indexes', role: 'créer un index : {"field", "unique"}' },
        { method: 'DELETE', path: '/collections/{c}/indexes/{field}', role: 'supprimer un index' },
        { method: 'GET', path: '/collections/{c}/partitions', role: 'répartition des documents' },
        { method: 'POST', path: '/collections/{c}/compact', role: 'compaction' },
        { method: 'POST', path: '/collections/{c}/reindex', role: 'reconstruire les index' },
        { method: 'POST', path: '/collections/{c}/import', role: 'importer un fichier (multipart "file")' },
      ],
    },
    {
      title: 'Nœud, cluster, santé',
      endpoints: [
        { method: 'GET', path: '/node', role: 'identité du nœud, version, fonctionnalités' },
        { method: 'GET', path: '/cluster', role: 'mode, leader, nœuds' },
        { method: 'GET', path: '/actuator/health/liveness', role: 'sonde Kubernetes : le processus vit' },
        { method: 'GET', path: '/actuator/health/readiness', role: 'sonde Kubernetes : prêt à recevoir du trafic' },
        { method: 'POST', path: '/internal/replicate', role: "recevoir des opérations d'un autre nœud", later: true },
        { method: 'GET', path: '/internal/log?from={lsn}', role: "rattrapage d'un nœud en retard", later: true },
      ],
    },
  ];

  protected readonly examples = [
    "curl -X POST localhost:8080/collections/posts/docs -H 'Content-Type: application/json' \\",
    "     -d '{\"_id\":\"1\",\"Title\":\"Hello\",\"OwnerUserId\":41}'",
    '',
    'curl localhost:8080/collections/posts/docs/1',
    '',
    "curl -X POST 'localhost:8080/collections/posts/find?explain=true' -H 'Content-Type: application/json' \\",
    "     -d '{\"filter\":{\"OwnerUserId\":41}}'",
    '',
    'curl -F file=@test_data/books.json localhost:8080/collections/books/import',
  ].join('\n');
}
