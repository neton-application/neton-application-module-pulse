#!/usr/bin/env bash
# Exercise the service SQL against temporary PostgreSQL tables only.
set -euo pipefail
cd "$(dirname "$0")/.."
source_file=src/commonMain/kotlin/logic/PulseConnectionLogic.kt
query=$(sed -n '/const val EXPIRE_HISTORY = """/,/^        """/p' "$source_file" | sed '1d;$d')
[[ "$query" == *'UPDATE pulse_client_connections'* ]]
psql -X -v ON_ERROR_STOP=1 -v cutoff=400000 -v now=1000000 <<SQL
BEGIN;
CREATE TEMP TABLE pulse_client_connections (
 id bigint PRIMARY KEY, last_heartbeat_at bigint NOT NULL,
 disconnected_at bigint, disconnect_reason text
) ON COMMIT DROP;
INSERT INTO pulse_client_connections SELECT i,1,NULL,NULL FROM generate_series(1,257) AS i;
INSERT INTO pulse_client_connections VALUES
 (258,400000,NULL,NULL),(259,999999,NULL,NULL),(260,1,10,'socket_closed');
$query;
DO \$\$ BEGIN
 IF (SELECT count(*) FROM pulse_client_connections WHERE disconnect_reason='heartbeat_expired') <> 256
 THEN RAISE EXCEPTION 'expiry batch size mismatch'; END IF;
END \$\$;
$query;
$query;
DO \$\$ BEGIN
 IF (SELECT count(*) FROM pulse_client_connections WHERE disconnected_at=1000000 AND disconnect_reason='heartbeat_expired') <> 257
 OR (SELECT array_agg(id ORDER BY id) FROM pulse_client_connections WHERE disconnected_at IS NULL) IS DISTINCT FROM ARRAY[258,259]::bigint[]
 OR NOT EXISTS (SELECT FROM pulse_client_connections WHERE id=260 AND disconnected_at=10 AND disconnect_reason='socket_closed')
 THEN RAISE EXCEPTION 'incorrect expiry, boundary, or close reason'; END IF;
END \$\$;
ROLLBACK;
SQL
