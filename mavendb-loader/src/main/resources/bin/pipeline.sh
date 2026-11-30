#!/bin/sh
#
# Download the Maven Central index when a newer one is published, then load it into one or both database files.
#
# Usage:
#   ./pipeline.sh [ALL|sqlite|duckdb]
#
#   ALL      Run for every database type, one after the other (default)
#   <dbtype> Run for that database type only
#
#   The index folder is org.mavendb.index.dir in ../etc/config.properties, else <user home>/.mavendb/<host>/<path> of the index URL,
#   like <user home>/.mavendb/repo.maven.apache.org/maven2/.index
#   Exits with code 1 when the download or a load fails; ALL stops at the first failed database.
#   After each load, the size of the database file is appended to ../log/db-size.txt
#
# Example:
#   ./pipeline.sh
#   ./pipeline.sh sqlite
#

DB_TYPES="sqlite duckdb"

# Run from the bin folder, wherever the script is started from: run.sh writes the database files here
cd "$( dirname "$0" )" || exit 1

# Size of the database file just loaded, appended to ../log/db-size.txt.
# Usage: record_db_size <db_type>
record_db_size() {
    dbtype="$1"
    kib=$(du -sk "mavendb.$dbtype" | cut -f1)
    echo "$(date '+%Y-%m-%d %T') $dbtype $kib KiB $(echo "$kib" | awk '{printf "%.1f GiB", $1 / 1048576}') bin/mavendb.$dbtype" \
        | tee -a ../log/db-size.txt
}

# Load the downloaded index into one database file.
# Usage: run_pipeline <db_type>   (sqlite, duckdb)
run_pipeline() {
    dbtype="$1"
    ./run.sh "$dbtype" || return 1
    record_db_size "$dbtype"
}

target="${1:-ALL}"

case "$target" in
    ALL|all) targets="$DB_TYPES" ;;
    sqlite|duckdb) targets="$target" ;;
    *)
        echo "Invalid database type: $target. Expected ALL, or one of: $DB_TYPES"
        exit 1
        ;;
esac

if ! ./download.sh; then
    echo "Pipeline stopped: the index download failed"
    exit 1
fi

for dbtype in $targets; do
    # Stop at the first failed load: its database is incomplete
    if ! run_pipeline "$dbtype"; then
        echo "Pipeline stopped: the load into $dbtype failed"
        exit 1
    fi
done
