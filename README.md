# docdb : une base NoSQL orientée documents, écrite à la main

Projet noté du cours DataOps (ENSEIRB-MATMECA). Le but est de construire **depuis zéro** une base de documents JSON
qui stocke ses données **uniquement dans des fichiers**. Elle sera ensuite indexée, partitionnée, répliquée et déployée
sur Kubernetes.

Ce dépôt contient :

- l'**étape 1** : un moteur CRUD en ajout seul (append-only), utilisable comme classe Java et en ligne de commande, qui
  **mesure ce qu'il lit** pour chaque requête ;
- l'**étape 2** : des **index sur disque** (fichier trié + journal, comme un petit LSM), l'index primaire `_id` toujours
  présent, des index secondaires (uniques, multikey), un **planificateur** IXSCAN / COLLSCAN et `--explain`. Les mêmes
  requêtes sont mesurées avec et sans index ([Étape 2 : index](#étape-2--index)).

Stack : Java 21, Spring Boot 3.5, Maven (wrapper `./mvnw`). Données de test : posts Stack Exchange (`Posts.xml`).

---

## Règles du projet

| | Règle | Dans ce projet |
|---|---|---|
| ✅ | lire et écrire des fichiers (`java.nio`) | `FileChannel` en APPEND pour écrire, `FileChannel` + flux compté pour lire |
| ✅ | bibliothèque standard Java | StAX pour le XML, `CRC32`, `ReentrantReadWriteLock`, `System.Logger` |
| ✅ | Jackson pour le JSON | seule dépendance du moteur (`ObjectNode`) |
| ✅ | Spring Web pour l'API | mode `serve` (actuator pour l'instant). **Aucun import Spring dans `engine`**, vérifié par `EngineIsolationTest` |
| ✅ | JUnit 5 / AssertJ | 71 tests, `@TempDir` |
| ❌ | bases existantes (H2, SQLite, RocksDB, MapDB, Redis, MongoDB…) | aucune |
| ❌ | Spring Data / JPA / Hibernate | aucun |
| ❌ | bibliothèques qui stockent, indexent ou interrogent à notre place (Lucene, Chronicle Map, Parquet, Arrow…) | aucune |
| ❌ | un `TreeMap` en mémoire comme seul index | l'index est un **fichier trié** lu par dichotomie ; la map (memtable) n'est qu'un cache du journal |

Les seules dépendances sont `spring-boot-starter-web`, `spring-boot-starter-actuator` et `spring-boot-starter-test`
(tests). Le format de fichier, le parsing des lignes, le CRC, la reprise après crash, la compaction, le moteur de filtres,
le verrouillage, la mesure, le format des index, la recherche dichotomique, la fusion des journaux et le planificateur
sont écrits à la main.

## Structure

```
src/main/java/fr/enseirb/docdb/
├── DocDbApplication.java     point d'entrée : « serve » → Spring Boot, sinon → CLI (sans contexte Spring)
├── engine/                   le moteur (JDK + Jackson, aucun import Spring)
│   ├── DocumentStore         l'interface : insert, insertMany, findById, find, update, replace, delete, compact, stats,
│   │                         createIndex, dropIndex, indexes, reindex, checkpoint
│   ├── FileDocumentStore     une collection = un fichier JSON Lines en ajout seul + ses index
│   ├── Database              DATA_DIR → collections/<nom>/data.jsonl
│   ├── Filter                filtres façon MongoDB, évalués à la main
│   ├── QueryStats, FindOptions, IndexInfo, WriteStats, Result, CompactionReport, CollectionStats, StoreOptions, exceptions
│   ├── storage/              le format sur disque
│   │   ├── AppendLog         écriture en ajout seul (append → offset), fsync, réparation de la fin, remplacement atomique
│   │   ├── RecordCodec       ligne JSON ⇄ LogRecord, CRC32
│   │   ├── LogScanner        découpe en lignes par blocs de 64 Ko, avec l'offset de chaque ligne
│   │   └── CountingInputStream  compte les octets réellement lus
│   ├── index/                les index (étape 2)
│   │   ├── IndexKey          clé normalisée de 16 octets (ordre des octets = ordre des valeurs)
│   │   ├── IndexEntry        une entrée de 32 octets : clé | offset | longueur | flags
│   │   ├── SortedIndexFile   le fichier trié <champ>.idx : en-tête 64 o, dichotomie sur disque, écriture atomique
│   │   ├── IndexLog          le journal <champ>.idx.log, par groupes terminés par une marque
│   │   ├── Index             fichier trié + memtable + offsets morts + journal, fusion
│   │   └── IndexManager      les index d'une collection : meta.json, rattrapage, reconstruction, unicité
│   ├── query/QueryPlanner    choix IXSCAN / COLLSCAN par estimation de cardinalité et de coût
│   └── partition/            (étape 3)
├── cli/DocDbCli              les commandes
├── bench/                    PostsXmlLoader (StAX → insertMany), PostsXmlGenerator (Posts.xml synthétique),
│                             JsonLoader (tableau JSON ou JSON Lines, MongoDB Extended JSON)
├── cluster/                  (réplication, plus tard)
└── api/                      (API REST, plus tard)
bench/step1.sh                script du bench de l'étape 1 (sans index)
bench/step2.sh                script du bench de l'étape 2 (avec et sans index, coût des écritures)
```

## Build et tests

Prérequis : JDK 21 (le wrapper télécharge Maven tout seul).

```bash
./mvnw verify          # compile, lance les 71 tests, produit target/docdb.jar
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
| `get <collection> <id>` | lit un document par `_id`, par l'index primaire |
| `find <collection> '<filtre json>' [--limit N]` | renvoie les documents qui correspondent au filtre (`{}` ou rien = tous) ; le planificateur choisit IXSCAN ou COLLSCAN |
| `update <collection> <id> '<patch json>'` | fusionne des champs (`$set`, notation pointée acceptée) |
| `replace <collection> <id> '<json>'` | remplace le document entier |
| `delete <collection> <id>` | supprime un document (tombstone) |
| `load <collection> <fichier>` | charge un dump Stack Exchange (`Posts.xml`) ou un `.json` (tableau ou JSON Lines, par exemple `test_data/books.json`), par lots de 1000 |
| `compact <collection>` | réécrit le fichier sans les lignes mortes, puis reconstruit les index |
| `stats <collection>` | documents vivants, lignes totales, lignes mortes, taille du fichier, index |
| `create-index <collection> <champ> [--unique]` | crée l'index `<champ>.idx` (notation pointée acceptée) |
| `drop-index <collection> <champ>` | supprime un index secondaire |
| `indexes <collection>` | liste les index : entrées, journal, taille, unique, multikey |
| `reindex <collection>` | reconstruit tous les index depuis `data.jsonl` |
| `gen-posts <chemin/Posts.xml> [--rows N]` | *(en plus)* génère un `Posts.xml` synthétique, 59 000 lignes par défaut |
| `serve` | démarre Spring Boot (port 8080 ou `$PORT`, `GET /actuator/health`) |

Options :

| Option | Effet |
|---|---|
| `--fsync always\|batch` | durabilité des écritures (défaut `always`) |
| `--limit N` | nombre maximum de résultats (`find`) |
| `--collscan` | force le parcours complet, sans index (`get`, `find`) : la mesure « sans index » |
| `--hint <champ>` | force l'index de ce champ (`get`, `find`), même si le planificateur ne l'aurait pas choisi |
| `--explain` | affiche le plan d'exécution au lieu des documents (`get`, `find`) |
| `--quiet` | n'affiche que la ligne de mesure (`get`, `find`) |
| `--unique` | index unique (`create-index`) |

Codes de sortie : `0` OK, `1` erreur (doublon, violation d'index unique, JSON invalide…), `2` mauvaise utilisation.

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
[IXSCAN] index=_id returned=1 bytesRead=1056 docsExamined=1 filesOpened=2 keysExamined=1 time=14.130ms
```

Avec `--collscan`, la même lecture parcourt tout le fichier, comme à l'étape 1 :
`[COLLSCAN] returned=1 bytesRead=63326713 docsExamined=59000 filesOpened=1 time=290.531ms`.

Les écritures affichent `[WRITE] time=…ms`, `stats` affiche `[STATS]`, `compact` affiche `[COMPACT]`, `create-index`
affiche `[INDEX]`, `reindex` affiche `[REINDEX]` et `load` affiche `[LOAD] … dataBytes=… indexBytes=…` (octets écrits).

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
  elles restent en COLLSCAN. **Étape 2 : cette table est remplacée par l'index primaire `_id.idx`**, qui garde l'offset
  de la dernière ligne de chaque `_id` (tombstones compris), sur disque.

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

`AppendLog.append` renvoie **l'offset** de la ligne écrite et `appendAll` renvoie l'offset de chacune : c'est ce que
gardent les index de l'étape 2.

### Compaction

1. passe 1 : on note l'offset de la dernière ligne de chaque `_id` ;
2. passe 2 : on recopie **octet pour octet** les lignes des documents vivants (le CRC reste valide, rien n'est
   re-sérialisé) dans `data.jsonl.compact.tmp` ;
3. `force()` du fichier temporaire, puis `Files.move(tmp, data.jsonl, ATOMIC_MOVE)`, puis `fsync` du répertoire quand le
   système le permet.

Si on crashe avant le renommage, `data.jsonl` est intact et le temporaire est supprimé à la réouverture. Si on crashe
après, le nouveau fichier est complet. On ne voit donc jamais un état intermédiaire. Les versions `_v` des documents sont
conservées. Les offsets changent : les fichiers d'index sont supprimés avant le renommage, puis reconstruits (ou à la
réouverture après un crash).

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

