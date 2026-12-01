#!/usr/bin/env bash
# Bench de l'étape 2 : les mêmes requêtes sans index (COLLSCAN forcé) puis avec index (IXSCAN),
# et le coût des index à l'écriture (chargement de 10 000 documents avec 0, 1 et 3 index secondaires).
#
# Usage : bench/step2.sh [chemin/Posts.xml]
#   - sans argument : génère bench/Posts.xml (59 000 posts synthétiques, graine fixe) s'il n'existe pas.
#   - DATA_DIR      : répertoire de données du bench (défaut ./data-bench). Les collections "posts" et "ins" y sont recréées.
#   - REPEAT        : nombre d'exécutions de chaque mesure (défaut 3). Les tableaux gardent le meilleur temps.
#   - ROWS_INSERT   : nombre de documents du test d'écriture (défaut 10000).
#   - REPEAT_INSERT : nombre de chargements par configuration (défaut 5), la médiane est gardée.
#
# À la fin, le script affiche les tableaux "Benchmarks – Étape 2" à coller dans le README.
set -euo pipefail

cd "$(dirname "$0")/.."
JAR=target/docdb.jar
POSTS="${1:-bench/Posts.xml}"
REPEAT="${REPEAT:-3}"
ROWS_INSERT="${ROWS_INSERT:-10000}"
REPEAT_INSERT="${REPEAT_INSERT:-5}"
export DATA_DIR="${DATA_DIR:-./data-bench}"

docdb() { java -jar "$JAR" "$@"; }

if [[ ! -f "$JAR" ]]; then
  echo "== build ($JAR absent)"
  ./mvnw -q -DskipTests package
fi
if [[ ! -f "$POSTS" ]]; then
  if [[ $# -gt 0 ]]; then
    echo "Fichier introuvable : $POSTS" >&2
    exit 1
  fi
  echo "== gen-posts $POSTS"
  docdb gen-posts "$POSTS"
fi

echo "== load posts $POSTS (DATA_DIR=$DATA_DIR)"
rm -rf "$DATA_DIR/collections/posts"
docdb load posts "$POSTS" | grep '^\[LOAD\]'

# field "<ligne de mesure>" <nom> : valeur d'un champ "nom=valeur" de la ligne
field() { sed -nE "s/.* $2=([^ ]+).*/\1/p" <<<"$1"; }

# better <a> <b> : vrai si a < b (ou si b est vide)
better() { [[ -z "$2" ]] || awk -v a="$1" -v b="$2" 'BEGIN { exit !(a < b) }'; }

QUERIES=()
# measure "<libellé>" <commande docdb…> : REPEAT exécutions, garde le meilleur temps
measure() {
  local label="$1"; shift
  local best="" line="" t
  echo
  echo "== $label"
  for ((i = 1; i <= REPEAT; i++)); do
    line="$(docdb "$@" --quiet | tail -n 1)"
    echo "   $line"
    t="$(field "$line" time)"
    t="${t%ms}"
    if better "$t" "$best"; then best="$t"; fi
  done
  local plan index keys
  plan="$(sed -E 's/^\[([A-Z]+)\].*/\1/' <<<"$line")"
  index="$(field "$line" index)"
  keys="$(field "$line" keysExamined)"
  QUERIES+=("| $label | $plan${index:+ $index} | $(field "$line" returned) | ${keys:-0} | $(field "$line" docsExamined) | $(field "$line" bytesRead) | $best ms |")
}

measure "get posts 42, sans index"           get  posts 42 --collscan
measure "get posts 42, index _id"            get  posts 42
measure "OwnerUserId = 41, sans index"       find posts '{"OwnerUserId":41}' --collscan
measure "Score > 100, sans index"            find posts '{"Score":{"$gt":100}}' --collscan

echo
echo "== create-index posts OwnerUserId, Score"
docdb create-index posts OwnerUserId | grep '^\[INDEX\]'
docdb create-index posts Score | grep '^\[INDEX\]'

measure "OwnerUserId = 41, index"            find posts '{"OwnerUserId":41}'
measure "Score > 100, index (plage)"         find posts '{"Score":{"$gt":100}}'
measure "OwnerUserId = 41 et Score > 50"     find posts '{"OwnerUserId":41,"Score":{"$gt":50}}'
measure "Score >= 0, planificateur"          find posts '{"Score":{"$gte":0}}'
measure "Score >= 0, index forcé (--hint)"   find posts '{"Score":{"$gte":0}}' --hint Score

echo
echo "== Coût à l'écriture : load de $ROWS_INSERT documents"
INSERT_XML="bench/Posts-$ROWS_INSERT.xml"
if [[ ! -f "$INSERT_XML" ]]; then
  docdb gen-posts "$INSERT_XML" --rows "$ROWS_INSERT" >/dev/null
fi
INSERTS=()
BASE_TIME=""
BASE_BYTES=""
# insert_bench "<libellé>" <champ indexé>… : collection neuve, index créés, puis load du fichier.
# Le temps varie d'une exécution à l'autre (JVM neuve, fsync) : on garde la médiane. Les octets écrits
# (données + journaux et fusions des index) sont exacts et identiques à chaque exécution.
insert_bench() {
  local label="$1"; shift
  local times=() line t data index median
  for ((i = 1; i <= REPEAT_INSERT; i++)); do
    rm -rf "$DATA_DIR/collections/ins"
    for f in "$@"; do docdb create-index ins "$f" >/dev/null; done
    line="$(docdb load ins "$INSERT_XML" | grep '^\[LOAD\]')"
    t="$(sed -nE 's/^\[LOAD\] rows=[0-9]+ time=([0-9.]+)ms.*/\1/p' <<<"$line")"
    data="$(field "$line" dataBytes)"
    index="$(field "$line" indexBytes)"
    echo "   $label : $t ms, data $data o, index $index o"
    times+=("$t")
  done
  median="$(printf '%s\n' "${times[@]}" | sort -g | awk '{ v[NR] = $1 } END { print v[int((NR + 1) / 2)] }')"
  [[ -n "$BASE_TIME" ]] || BASE_TIME="$median"
  INSERTS+=("$(awk -v l="$label" -v t="$median" -v n="$ROWS_INSERT" -v b="$BASE_TIME" -v d="$data" -v x="$index" \
    'BEGIN { printf "| %s | %.0f ms (x%.2f) | %.0f docs/s | %d | %d | x%.2f |", l, t, t / b, n / (t / 1000), d, x, (d + x) / d }')")
}
insert_bench "0 index secondaire (_id seul)"
insert_bench "1 index (OwnerUserId)" OwnerUserId
insert_bench "3 index (OwnerUserId, Score, PostTypeId)" OwnerUserId Score PostTypeId
rm -rf "$DATA_DIR/collections/ins"

echo
echo "== Lectures (meilleur temps sur $REPEAT exécutions, JVM neuve à chaque fois)"
echo "| Requête | Plan | Résultats | Clés examinées | Docs examinés | Octets lus | Temps |"
echo "|---|---|---:|---:|---:|---:|---:|"
printf '%s\n' "${QUERIES[@]}"
echo
echo "== Écritures ($ROWS_INSERT documents, insertMany par lots de 1000, médiane sur $REPEAT_INSERT chargements)"
echo "| Index | Temps (médiane) | Débit | Octets écrits, données | Octets écrits, index | Octets écrits / octet de donnée |"
echo "|---|---:|---:|---:|---:|---:|"
printf '%s\n' "${INSERTS[@]}"
