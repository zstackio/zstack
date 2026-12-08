#!/usr/bin/env bash
set -euo pipefail

repo_root="$(cd "$(dirname "$0")/../../../.." && pwd -P)"
migration="$repo_root/conf/db/upgrade/V5.6.0__schema.sql"
container="zsdataset-uuid-migration-$$"

cleanup() {
    docker rm -f "$container" >/dev/null 2>&1 || true
}
trap cleanup EXIT

docker run --rm -d --network none --name "$container" \
    -e MYSQL_ROOT_PASSWORD=local-test-password mariadb:10.3 >/dev/null

ready=false
for ((attempt = 0; attempt < 30; attempt++)); do
    if docker exec -e MYSQL_PWD=local-test-password "$container" mysql -uroot -e 'SELECT 1' >/dev/null 2>&1; then
        ready=true
        break
    fi
    sleep 1
done
[[ "$ready" == true ]] || { echo 'MariaDB did not become ready' >&2; exit 1; }

mysql() {
    docker exec -i -e MYSQL_PWD=local-test-password "$container" mysql -uroot "$@"
}

apply_dataset_migration() {
    awk '
        /^CREATE TABLE IF NOT EXISTS `zstack`\.`ZsDatasetSpaceRefVO`/ { in_dataset = 1 }
        in_dataset && /^ALTER TABLE `ScsiLunVmInstanceRefVO`/ { exit }
        in_dataset { print }
    ' "$migration" | mysql zstack
}

uuid36='92b90ae6-af52-4325-b92d-c03b540ce7d8'
uuid37="${uuid36}x"

for original_width in 32 36; do
    mysql <<SQL
DROP DATABASE IF EXISTS zstack;
CREATE DATABASE zstack;
CREATE TABLE zstack.AsyncRestVO (requestData LONGTEXT CHARACTER SET utf8, result MEDIUMTEXT CHARACTER SET utf8);
CREATE TABLE zstack.AuditsVO (requestDump MEDIUMTEXT CHARACTER SET utf8, responseDump MEDIUMTEXT CHARACTER SET utf8);
CREATE TABLE zstack.ZsDatasetSpaceRefVO (uuid varchar(32) PRIMARY KEY, appInstanceUuid varchar($original_width) NOT NULL);
CREATE TABLE zstack.ZsDatasetServiceKeyVO (uuid varchar(32) PRIMARY KEY, appInstanceUuid varchar($original_width) NOT NULL);
CREATE TABLE zstack.ZsDatasetPublicationVO (uuid varchar(32) PRIMARY KEY, appInstanceUuid varchar($original_width) NOT NULL);
INSERT INTO zstack.ZsDatasetSpaceRefVO VALUES ('existing-space', '0123456789abcdef0123456789abcdef');
INSERT INTO zstack.ZsDatasetServiceKeyVO VALUES ('existing-key', '0123456789abcdef0123456789abcdef');
INSERT INTO zstack.ZsDatasetPublicationVO VALUES ('existing-publication', '0123456789abcdef0123456789abcdef');
SQL

    apply_dataset_migration

    for table in ZsDatasetSpaceRefVO ZsDatasetServiceKeyVO ZsDatasetPublicationVO; do
        width="$(mysql -Nse "SELECT CHARACTER_MAXIMUM_LENGTH FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = 'zstack' AND TABLE_NAME = '$table' AND COLUMN_NAME = 'appInstanceUuid'")"
        [[ "$width" == 36 ]] || { echo "$table: expected varchar(36), got varchar($width)" >&2; exit 1; }

        case "$table" in
            ZsDatasetSpaceRefVO) existing_id='existing-space' ;;
            ZsDatasetServiceKeyVO) existing_id='existing-key' ;;
            ZsDatasetPublicationVO) existing_id='existing-publication' ;;
        esac
        existing="$(mysql -Nse "SELECT appInstanceUuid FROM zstack.$table WHERE uuid = '$existing_id'")"
        [[ "$existing" == '0123456789abcdef0123456789abcdef' ]] || { echo "$table: existing row changed" >&2; exit 1; }

        mysql -e "INSERT INTO zstack.$table VALUES ('new-$table', '$uuid36')"
        stored="$(mysql -Nse "SELECT appInstanceUuid FROM zstack.$table WHERE uuid = 'new-$table'")"
        [[ "$stored" == "$uuid36" ]] || { echo "$table: 36-character UUID was not preserved" >&2; exit 1; }

        if mysql -e "SET SESSION sql_mode = 'STRICT_ALL_TABLES'; INSERT INTO zstack.$table VALUES ('too-long-$table', '$uuid37')" >/dev/null 2>&1; then
            echo "$table: 37-character value unexpectedly accepted" >&2
            exit 1
        fi
    done
done


# A clean 5.6.0 installation must receive all three tables, not only an ALTER.
mysql <<'SQL'
DROP DATABASE zstack;
CREATE DATABASE zstack;
CREATE TABLE zstack.AsyncRestVO (requestData LONGTEXT CHARACTER SET utf8, result MEDIUMTEXT CHARACTER SET utf8);
CREATE TABLE zstack.AuditsVO (requestDump MEDIUMTEXT CHARACTER SET utf8, responseDump MEDIUMTEXT CHARACTER SET utf8);
SQL
apply_dataset_migration
apply_dataset_migration
mysql <<SQL
INSERT INTO zstack.ZsDatasetSpaceRefVO (uuid,spaceId,appInstanceUuid) VALUES ('fresh-space','space','$uuid36');
INSERT INTO zstack.ZsDatasetServiceKeyVO (uuid,appInstanceUuid,keyId,secret) VALUES ('fresh-key','$uuid36','test-key','test-secret');
INSERT INTO zstack.ZsDatasetPublicationVO (uuid,appInstanceUuid,spaceId,publishRequestId,state) VALUES ('fresh-publication','$uuid36','space','request','COMPLETED');
SQL
fresh_count="$(mysql -Nse 'SELECT (SELECT COUNT(*) FROM zstack.ZsDatasetSpaceRefVO)+(SELECT COUNT(*) FROM zstack.ZsDatasetServiceKeyVO)+(SELECT COUNT(*) FROM zstack.ZsDatasetPublicationVO)')"
[[ "$fresh_count" == 3 ]] || { echo 'fresh-install records were not retained' >&2; exit 1; }
utf8_columns="$(mysql -Nse "SELECT COUNT(*) FROM information_schema.COLUMNS
    WHERE TABLE_SCHEMA = 'zstack'
      AND CONCAT(TABLE_NAME, '.', COLUMN_NAME) IN
          ('AsyncRestVO.requestData', 'AsyncRestVO.result', 'AuditsVO.requestDump', 'AuditsVO.responseDump')
      AND CHARACTER_SET_NAME IN ('utf8', 'utf8mb3')")"
[[ "$utf8_columns" == 4 ]] || { echo 'expected four API record columns to remain utf8' >&2; exit 1; }

echo 'zsdataset appInstanceUuid migration: 32-to-36 and 36-to-36 passed for all three tables'
