# DocDB · interface web

Interface d'administration de DocDB en **Angular 21** (composants autonomes, signaux, sans zone.js). Elle ne fait
qu'appeler l'API REST du serveur (`java -jar target/docdb.jar serve`) : tout ce qu'elle fait est aussi faisable avec
`curl`.

## Lancer

Prérequis : Node 20.19+, 22.12+ ou 24+ et npm.

```bash
npm install                 # une seule fois
```

**En développement** (rechargement à chaud) : le serveur Java sur le port 8080, l'interface sur le port 4200.
`proxy.conf.json` renvoie `/collections`, `/node`, `/cluster` et `/actuator` vers le port 8080.

```bash
# terminal 1, à la racine du dépôt
java -jar target/docdb.jar serve
# terminal 2, dans frontend/
npm start                   # http://localhost:4200
```

**Servie par Spring Boot** : on construit l'interface, et le serveur Java la sert lui-même sur http://localhost:8080/
(`spring.web.resources.static-locations` pointe sur `frontend/dist/docdb-ui/browser`, ou sur `DOCDB_UI_DIR`).

```bash
npm run build               # dans frontend/
cd .. && java -jar target/docdb.jar serve
```

## Organisation

```
src/app/
├── core/
│   ├── models.ts             les objets JSON de l'API
│   ├── api.service.ts        le seul point d'accès à l'API (nœud ciblé paramétrable pour le cluster)
│   ├── collections.store.ts  la liste des collections (barre latérale)
│   └── toast.service.ts      les notifications
├── shared/                   panneau de statistiques (explain), éditeur JSON, formatage
└── pages/
    ├── dashboard             nœud, cluster, collections et tailles
    ├── collections           liste, création (simple ou partitionnée), suppression
    ├── collection-detail     une collection, en onglets :
    │   └── tabs/             documents · requête & explain · index · partitions · maintenance
    ├── cluster               topologie (standalone aujourd'hui, réplication et pods ensuite)
    └── api-reference         les routes de l'API
```

Les URLs sont en `#/…` (routage par hash) : le serveur n'a qu'un `index.html` à servir, quelle que soit la page.

## Prête pour la suite du projet

- **`GET /node`** annonce les fonctionnalités du nœud (`features`) ; **`GET /cluster`** décrit la topologie. Aujourd'hui
  `standalone` avec un seul nœud ; avec la réplication (étape 5), le leader, les followers, leur LSN et le write
  concern, déjà affichés par la page Cluster.
- **`ApiService.baseUrl`** : le nœud interrogé se choisit dans la page Cluster (lire sur un follower, viser un pod).
- Les collections partitionnées (étape 3) et leurs partitions sont gérées ; le sharding (étape 5b) ajoutera la carte
  des shards à la page Cluster.