### COLLSCAN (sans index, ou avec `--collscan`)

À l'étape 1, `findById` et `find` lisaient **tout le fichier** et gardent la dernière version de chaque `_id`. Pour `find`, on ne garde en
mémoire que les `_id` dont la dernière version vérifie le filtre : un `put` qui ne correspond plus, ou un `del`, retire
l'id. La `limit` s'applique **à la fin**, car une ligne plus loin peut toujours remplacer ou supprimer une version déjà
vue. Sans index, on ne peut donc jamais s'arrêter avant la fin du fichier.

### `QueryStats`

Chaque lecture renvoie `Result<T>(value, QueryStats)` :

| Champ | Mesure |
|---|---|
| `plan` | `COLLSCAN` ou `IXSCAN` |
| `index` | index utilisé (IXSCAN) |
| `returned` | documents renvoyés |
| `keysExamined` | entrées d'index lues (IXSCAN) |
| `bytesRead` | octets **réellement lus sur le disque**. `CountingInputStream` est placé directement sur le flux du `FileChannel`, sous tout buffer |
| `docsExamined` | lignes examinées (vérification du CRC puis parsing JSON) |
| `indexBytesRead` | dont octets lus dans les index (planification comprise) |
| `filesOpened` | fichiers lus : `data.jsonl`, plus les fichiers d'index touchés |
| `micros` | durée de la requête (`System.nanoTime`), verrou compris, JVM non comprise |
| `considered` | plans envisagés par le planificateur et leur coût estimé (`--explain`) |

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

