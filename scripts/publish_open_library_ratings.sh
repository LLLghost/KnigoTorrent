#!/usr/bin/env bash
# Called by the official repository's scheduled workflow (or by its owner).
set -euo pipefail
root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT
cd "$work"

tag=ratings-data
curl_opts=(--silent --show-error --fail --location --proto '=https' --proto-redir '=https' --retry 3)
latest="$(curl "${curl_opts[@]}" --head --connect-timeout 20 --max-time 120 \
  -o /dev/null --write-out '%{url_effective}' \
  'https://openlibrary.org/data/ol_dump_ratings_latest.txt.gz')"
if [[ ! "$latest" =~ /ol_dump_ratings_([0-9]{4}-[0-9]{2}-[0-9]{2})\.txt\.gz$ ]]; then
  echo "Could not identify the current official snapshot" >&2
  exit 1
fi
date="${BASH_REMATCH[1]}"
gh release download "$tag" --pattern manifest-v1.json
current="$(python3 - "$date" <<'PY'
import json, sys
from datetime import date
with open('manifest-v1.json') as r:
    manifest=json.load(r)
assert manifest['version']==1
print('yes' if date.fromisoformat(manifest['snapshot']) >= date.fromisoformat(sys.argv[1]) else 'no')
PY
)"
if [[ "$current" == 'yes' ]]; then
  echo "Published ratings data already current."
  exit 0
fi

item="ol_dump_$date"
curl "${curl_opts[@]}" --connect-timeout 20 --max-time 120 "https://archive.org/metadata/$item" -o item.json
python3 - "$date" <<'PY' > expected.sha1
import json, re, sys
files={e.get('name'):e for e in json.load(open('item.json'))['files']}
for kind in ('ratings','works','authors'):
    name=f'ol_dump_{kind}_{sys.argv[1]}.txt.gz'
    sha=files[name]['sha1']
    assert re.fullmatch('[0-9a-f]{40}',sha)
    print(sha,' *'+name,sep='')
PY
pids=()
for kind in ratings works authors; do
  file="ol_dump_${kind}_$date.txt.gz"
  curl "${curl_opts[@]}" --connect-timeout 20 --max-time 2100 \
    "https://archive.org/download/$item/$file" -o "$file" &
  pids+=("$!")
done
for pid in "${pids[@]}"; do wait "$pid"; done
sha1sum -c expected.sha1

asset="open-library-ratings-$date.jsonl.gz"
python3 "$root/scripts/build_open_library_ratings.py" \
  --ratings "ol_dump_ratings_$date.txt.gz" \
  --works "ol_dump_works_$date.txt.gz" \
  --authors "ol_dump_authors_$date.txt.gz" \
  --snapshot "$date" --output "$asset" --report coverage.json
python3 - "$date" "$asset" <<'PY'
import gzip,hashlib,json,os,sys
snapshot,asset=sys.argv[1:]
size=os.path.getsize(asset)
assert 1_000_000 < size <= 60*1024*1024
with gzip.open(asset,'rt',encoding='utf-8') as f:
    assert json.loads(f.readline()) == {'booktorOpenLibraryRatings':1,'snapshot':snapshot}
    assert sum(1 for line in f if line.strip()) >= 100_000
with open(asset,'rb') as f:
    sha=hashlib.file_digest(f,'sha256').hexdigest()
with open('manifest-v1.json','w') as out:
    json.dump(dict(version=1,snapshot=snapshot,asset=asset,sha256=sha,bytes=size),out,separators=(',', ':'))
    out.write('\n')
PY

# On a re-run after an interrupted publication, preserve any matching dated asset already uploaded.
if gh release view "$tag" --json assets --jq '.assets[].name' | grep -Fxq "$asset"; then
  mkdir existing
  gh release download "$tag" --pattern "$asset" --dir existing
  cmp "$asset" "existing/$asset"
else
  gh release upload "$tag" "$asset"
fi
# The new file must be live before clients can discover it.
gh release upload "$tag" manifest-v1.json --clobber
