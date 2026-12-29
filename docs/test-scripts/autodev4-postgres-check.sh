#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")/../.."
if ! command -v initdb >/dev/null && command -v brew >/dev/null; then
  export PATH="$(brew --prefix postgresql@17)/bin:$PATH"
fi
if [[ -z "${ANDROID_HOME:-}" && -d "$HOME/Library/Android/sdk" ]]; then
  export ANDROID_HOME="$HOME/Library/Android/sdk"
fi
if [[ $# -eq 0 ]]; then
  set -- :storage-postgres:test :storage-sqlite:test :durable:jvmTest :host:jvmTest :gateway:test :worker:test
fi
command -v initdb >/dev/null

pg=$(mktemp -d "${TMPDIR:-/tmp}/autodev-check-pg.XXXXXXXX")
port=$(python3 -c 'import socket; s=socket.socket();s.bind(("127.0.0.1",0));print(s.getsockname()[1])')
trap 'pg_ctl -D "$pg/data" -m fast -w stop >/dev/null 2>&1 || true; python3 -c "import shutil,sys;shutil.rmtree(sys.argv[1])" "$pg"' EXIT
initdb --no-locale --encoding=UTF8 -D "$pg/data" -A trust -U autodev >"$pg/initdb.log"
pg_ctl -D "$pg/data" -l "$pg/postgres.log" -o "-h 127.0.0.1 -p $port -k $pg" -w start
createdb -U autodev -h 127.0.0.1 -p "$port" autodev
export AUTODEV_POSTGRES_URL="jdbc:postgresql://127.0.0.1:$port/autodev?user=autodev"
psql -U autodev -h 127.0.0.1 -p "$port" -d autodev -Atc 'SELECT version();'
./gradlew --console=plain --max-workers=4 --continue "$@"
psql -U autodev -h 127.0.0.1 -p "$port" -d autodev -Atc 'SELECT (select count(*) from submissions), (select count(*) from receipts), (select count(*) from documents);'
