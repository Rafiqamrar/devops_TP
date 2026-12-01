# docdb : une base NoSQL orientée documents, écrite à la main

Projet noté du cours DataOps (ENSEIRB-MATMECA). Le but est de construire **depuis zéro** une base de documents JSON
qui stocke ses données **uniquement dans des fichiers**. Elle sera ensuite indexée, partitionnée, répliquée et déployée
sur Kubernetes.

Ce dépôt contient l'**étape 1** : un moteur CRUD en ajout seul (append-only), utilisable comme classe Java et en ligne de
commande, qui **mesure ce qu'il lit** pour chaque requête. Ces mesures serviront de référence aux étapes suivantes.

Stack : Java 21, Spring Boot 3.5, Maven (wrapper `./mvnw`). Données de test : posts Stack Exchange (`Posts.xml`).

---

## Règles du projet

| | Règle | Dans ce projet |
|---|---|---|
| ✅ | lire et écrire des fichiers (`java.nio`) | `FileChannel` en APPEND pour écrire, `FileChannel` + flux compté pour lire |
| ✅ | bibliothèque standard Java | StAX pour le XML, `CRC32`, `ReentrantReadWriteLock`, `System.Logger` |
| ✅ | Jackson pour le JSON | seule dépendance du moteur (`ObjectNode`) |
| ✅ | Spring Web pour l'API | mode `serve` (actuator pour l'instant). **Aucun import Spring dans `engine`**, vérifié par `EngineIsolationTest` |
| ✅ | JUnit 5 / AssertJ | 47 tests, `@TempDir` |
| ❌ | bases existantes (H2, SQLite, RocksDB, MapDB, Redis, MongoDB…) | aucune |
| ❌ | Spring Data / JPA / Hibernate | aucun |
| ❌ | bibliothèques qui stockent, indexent ou interrogent à notre place (Lucene, Chronicle Map, Parquet, Arrow…) | aucune |

Les seules dépendances sont `spring-boot-starter-web`, `spring-boot-starter-actuator` et `spring-boot-starter-test`
(tests). Le format de fichier, le parsing des lignes, le CRC, la reprise après crash, la compaction, le moteur de filtres,
le verrouillage et la mesure sont écrits à la main.

## Structure

```
src/main/java/fr/enseirb/docdb/
├── DocDbApplication.java     point d'entrée : « serve » → Spring Boot, sinon → CLI (sans contexte Spring)
├── engine/                   le moteur (JDK + Jackson, aucun import Spring)
│   ├── DocumentStore         l'interface : insert, insertMany, findById, find, update, replace, delete, compact, stats
│   ├── FileDocumentStore     une collection = un fichier JSON Lines en ajout seul
│   ├── Database              DATA_DIR → collections/<nom>/data.jsonl
│   ├── Filter                filtres façon MongoDB, évalués à la main
│   ├── QueryStats, Result, CompactionReport, CollectionStats, FsyncMode, StoreOptions, exceptions
│   ├── storage/              le format sur disque
│   │   ├── AppendLog         écriture en ajout seul (append → offset), fsync, réparation de la fin, remplacement atomique
│   │   ├── RecordCodec       ligne JSON ⇄ LogRecord, CRC32
│   │   ├── LogScanner        découpe en lignes par blocs de 64 Ko, avec l'offset de chaque ligne
│   │   └── CountingInputStream  compte les octets réellement lus
│   ├── index/                (étape 2)
│   └── partition/            (étape 3)
├── cli/DocDbCli              les commandes
├── bench/                    PostsXmlLoader (StAX → insertMany), PostsXmlGenerator (Posts.xml synthétique)
├── cluster/                  (réplication, plus tard)
└── api/                      (API REST, plus tard)
bench/step1.sh                script du bench de l'étape 1
```

## Build et tests

Prérequis : JDK 21 (le wrapper télécharge Maven tout seul).

```bash
./mvnw verify          # compile, lance les 47 tests, produit target/docdb.jar
```

Le jar est un jar exécutable Spring Boot : `target/docdb.jar`.

## Ligne de commande