## Chargeur JSON (`books.json`)

`JsonLoader` lit un **tableau JSON** (`[ {...}, {...} ]`, comme un export `mongoexport --jsonArray`) ou un document par
ligne (JSON Lines), en streaming (`MappingIterator` de Jackson). Les valeurs **MongoDB Extended JSON** sont converties :
`{"$oid":"53c2…"}` → `"53c2…"`, `{"$date":"2009-04-01T00:00:00.000-0700"}` → la chaîne ISO, `{"$numberLong":"12"}` → `12`.
C'est ce qui permet de charger `test_data/books.json` (431 livres : `title`, `isbn`, `pageCount`, `status`, `authors[]`,
`categories[]`, `publishedDate`), pratique pour les démonstrations d'index unique et multikey.

## Benchmarks – Étape 1

```bash
./mvnw -q -DskipTests package
bench/step1.sh                    # génère bench/Posts.xml (synthétique) s'il est absent
bench/step1.sh ~/dl/Posts.xml     # ou le vrai dump
```

Le script recrée la collection `posts` dans `DATA_DIR` (défaut `./data-bench`), lance `get posts 42`,
`find posts '{"OwnerUserId":41}'` et `find posts '{"Score":{"$gt":100}}'` (`REPEAT=3` fois chacune), puis affiche les
lignes du tableau ci-dessous. Depuis l'étape 2, il passe `--collscan` pour mesurer toujours le parcours complet.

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

## Étape 2 : index

### Les fichiers d'une collection

