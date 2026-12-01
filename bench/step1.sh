#!/usr/bin/env bash
# Bench de l'étape 1 : charge Posts.xml puis mesure trois lectures sans index (COLLSCAN).
#
# Usage : bench/step1.sh [chemin/Posts.xml]
#   - sans argument : génère bench/Posts.xml (59 000 posts synthétiques, graine fixe) s'il n'existe pas.
#   - DATA_DIR      : répertoire de données du bench (défaut ./data-bench). La collection "posts" y est recréée.
#   - REPEAT        : nombre d'exécutions de chaque requête (défaut 3). Le tableau garde le meilleur temps.
#
# À la fin, le script affiche les lignes du tableau "Benchmarks – Étape 1" à coller dans le README.
set -euo pipefail

cd "$(dirname "$0")/.."
JAR=target/docdb.jar
POSTS="${1:-bench/Posts.xml}"
REPEAT="${REPEAT:-3}"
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
docdb load posts "$POSTS"

echo
echo "== stats posts"
docdb stats posts

TABLE=()

# measure "<libellé>" <commande docdb…> : exécute REPEAT fois, affiche chaque ligne de mesure, garde le meilleur temps.
measure() {
  local label="$1"; shift
  local best="" line="" t
  echo
  echo "== $label"
  for ((i = 1; i <= REPEAT; i++)); do
    line="$(docdb "$@" | grep -E '^\[[A-Z]+\] returned=' | tail -n 1)"
    echo "   $line"
    t="$(sed -E 's/.* time=([0-9.]+)ms$/\1/' <<<"$line")"
    if [[ -z "$best" ]] || awk -v a="$t" -v b="$best" 'BEGIN { exit !(a < b) }'; then
      best="$t"
    fi
  done
  # [PLAN] returned=R bytesRead=B docsExamined=D filesOpened=F time=T ms
  TABLE+=("$(sed -E "s/^\[([A-Z]+)\] returned=([0-9]+) bytesRead=([0-9]+) docsExamined=([0-9]+) filesOpened=([0-9]+) time=.*$/| \`$label\` | \1 | \2 | \3 | \4 | $best ms |/" <<<"$line")")
}

# --collscan : depuis l'étape 2, get passe par l'index _id ; on force le parcours complet pour garder la référence
measure "get posts 42"                         get  posts 42 --collscan
measure "find posts '{\"OwnerUserId\":41}'"    find posts '{"OwnerUserId":41}' --collscan
measure "find posts '{\"Score\":{\"\$gt\":100}}'" find posts '{"Score":{"$gt":100}}' --collscan

echo
echo "== Tableau (meilleur temps sur $REPEAT exécutions, JVM neuve à chaque fois)"
echo "| Requête | Plan | Résultats | Octets lus | Docs examinés | Temps |"
echo "|---|---|---:|---:|---:|---:|"
printf '%s\n' "${TABLE[@]}"
