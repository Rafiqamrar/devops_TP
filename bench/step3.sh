#!/usr/bin/env bash
# Bench de l'étape 3 : les mêmes requêtes sur une collection d'un seul fichier et sur des collections partitionnées
# (hachage de OwnerUserId en 8 partitions, plage annuelle de CreationDate).
#
# Usage : bench/step3.sh [chemin/Posts.xml]
#   - sans argument : génère bench/Posts.xml (59 000 posts synthétiques, graine fixe) s'il n'existe pas.
#   - DATA_DIR      : répertoire de données (défaut ./data-bench). Les collections posts, posts8 et postsy y sont recréées.
#   - REPEAT        : exécutions de chaque requête dans la même JVM (défaut 5) : on note la 1re (JVM froide) et la meilleure.
#
# À la fin, le script affiche les tableaux "Benchmarks – Étape 3" à coller dans le README.
set -euo pipefail

cd "$(dirname "$0")/.."
JAR=target/docdb.jar
POSTS="${1:-bench/Posts.xml}"
REPEAT="${REPEAT:-5}"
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

# field "<ligne>" <nom> : valeur d'un champ "nom=valeur"
field() { sed -nE "s/.* $2=([^ ]+).*/\1/p" <<<"$1"; }

LOADS=()
load() {   # load <collection> [options de create-collection…]
  local c="$1"; shift
  rm -rf "$DATA_DIR/collections/$c"
  if [[ $# -gt 0 ]]; then docdb create-collection "$c" "$@" >/dev/null; fi
  local line
  line="$(docdb load "$c" "$POSTS" | grep '^\[LOAD\]')"
  echo "== load $c : $line"
  LOADS+=("| \`$c\` | $(field "$line" time) | $(field "$line" dataBytes) | $(field "$line" indexBytes) |")
}

load posts
load posts8 --partition-key OwnerUserId --strategy hash --partitions 8
load postsy --partition-key CreationDate --strategy range --bounds 2011,2012,2013

echo
echo "== répartition"
docdb partitions posts8 | grep -E '"(partition|liveDocs|minDocs|maxDocs|spreadPercent)"' | paste -sd' ' - | sed 's/  */ /g'
docdb partitions postsy | grep -E '"(partition|liveDocs)"' | paste -sd' ' - | sed 's/  */ /g'

QUERIES=()
measure() {   # measure "<libellé>" <collection> <commande docdb…>
  local label="$1"; shift
  local out stats rep parts
  out="$(docdb "$@" --quiet --repeat "$REPEAT")"
  rep="$(grep '^\[REPEAT\]' <<<"$out" || true)"
  stats="$(tail -n 1 <<<"$out")"
  echo "   $stats"
  parts="$(field "$stats" partitions)"
  QUERIES+=("| $label | \`$2\` | $(sed -E 's/^\[([A-Z]+)\].*/\1/' <<<"$stats")$(i="$(field "$stats" index)"; [[ -n "$i" ]] && echo " $i") | ${parts:-1/1} | $(field "$stats" bytesRead) | $(field "$stats" docsExamined) | $(field "$rep" first) | $(field "$rep" best) |")
}

echo
echo "== requêtes (REPEAT=$REPEAT exécutions dans la même JVM)"
measure "OwnerUserId = 41, sans index"       find posts  '{"OwnerUserId":41}'
measure "OwnerUserId = 41, sans index"       find posts8 '{"OwnerUserId":41}'
measure "Score > 100 (pas la clé)"           find posts  '{"Score":{"$gt":100}}'
measure "Score > 100 (pas la clé)"           find posts8 '{"Score":{"$gt":100}}'
measure "CreationDate en 2012"               find posts  '{"CreationDate":{"$gte":"2012","$lt":"2013"}}'
measure "CreationDate en 2012"               find postsy '{"CreationDate":{"$gte":"2012","$lt":"2013"}}'
measure "get 42 (index _id)"                 get  posts  42
measure "get 42 (index global _id)"          get  posts8 42
docdb create-index posts OwnerUserId >/dev/null
docdb create-index posts8 OwnerUserId >/dev/null
measure "OwnerUserId = 41, avec index"       find posts  '{"OwnerUserId":41}'
measure "OwnerUserId = 41, avec index"       find posts8 '{"OwnerUserId":41}'

echo
echo "== Chargement de $POSTS"
echo "| Collection | Temps | Octets écrits, données | Octets écrits, index |"
echo "|---|---:|---:|---:|"
printf '%s\n' "${LOADS[@]}"
echo
echo "== Requêtes (1re exécution : JVM froide ; meilleure des $REPEAT : JVM chaude)"
echo "| Requête | Collection | Plan | Partitions lues | Octets lus | Docs examinés | 1re exécution | À chaud |"
echo "|---|---|---|---:|---:|---:|---:|---:|"
printf '%s\n' "${QUERIES[@]}"