```
collections/posts/
├── data.jsonl            les documents (source de vérité)
├── meta.json             la liste des index secondaires : {"indexes":[{"field":"OwnerUserId","unique":false}]}
├── _id.idx               index primaire, toujours présent
├── _id.idx.log           son journal
├── OwnerUserId.idx       index secondaire : fichier trié
└── OwnerUserId.idx.log   son journal
```

### Le fichier trié `<champ>.idx`

```
[en-tête 64 o] "DDBIDX01" | champ (32 o) | type de clé | unique | multikey | réservé | nb d'entrées (8 o) | couverture (8 o)
[entrée 32 o]  clé normalisée (16 o) | offset dans data.jsonl (8 o) | longueur de la ligne (4 o) | flags (4 o)
[entrée 32 o]  ...                                                   ← triées par (clé, offset)
```

Les entrées ont une taille fixe : l'entrée `i` est à l'octet `64 + 32·i`. La recherche est une **dichotomie directement
sur le fichier** avec `FileChannel.read(buffer, position)`, sans charger l'index : environ log2(59 000) ≈ 16 lectures
de 32 octets, puis la lecture de la ligne pointée. Une plage (`Score > 100`) fait deux dichotomies (bornes basse et
haute), puis lit les entrées entre les deux, par blocs. La **couverture** dit jusqu'à quel offset de `data.jsonl`
l'index est à jour : elle sert à la reprise après crash.

### La clé normalisée (16 octets)

L'ordre des octets (comparaison non signée) doit être l'ordre des valeurs.

| Octet 0 (type) | Octets 1 à 15 |
|---|---|
| `0x05` null ou champ absent | zéros |
| `0x10` nombre | le `double` IEEE 754 en big-endian, **bit de signe inversé** pour un positif, **tous les bits inversés** pour un négatif. Ainsi `-41 < -1 < 0 < 2.5 < 41` octet par octet, et `41 == 41.0` ont la même clé |
| `0x20` chaîne | les 15 premiers octets UTF-8 (préfixe tronqué), complétés par des zéros |
| `0x40` booléen | 0 ou 1 |

Une clé est **exacte** si deux valeurs de même clé sont forcément égales. Ce n'est pas le cas d'une chaîne de plus de
15 octets ni d'un entier au-delà de 2⁵³ (flag `TRUNCATED`). Dans tous les cas, **le document pointé est relu et le filtre
complet réévalué** : une clé tronquée ou une entrée en trop coûte une lecture, mais ne donne jamais de faux résultat.

### Tenir l'index à jour : un petit LSM

Réécrire un fichier trié à chaque écriture serait trop lent. Chaque ligne écrite dans `data.jsonl` produit, dans le
journal de chaque index, un **groupe** d'entrées de 32 octets :

```
DEAD  ancienOffset        l'ancienne version du document n'est plus courante (update, replace, delete)
LIVE  clé → offset        les nouvelles clés (une par élément pour un tableau, aucune pour un delete)
MARK  offset, longueur    fin du groupe : l'index est à jour jusqu'à la fin de cette ligne
```

| Écriture | Effet sur un index secondaire |
|---|---|
| insert | `LIVE (valeur, offset)` |
| update qui change le champ indexé | `DEAD` de l'ancienne ligne + `LIVE` de la nouvelle valeur |
| update qui ne change pas le champ | `DEAD` de l'ancienne ligne + `LIVE` de la même valeur à un nouvel offset |
| delete | `DEAD` de l'ancienne ligne |
| compaction | fichiers d'index supprimés puis reconstruits (les offsets changent) |

Les entrées `LIVE` vont aussi dans le **memtable** (`ConcurrentSkipListSet` trié par clé, puis offset) ; les `DEAD` qui
visent le fichier trié vont dans un ensemble d'**offsets morts**. Une lecture fusionne **fichier trié − offsets morts
+ memtable**. Quand le journal dépasse **10 000 entrées**, on **fusionne** : nouveau fichier trié écrit à côté, `force`,
`rename` atomique, journal vidé. Après `load`, `create-index` et `reindex`, les journaux sont fusionnés (`checkpoint`).

**Le fichier et le journal sont la source de vérité, le memtable n'est qu'un cache** : à l'ouverture, on relit le journal
groupe par groupe pour le reconstruire.