```bash
java -jar target/docdb.jar [--fsync always|batch] <commande> [arguments]
```

**Choix d'implémentation : une classe main dédiée.** `DocDbApplication.main` regarde le premier argument. Si c'est
`serve`, il démarre Spring Boot. Sinon, il appelle directement `DocDbCli`, **sans démarrer de contexte Spring**. Une
commande sur une petite collection prend environ 0,4 s, JVM comprise, ce qui compte quand le bench lance une JVM par
requête.

Le répertoire de données vient de la variable **`DATA_DIR`** (défaut `./data`). La collection `posts` est stockée dans
`$DATA_DIR/collections/posts/data.jsonl`.

| Commande | Effet |
|---|---|
| `insert <collection> '<json>'` | insère un document (UUID généré si `_id` est absent ; erreur si l'`_id` est déjà vivant) |
| `get <collection> <id>` | lit un document par `_id` |
| `find <collection> '<filtre json>' [--limit N]` | renvoie les documents qui correspondent au filtre (`{}` ou rien = tous) |
| `update <collection> <id> '<patch json>'` | fusionne des champs (`$set`, notation pointée acceptée) |
| `replace <collection> <id> '<json>'` | remplace le document entier |
| `delete <collection> <id>` | supprime un document (tombstone) |
| `load <collection> <chemin/Posts.xml>` | charge un dump Stack Exchange (lots de 1000) |
| `compact <collection>` | réécrit le fichier sans les lignes mortes |
| `stats <collection>` | documents vivants, lignes totales, lignes mortes, taille du fichier |
| `gen-posts <chemin/Posts.xml> [--rows N]` | *(en plus)* génère un `Posts.xml` synthétique, 59 000 lignes par défaut |
| `serve` | démarre Spring Boot (port 8080 ou `$PORT`, `GET /actuator/health`) |

Options : `--fsync always|batch` (défaut `always`), `--limit N` (pour `find`). Codes de sortie : `0` OK, `1` erreur
(doublon, JSON invalide…), `2` mauvaise utilisation.

### Exemples

```bash
export DATA_DIR=./data
java -jar target/docdb.jar insert posts '{"_id":"1","Title":"Hello","Score":3,"Tags":["java"]}'
java -jar target/docdb.jar get posts 1
java -jar target/docdb.jar find posts '{"Score":{"$gte":1},"Tags":"java"}' --limit 10
java -jar target/docdb.jar update posts 1 '{"Score":4,"owner.name":"bob"}'
java -jar target/docdb.jar replace posts 1 '{"Title":"Bye"}'
java -jar target/docdb.jar delete posts 1
java -jar target/docdb.jar load posts ~/Downloads/Posts.xml
java -jar target/docdb.jar compact posts
java -jar target/docdb.jar stats posts
```

Sortie : le résultat en JSON, puis une ligne de mesure.

```
$ java -jar target/docdb.jar get posts 42
{
  "_id" : "42",
  "PostTypeId" : 2,
  "ParentId" : 1,
  "CreationDate" : "2010-07-20T13:49:15.865",
  "Score" : 5,
  ...
  "_v" : 1
}
[COLLSCAN] returned=1 bytesRead=63326713 docsExamined=59000 filesOpened=1 time=290.531ms
```

Les écritures affichent `[WRITE] time=…ms`, `stats` affiche `[STATS]`, `compact` affiche `[COMPACT]` et `load` affiche
`[LOAD]`.

### Utilisation comme classe Java

```java
try (Database db = new Database(Path.of("data"), StoreOptions.of(FsyncMode.ALWAYS))) {
    DocumentStore posts = db.collection("posts");
    String id = posts.insert((ObjectNode) mapper.readTree("{\"Title\":\"Hello\",\"Score\":3}"));
    Result<List<ObjectNode>> r = posts.find(Filter.parse("{\"Score\":{\"$gt\":1}}"), 10);
    System.out.println(r.value() + " " + r.stats().format());
}
```

## Format de stockage : JSON Lines en ajout seul

Une collection est **un seul fichier** `data.jsonl`. Chaque ligne décrit **une opération**, et on écrit **toujours à la
fin** du fichier, jamais au milieu :

```
{"op":"put","_id":"1","_v":1,"_ts":1795512142437,"doc":{"_id":"1","Title":"Hello","Score":3},"_crc":"f6767ce4"}
{"op":"put","_id":"1","_v":2,"_ts":1795512142793,"doc":{"_id":"1","Title":"Hello","Score":4},"_crc":"645e8149"}
{"op":"del","_id":"1","_v":3,"_ts":1795512143127,"_crc":"73175bc9"}
```

| Opération | Ce qui est écrit |
|---|---|
| **CREATE** `insert` | une ligne `put` avec le document complet. `_id` = UUID s'il est absent. Refusé (`DuplicateIdException`) si l'`_id` est vivant. `_v = 1`, ou `_v` du tombstone + 1 si l'id avait été supprimé |
| **READ** | la version courante d'un `_id` est **sa dernière ligne**. Si c'est un `del`, le document n'existe pas |
| **UPDATE** `update` | sémantique `$set` : les champs du patch sont fusionnés dans la version courante (notation pointée `a.b` acceptée, forme `{"$set":{…}}` acceptée). Nouvelle ligne `put` complète avec `_v + 1` |
| **UPDATE** `replace` | nouvelle ligne `put` avec le document entier, `_v + 1` |
| **DELETE** | ligne `del` (**tombstone**), `_v + 1` |

- **`_v`**, la version d'un document, augmente de 1 à chaque écriture du même `_id`, y compris quand on réinsère un id
  supprimé. Elle servira à résoudre les conflits de réplication. Les documents renvoyés portent leur `_v`, et un `_v`
  fourni par l'utilisateur est ignoré.
- **`_ts`** : heure d'écriture, en ms.
- **Table des versions** (`_id → dernière _v, vivant ?`). Elle est gardée en mémoire **pour les écritures seulement**
  (refuser un doublon, calculer `_v`) et construite par un parcours complet à la première écriture. Sans elle, chaque
  insertion relirait tout le fichier et le chargement deviendrait quadratique. **Les lectures ne s'en servent jamais**,
  elles restent en COLLSCAN. À l'étape 2, il suffira d'y ajouter l'offset de la ligne pour obtenir l'index primaire.

### CRC32 par ligne

Le dernier champ de chaque ligne est `"_crc":"xxxxxxxx"` : le CRC32, en 8 caractères hexa, des octets de la ligne **sans**
ce suffixe. Comme le suffixe a une longueur fixe, le CRC se vérifie directement sur les **octets bruts**, avant le parsing
JSON, sans dépendre de la façon dont Jackson re-sérialiserait la ligne. Une ligne dont le CRC ou le JSON est invalide est
**ignorée**, **journalisée** (`WARNING … ligne ignorée à l'offset N (CRC invalide)`) et comptée dans
`stats.corruptLines`. Le moteur ne plante pas.

### Reprise après crash

- Une ligne est écrite en un seul `write` (`ligne + \n`). Un crash au milieu laisse une fin de fichier **sans `\n`**. À
  l'ouverture, `AppendLog.repairTail` remonte le fichier depuis la fin et le **tronque juste après le dernier `\n`**.
  On lit seulement la fin du fichier, pas tout le fichier.
- Un fichier `data.jsonl.compact.tmp` restant (compaction interrompue) est supprimé à l'ouverture.

### Durabilité (`fsync`)

| Mode | Comportement |
|---|---|
| `always` (défaut) | `FileChannel.force()` après chaque opération, avant de rendre la main |
| `batch` | `force()` toutes les 1000 lignes et à la fermeture. Un crash du processus ne perd rien (les données sont déjà dans le noyau), un crash de la machine peut perdre le dernier lot |

`insertMany` prend **un seul verrou**, valide **tout le lot avant d'écrire** (doublons dans le lot et avec la base),
puis écrit chaque lot de 1000 en **un seul `write` suivi d'un seul `force()`**, quel que soit le mode.

`AppendLog.append` renvoie **l'offset** de la ligne écrite et `appendAll` renvoie l'offset de chacune. C'est le point
d'extension pour l'index de l'étape 2.

### Compaction

1. passe 1 : on note l'offset de la dernière ligne de chaque `_id` ;
2. passe 2 : on recopie **octet pour octet** les lignes des documents vivants (le CRC reste valide, rien n'est
   re-sérialisé) dans `data.jsonl.compact.tmp` ;
3. `force()` du fichier temporaire, puis `Files.move(tmp, data.jsonl, ATOMIC_MOVE)`, puis `fsync` du répertoire quand le
   système le permet.

Si on crashe avant le renommage, `data.jsonl` est intact et le temporaire est supprimé à la réouverture. Si on crashe
après, le nouveau fichier est complet. On ne voit donc jamais un état intermédiaire. Les versions `_v` des documents sont
conservées.

### Concurrence

Un `ReentrantReadWriteLock` par collection : **lectures en parallèle, une seule écriture à la fois**. Toutes les écritures
passent par le verrou d'écriture, et une ligne part en un seul `write`, donc aucune ligne n'est jamais mélangée (test :
8 threads × 1000 insertions en parallèle). Chaque lecture ouvre son propre `FileChannel` et lit jusqu'à la taille connue
au moment où elle prend le verrou.

## Requêtes et mesure

### Filtres (`Filter`, écrit à la main)

| Syntaxe | Exemple |
|---|---|
| égalité | `{"OwnerUserId":41}` (41 et 41.0 sont égaux) |
| `$eq $ne $gt $gte $lt $lte` | `{"Score":{"$gt":100}}`, `{"Score":{"$gte":10,"$lt":20}}` |
| `$in` | `{"PostTypeId":{"$in":[1,2]}}` |
| ET implicite | `{"PostTypeId":1,"Score":{"$gt":10}}` |
| notation pointée | `{"owner.address.city":"Bordeaux"}`, `{"Tags.0":"java"}` |
| champ tableau | `{"Tags":"java"}` est vrai si un élément vaut `java` |
| champ absent | `{"x":null}` et `{"x":{"$ne":1}}` sont vrais si `x` est absent ; `$gt`/`$lt`… sont faux |

Les nombres sont comparés par valeur : en `long` si les deux sont entiers, sinon en `BigDecimal`, donc 41 == 41.0 et pas
de perte au-delà de 2⁵³. Les chaînes sont comparées dans l'ordre lexicographique, ce qui marche pour les dates ISO-8601
(`{"CreationDate":{"$gte":"2010-01-01"}}`). Entre deux types différents, une comparaison est toujours fausse. Un
opérateur inconnu lève une `IllegalArgumentException`.

### `find` sans index = COLLSCAN

`findById` et `find` lisent **tout le fichier** et gardent la dernière version de chaque `_id`. Pour `find`, on ne garde en
mémoire que les `_id` dont la dernière version vérifie le filtre : un `put` qui ne correspond plus, ou un `del`, retire
l'id. La `limit` s'applique **à la fin**, car une ligne plus loin peut toujours remplacer ou supprimer une version déjà
vue. Sans index, on ne peut donc jamais s'arrêter avant la fin du fichier.

### `QueryStats`

Chaque lecture renvoie `Result<T>(value, QueryStats)` :

| Champ | Mesure |
|---|---|
| `plan` | `COLLSCAN` (en attendant les index) |
| `returned` | documents renvoyés |
| `bytesRead` | octets **réellement lus sur le disque**. `CountingInputStream` est placé directement sur le flux du `FileChannel`, sous tout buffer |
| `docsExamined` | lignes examinées (vérification du CRC puis parsing JSON) |
| `filesOpened` | fichiers ouverts (1 tant qu'il n'y a pas de partitions) |
| `micros` | durée de la requête (`System.nanoTime`), verrou compris, JVM non comprise |

## Chargeur `Posts.xml`

`PostsXmlLoader` lit le fichier en **streaming avec StAX** (`XMLStreamReader`), sans jamais le charger en mémoire. DTD et
entités externes sont désactivées (XXE). Pour chaque `<row>` :

- `Id` devient `_id` (chaîne) ;
- `PostTypeId`, `Score`, `OwnerUserId`, `ViewCount`, `AnswerCount`, `CommentCount`, `ParentId` et `AcceptedAnswerId`
  deviennent des nombres ;
- `Tags` : `<java><nio>` devient `["java","nio"]` (le format `|java|nio|` des dumps récents est aussi accepté) ;
- les autres attributs, dont les dates ISO (`2010-07-19T19:12:12.510`), restent des chaînes.

Les documents sont insérés avec `insertMany` par lots de 1000. La progression est affichée tous les 10 000 posts, puis la
durée totale.

**Données de bench.** Comme le vrai dump n'était pas disponible, `gen-posts` (`PostsXmlGenerator`) produit un
`Posts.xml` **synthétique et déterministe** (graine fixe, donc mesures reproductibles) au même schéma :
59 000 lignes, environ 61 Mo, 40 % de questions et 60 % de réponses avec `ParentId`, scores à longue traîne, quelques
utilisateurs très actifs, `Body` HTML d'environ 1 Ko et tags `<a><b>`. Le vrai dump s'utilise de la même façon :
`bench/step1.sh /chemin/Posts.xml`.

## Benchmarks – Étape 1

```bash
./mvnw -q -DskipTests package
bench/step1.sh                    # génère bench/Posts.xml (synthétique) s'il est absent
bench/step1.sh ~/dl/Posts.xml     # ou le vrai dump
```

Le script recrée la collection `posts` dans `DATA_DIR` (défaut `./data-bench`), lance `get posts 42`,
`find posts '{"OwnerUserId":41}'` et `find posts '{"Score":{"$gt":100}}'` (`REPEAT=3` fois chacune), puis affiche les
lignes du tableau ci-dessous.

**Conditions** : Apple M1, 8 Go, SSD, macOS 27, Temurin 21. Fichier `Posts.xml` synthétique (59 000 posts, 61,3 Mo),
devenu `data.jsonl` (59 000 lignes, **63 326 713 octets**). Chargement : 59 000 posts en 0,89 s (environ 66 000 docs/s,
`fsync` par lot de 1000). Temps = meilleur de 3 exécutions, une JVM neuve à chaque fois.

| Requête | Plan | Résultats | Octets lus | Docs examinés | Temps |
|---|---|---:|---:|---:|---:|
| `get posts 42` | COLLSCAN | 1 | 63 326 713 | 59 000 | 290 ms |
| `find posts '{"OwnerUserId":41}'` | COLLSCAN | 51 | 63 326 713 | 59 000 | 358 ms |
| `find posts '{"Score":{"$gt":100}}'` | COLLSCAN | 126 | 63 326 713 | 59 000 | 353 ms |
| *(vrai dump Stack Exchange)* | | | | | |

**Lecture des résultats.** Sans index, chaque requête lit **100 % du fichier** (`bytesRead` = taille de `data.jsonl`) et
**examine toutes les lignes**, que la réponse contienne 1 document (`get`) ou 126. Le coût ne dépend pas de la
sélectivité, il ne dépend que de la taille de la collection. Le temps (environ 0,3 s pour 63 Mo) vient surtout du parsing
JSON des 59 000 lignes. C'est la référence pour l'étape 2 : avec un index `_id → offset`, `get` devrait lire une seule
ligne (environ 1 Ko au lieu de 63 Mo). Avec des index secondaires, `find` devrait ne lire que les documents renvoyés.

Effet des lignes mortes : après `update posts 42`, le fichier a 59 001 lignes et chaque COLLSCAN examine une ligne de plus.
`compact` revient à 59 000 lignes (`[COMPACT] lines=59001->59000`).

## Tests

`./mvnw verify` lance 47 tests (JUnit 5 + AssertJ, `@TempDir`) :

| # | Exigence | Test |
|---|---|---|
| 1 | insert puis findById renvoie le même document | `FileDocumentStoreTest.insertThenFindByIdReturnsTheSameDocument` |
| 2 | update `$set` : document fusionné, `_v` incrémenté | `updateMergesThePatchAndIncrementsTheVersion`, `replaceSwapsTheWholeDocument` |
| 3 | delete, puis findById vide, y compris après réouverture | `deletedDocumentStaysDeletedAfterReopen`, `reinsertingADeletedIdKeepsTheVersionMonotonic` |
| 4 | insert d'un `_id` vivant → exception | `insertingALiveIdThrows`, `insertManyIsRejectedAsAWholeOnDuplicates` |
| 5 | dernière ligne tronquée → démarrage normal, lignes valides lues | `truncatedLastLineIsRemovedOnStartup`, `StorageTest.repairTailTruncatesAfterTheLastNewline` |
| 6 | CRC faux → ligne ignorée, pas de crash | `lineWithABadCrcIsSkipped`, `StorageTest.codecDetectsAnyFlippedByte` |
| 7 | compaction : mêmes résultats, fichier plus petit, plus de lignes mortes | `compactionKeepsResultsShrinksTheFileAndRemovesDeadLines`, `leftoverCompactionFileFromACrashIsIgnoredAndDeleted` |
| 8 | 8 threads × 1000 inserts → 8000 docs, lignes JSON valides | `parallelInsertsFromEightThreadsNeverInterleaveLines` (avec un lecteur en parallèle) |
| 9 | Filter : égalité, `$gt/$lt`, `$in`, `$ne`, ET, champ absent, notation pointée | `FilterTest` (11 tests) |
| 10 | QueryStats : docsExamined = nombre de lignes, bytesRead = taille du fichier | `collscanStatsCountEveryLineAndEveryByte` |
| 11 | chargeur sur un petit `Posts.xml` (5 lignes) | `PostsXmlLoaderTest` (`src/test/resources/posts-sample.xml`) |
| + | offsets de `append`, découpe en lignes à cheval sur deux blocs, CLI, mode `serve`, moteur sans Spring | `StorageTest`, `DocDbCliTest`, `DocDbApplicationTest`, `EngineIsolationTest` |

## Limites connues (étape 1)

- **Tout est COLLSCAN** : chaque lecture parcourt tout le fichier. C'est voulu, c'est la référence de l'étape 2.
- **`update` relit le fichier** pour obtenir le document courant. Depuis la CLI, comme chaque commande est un nouveau
  processus, il faut en plus construire la table des versions, donc deux parcours (environ 0,7 s sur 63 Mo).
  `insert`/`replace`/`delete` font un parcours à la première écriture du processus.
- **Un seul processus écrivain** par collection : le verrou est en mémoire, rien n'empêche deux processus d'écrire dans le
  même fichier en même temps (pas de `FileLock`).
- **La compaction supprime les tombstones** : si un id supprimé est réinséré après une compaction, son `_v` repart de 1.
  Il faudra garder les tombstones assez longtemps pour la réplication.
- Une **ligne corrompue** est ignorée : si c'était la dernière version d'un document, on lit la version précédente (ou
  rien). Une compaction supprime définitivement les lignes corrompues.
- `find` garde en mémoire les documents qui correspondent (pas les autres). `compact` et la table des versions gardent
  une entrée par `_id`.
- Filtres : pas de `$or`, `$and` explicite, `$nin`, `$exists`, `$regex`, ni de tri ou de projection. Update : seulement
  `$set`.
- Le temps affiché mesure la requête dans une JVM **froide** (une JVM par commande CLI). `bytesRead` et `docsExamined`
  sont exacts et reproductibles, ce sont les métriques à comparer.
- Les mesures du tableau viennent d'un `Posts.xml` **synthétique**. La ligne « vrai dump » reste à remplir.

## Suite

- **Étape 2 – index** : `engine/index`, index primaire `_id → offset` (à partir de la table des versions et des offsets
  renvoyés par `append`), puis index secondaires. Plan `IXSCAN` dans `QueryStats`.
- **Étape 3 – partitionnement** : `engine/partition`, plusieurs fichiers par collection (`filesOpened`).
- **Réplication / cluster** (`cluster`, résolution de conflits par `_v`), **API REST** (`api`), Docker, Kubernetes.
