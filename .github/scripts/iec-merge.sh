#!/usr/bin/env bash
# Merges an official commit into the checked-out branch, keeping this fork's own GitHub files.
# Usage: iec-merge.sh <commit> <what it is, for messages>
set -euo pipefail
commit=$1
name=$2
git config user.name >/dev/null || git config user.name "github-actions[bot]"
git config user.email >/dev/null || git config user.email "41898282+github-actions[bot]@users.noreply.github.com"

git merge --no-commit --no-ff "$commit" || true
git rev-parse -q --verify MERGE_HEAD >/dev/null || { echo "::error::The merge of $name didn't start"; exit 1; }

# The official workflows would run here too, and its issue forms send people to its developer.
for path in .github/workflows .github/scripts .github/ISSUE_TEMPLATE .github/README.md; do
  git rm -rfq --ignore-unmatch -- "$path"
  git checkout -q HEAD -- "$path"
done
# Translation catalogs: take theirs. The build extracts this fork's strings back into them.
git diff --name-only --diff-filter=U -- packages/web/src/locales | while read -r file; do
  git checkout -q --theirs -- "$file"
  git add -- "$file"
done

conflicts=$(git diff --name-only --diff-filter=U)
if [ -n "$conflicts" ]; then
  echo "::error::$name conflicts with this fork's changes in: $(echo "$conflicts" | tr '\n' ' ')"
  exit 1
fi
git commit -qm "merge: official $name [skip ci]"