### Reprise après crash

`data.jsonl` reste la source de vérité : la ligne est écrite (et `force`) avant les journaux d'index, qui ne sont pas
`fsync` à chaque écriture. À l'ouverture :

- un groupe sans `MARK` (crash au milieu) ou une entrée incohérente (offset hors du fichier, type inconnu, octets nuls)
  arrête la relecture et la fin du journal est tronquée ;
- tous les index ont la même couverture mais `data.jsonl` est plus long → on **rejoue seulement la fin** de `data.jsonl` ;
- un index absent, corrompu (magic, taille) ou décalé par rapport aux autres → **reconstruction** de tous les index en un
  parcours de `data.jsonl` (c'est aussi la commande `reindex`) ;
- un groupe déjà présent dans le fichier trié (crash entre la fusion et le vidage du journal) est ignoré grâce à la
  couverture ;
- si un index pointe vers une ligne illisible (CRC faux), la requête **repasse en COLLSCAN** (même résultat qu'à
  l'étape 1) et un avertissement conseille `reindex`.

### L'index primaire `_id`

Toujours présent, il garde **une entrée par `_id`, y compris pour un document supprimé** (flag `TOMBSTONE`). Il remplace
la table des versions de l'étape 1 : refuser un doublon, calculer `_v` et trouver la version à modifier se font par une
dichotomie, sans relire le fichier. Conséquence visible : **le premier `insert` d'une commande CLI ne relit plus tout le
fichier** (19 ms au lieu d'environ 0,4 s sur 63 Mo).

### Le planificateur et `explain`

1. Pour chaque champ indexé du filtre, les conditions deviennent des **plages de clés** : égalité → une clé, `$in` →
   plusieurs clés, `$gt/$gte/$lt/$lte` → une plage. Les conditions d'un même champ sont intersectées
   (`{"$gte":10,"$lt":20}` → `[10, 20[`), sauf sur un index **multikey** (deux conditions peuvent être vraies sur deux
   éléments différents du tableau, comme dans MongoDB). `$ne` et l'égalité à un objet ou un tableau n'utilisent pas d'index.
2. Il **estime le nombre de clés** par deux dichotomies par plage : c'est la statistique de cardinalité, exacte et à jour,
   sans `meta.json` à maintenir.
3. Il compare les **coûts en octets** : IXSCAN ≈ clés × 32 o + documents × 2 × taille moyenne d'un document (une lecture
   par offset coûte plus qu'une lecture séquentielle) ; COLLSCAN = taille de `data.jsonl`. Il prend le plus sélectif des
   index, et **renonce à l'index au-delà d'environ la moitié de la collection**. `--hint` force un index, `--collscan` le
   parcours complet.

Les lignes pointées sont lues **dans l'ordre des offsets** (lectures disque dans l'ordre du fichier) : les résultats sont
donc dans le même ordre qu'un COLLSCAN, et `--limit` permet de s'arrêter tôt.

```
$ docdb find posts '{"OwnerUserId":41}' --explain
{
  "plan" : "IXSCAN",
  "index" : "OwnerUserId",
  "returned" : 51,
  "keysExamined" : 51,
  "docsExamined" : 51,
  "bytesRead" : 62747,
  "indexBytesRead" : 2656,
  "dataBytesRead" : 60091,
  "filesOpened" : 2,
  "ms" : 24.475,
  "considered" : [ "IXSCAN OwnerUserId : ≈ 51 clés, coût ≈ 111078 o", "COLLSCAN : coût = 63326713 o" ]
}
[IXSCAN] index=OwnerUserId returned=51 bytesRead=62747 docsExamined=51 filesOpened=2 keysExamined=51 time=24.475ms
```

`indexBytesRead` (2 656 o) = les deux dichotomies du planificateur (~2 × 16 lectures de 32 o) + les 51 entrées lues.

### Index unique et multikey

- **Unique** (`--unique`) : un doublon est refusé avant toute écriture, à l'insert, à l'update, dans un lot
  (`insertMany`), et à la création de l'index s'il existe déjà des doublons (`DuplicateKeyException`, futur HTTP 409).
  Un document sans le champ n'est pas contraint (comme un index unique *sparse*). Sur `books.json`,
  `create-index books isbn --unique` est refusé : les livres 18 et 20 ont le même ISBN.
- **Multikey** : un tableau donne une entrée par élément distinct, par exemple `categories` ou `Tags` :
  `find books '{"categories":"Java"}'` est un IXSCAN.

## Essayer l'étape 2 à la main

Une fois le jar construit (`./mvnw verify`), dans un terminal ouvert à la racine du dépôt :

```bash
docdb() { java -jar target/docdb.jar "$@"; }        # raccourci pour ce terminal
export DATA_DIR=./data/demo2 && rm -rf data/demo2   # base vide pour essayer (data/ est ignoré par git)
```

Dans la ligne de mesure affichée après chaque lecture, regarder :

- le **plan** : `[COLLSCAN]` (tout le fichier) ou `[IXSCAN] index=…` (par un index) ;
- **`bytesRead`** et **`docsExamined`**, exacts et reproductibles : ce sont eux qu'il faut comparer, plutôt que `time` ;
- **`keysExamined`**, qui n'apparaît qu'avec un index.

### Sur les 59 000 posts

```bash
docdb load posts bench/Posts.xml | tail -1     # ≈ 2 s ; l'index _id.idx est créé tout seul

# l'index _id
docdb get posts 42 --collscan --quiet          # sans index : bytesRead=63326713, docsExamined=59000
docdb get posts 42 --quiet                     # avec index : bytesRead≈1056,     docsExamined=1

# créer un index secondaire et comparer
docdb find posts '{"OwnerUserId":41}' --quiet  # COLLSCAN, 63 Mo lus
docdb create-index posts OwnerUserId
docdb find posts '{"OwnerUserId":41}' --explain   # IXSCAN, ≈ 62 Ko lus, 51 documents examinés
ls data/demo2/collections/posts                # OwnerUserId.idx et OwnerUserId.idx.log sont apparus

# une plage, et le planificateur
docdb create-index posts Score
docdb find posts '{"Score":{"$gt":100}}' --quiet               # IXSCAN, 126 résultats
docdb find posts '{"Score":{"$gte":0}}' --quiet                # le planificateur garde le COLLSCAN (92 % des posts)
docdb find posts '{"Score":{"$gte":0}}' --hint Score --quiet   # index forcé : aucun gain

# l'index suit les écritures (le post 331 appartient à l'utilisateur 41)
docdb update posts 331 '{"OwnerUserId":999999}'
docdb find posts '{"OwnerUserId":41}' --quiet       # returned=50 au lieu de 51
docdb find posts '{"OwnerUserId":999999}' --quiet   # returned=1
docdb indexes posts                                  # logEntries : le journal de chaque index a grandi

# réparation automatique
rm data/demo2/collections/posts/Score.idx
docdb find posts '{"Score":{"$gt":100}}' --quiet    # WARNING « index à reconstruire », puis IXSCAN
```

### Sur `books.json`

```bash
docdb load books test_data/books.json | tail -1
docdb create-index books isbn --unique          # refusé : les livres 18 et 20 ont le même ISBN (c'est le bon comportement)
docdb create-index books categories             # champ tableau : index multikey
docdb find books '{"categories":"Java"}' --explain
docdb find books '{"pageCount":{"$gt":800}}'    # pas encore d'index sur pageCount : COLLSCAN
docdb create-index books pageCount
docdb find books '{"pageCount":{"$gt":800}}' --quiet   # maintenant IXSCAN, 13 résultats
docdb insert books '{"title":"Test","isbn":"1933988673"}'   # accepté : l'index unique a été refusé, isbn n'est pas contraint
```

Pour tout effacer après : `rm -rf data/demo2`.

## Benchmarks – Étape 2

```bash
./mvnw -q -DskipTests package
bench/step2.sh                    # même Posts.xml que l'étape 1 (généré s'il est absent)
```

Le script recharge `posts` dans `DATA_DIR` (défaut `./data-bench`), mesure les requêtes avec `--collscan`, crée les
index `OwnerUserId` et `Score`, mesure à nouveau, puis charge 10 000 documents dans des collections neuves avec 0, 1 et
3 index secondaires. **Conditions** : celles de l'étape 1 (Apple M1, 59 000 posts, `data.jsonl` de 63 326 713 octets).

**Lectures** (meilleur temps sur 3 exécutions, JVM neuve à chaque fois) :

| Requête | Plan | Résultats | Clés examinées | Docs examinés | Octets lus | Temps |
|---|---|---:|---:|---:|---:|---:|
| `get posts 42` | COLLSCAN (`--collscan`) | 1 | 0 | 59 000 | 63 326 713 | 355 ms |
| `get posts 42` | **IXSCAN `_id`** | 1 | 1 | 1 | **1 056** | **14 ms** |
| `OwnerUserId = 41` | COLLSCAN (`--collscan`) | 51 | 0 | 59 000 | 63 326 713 | 407 ms |
| `OwnerUserId = 41` | **IXSCAN `OwnerUserId`** | 51 | 51 | 51 | **62 747** | **13 ms** |
| `Score > 100` | COLLSCAN (`--collscan`) | 126 | 0 | 59 000 | 63 326 713 | 342 ms |
| `Score > 100` | **IXSCAN `Score`** (plage) | 126 | 133 | 126 | **138 122** | **16 ms** |
| `OwnerUserId = 41` et `Score > 50` | IXSCAN `OwnerUserId` (le plus sélectif) | 0 | 51 | 51 | 63 739 | 11 ms |
| `Score >= 0` (92 % des posts) | COLLSCAN (choix du planificateur) | 54 338 | 0 | 59 000 | 63 327 705 | 448 ms |
| `Score >= 0` | IXSCAN `Score` forcé (`--hint`) | 54 338 | 54 338 | 54 338 | 60 043 634 | 493 ms |

**Écritures** : chargement de 10 000 documents (`insertMany` par lots de 1000), médiane de 5 chargements.

| Index | Temps (médiane) | Octets écrits, données | Octets écrits, index | Octets écrits / octet de donnée |
|---|---:|---:|---:|---:|
| `_id` seul | 532 ms | 10 719 982 | 1 120 192 | ×1,10 |
| `_id` + 1 index (`OwnerUserId`) | 480 ms | 10 719 982 | 2 240 256 | ×1,21 |
| `_id` + 3 index (`OwnerUserId`, `Score`, `PostTypeId`) | 613 ms | 10 719 982 | 4 480 512 | ×1,42 |

**Lecture des résultats.**

- **Gain en lecture** : avec un index, une requête ne lit plus que les entrées de la plage et les lignes trouvées.
  `get 42` passe de 63 Mo à 1 Ko (dichotomie de ~16 × 32 o, puis une ligne) et de 355 ms à 14 ms. `OwnerUserId = 41`
  lit 62 Ko au lieu de 63 Mo : `docsExamined` = `returned`, le coût suit la **sélectivité** et plus la taille de la collection.
- `Score > 100` examine 133 clés pour 126 résultats : les 7 entrées `Score == 100` sont lues dans l'index mais écartées
  sans relire le document (borne exclusive sur une clé exacte).
- **Un index n'est pas toujours meilleur** : pour `Score >= 0` (92 % des posts), le planificateur choisit le COLLSCAN.
  Forcer l'index (`--hint`) lit presque autant d'octets (60 Mo au lieu de 63 Mo), mais ligne par ligne, et lit en plus
  54 338 entrées d'index : aucun gain, le temps est du même ordre (de 450 à 630 ms selon les exécutions, dans un sens
  comme dans l'autre).
- **Perte en écriture** : chaque index ajoute des octets écrits (journal + fusions), de façon **exacte et
  reproductible** : ×1,10 avec `_id` seul, ×1,42 avec 3 index secondaires. Le temps, lui, varie d'environ ±20 % d'une
  exécution à l'autre sur 10 000 documents (JVM neuve, `fsync` du SSD) : il ne permet pas de départager 1 et 3 index à
  cette échelle. L'écart le plus net est celui de l'index primaire : le chargement des 59 000 posts passe de 0,89 s à
  l'étape 1 (table des versions en mémoire) à environ 1,8 à 2,5 s (une dichotomie dans `_id.idx` par document pour
  refuser les doublons). Créer un index sur les 59 000 posts prend environ 0,5 à 0,8 s (un parcours, un tri, une écriture).

## Tests

`./mvnw verify` lance 71 tests (JUnit 5 + AssertJ, `@TempDir`) :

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

Étape 2 (`IndexTest`, `IndexKeyTest`, `JsonLoaderTest`, `DocDbCliTest.indexCommandsAndExplain`) :

| Exigence | Test |
|---|---|
| mêmes résultats avec et sans index sur 100 requêtes aléatoires (test de propriété), après écritures, réouverture, fusion et compaction ; chaque requête indexable est aussi rejouée avec l'index forcé | `indexedAndCollscanResultsAreIdenticalOnRandomQueries` |
| update du champ indexé : l'ancienne valeur ne renvoie plus le document | `updatingTheIndexedFieldMovesTheDocumentInTheIndex` |
| delete : le document n'est plus trouvé par l'index | `deletedDocumentIsNoLongerFoundThroughTheIndex` |
| index unique : doublon refusé (insert, update, lot, création sur des doublons existants) | `uniqueIndexRefusesDuplicates`, `uniqueIndexCannotBeCreatedOverExistingDuplicates` |
| suppression du fichier d'index puis `reindex` (ou réouverture) : résultats identiques | `deletingTheIndexFileThenReindexGivesTheSameResults` |
| `explain` : IXSCAN avec index, COLLSCAN sans ; octets et documents examinés | `explainReportsIxscanWithAnIndexAndCollscanWithout` |
| planificateur : index le plus sélectif, COLLSCAN si l'index est inutile, `--hint` | `plannerPicksTheMostSelectiveIndexAndAvoidsUselessOnes` |
| crash : index en retard sur `data.jsonl`, journal tronqué ou incohérent, en-tête détruit, ligne pointée corrompue | `indexBehindTheDataIsCaughtUpFromDataJsonl`, `tornOrInconsistentIndexFilesAreRepaired`, `indexPointingToACorruptLineFallsBackToCollscan` |
| clé normalisée : ordre des nombres, chaînes tronquées, types séparés, multikey | `IndexKeyTest` (5 tests), `multikeyIndexOnArraysDoesNotIntersectBounds`, `idsSharingALongPrefixAreStillFoundExactly` |
| chargeur JSON (tableau, JSON Lines, Extended JSON) | `JsonLoaderTest` (3 tests) |

## Limites connues

- **Clé tronquée à 15 octets** : des chaînes qui partagent leurs 15 premiers octets ont la même clé. Les 32 ObjectId de
  `books.json` (`53c2ae8528d75d5…`) obligent `get` à relire 32 documents. Un B-Tree stockerait la clé complète.
- **Fusion à un seul niveau** : chaque fusion réécrit tout le fichier trié, d'où les 16 Mo écrits par l'index `_id`
  pendant le chargement de 59 000 posts (un vrai LSM a plusieurs niveaux).
- La **reconstruction** et la création d'un index trient toutes les entrées en mémoire (59 000 × 32 o, sans problème ici).
- Pas d'index composé ni partiel ; un index devenu multikey le reste. Le planificateur ne compte pas les offsets morts
  dans ses estimations.
- **Un seul processus écrivain** par collection : le verrou est en mémoire, rien n'empêche deux processus d'écrire dans le
  même fichier en même temps (pas de `FileLock`).
- **La compaction supprime les tombstones** : si un id supprimé est réinséré après une compaction, son `_v` repart de 1.
  Il faudra garder les tombstones assez longtemps pour la réplication.
- Une **ligne corrompue** est ignorée : si c'était la dernière version d'un document, on lit la version précédente (ou
  rien). Une compaction supprime définitivement les lignes corrompues.
- `find` garde en mémoire les documents qui correspondent (pas les autres). `compact` garde une entrée par `_id`.
- Filtres : pas de `$or`, `$and` explicite, `$nin`, `$exists`, `$regex`, ni de tri ou de projection. Update : seulement
  `$set`.
- Le temps affiché mesure la requête dans une JVM **froide** (une JVM par commande CLI). `bytesRead`, `docsExamined`,
  `keysExamined` et les octets écrits sont exacts et reproductibles, ce sont les métriques à comparer.
- Les mesures du tableau viennent d'un `Posts.xml` **synthétique**. La ligne « vrai dump » reste à remplir.

## Suite

- **Étape 3 – partitionnement** : `engine/partition`, plusieurs fichiers par collection (`filesOpened`).
- **Réplication / cluster** (`cluster`, résolution de conflits par `_v`), **API REST** (`api`), Docker, Kubernetes.
