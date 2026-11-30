#!/bin/sh
#
# Load the latest Maven Central index into a local database file, then package it for download.
#
# Usage:
#   ./run.sh <db_type>                    Load from the index folder that download.sh writes to
#   ./run.sh <index_folder_uri> <db_type> Load from another index folder
# Example:
#   ./download.sh && ./run.sh sqlite
#   ./run.sh file:///path/to/central-index/repo.maven.apache.org/maven2/.index/ duckdb
#
# Output, in ../var/<host>[_<port>], the host (and port) of the index URL (indexUrl in the loader's properties), like ../var/repo.maven.apache.org:
#   mavendb.<db_type>.zip             The database file, zipped
#   mavendb.<db_type>.zip.sha256      Its SHA-256, check with: sha256sum -c mavendb.<db_type>.zip.sha256
#   mavendb.<db_type>.properties      The facts of the load (index date, record and row counts, sizes)
#                                     plus the zip's size and SHA-256: check a copy without downloading it
#

# Function
timestamp() {
  retval=$(date '+%Y-%m-%d %T.%3N')
  echo $(basename $0) $retval
}

case $# in
  1) DB_TYPE="$1"; INDEX_OPTION="" ;;
  2) DB_TYPE="$2"; INDEX_OPTION="-f $1" ;;
  *)
    echo "$0 $(timestamp) Expected: <db_type>, or <index_folder_uri> <db_type>"
    exit 1
    ;;
esac

case "$DB_TYPE" in
  sqlite|duckdb) ;;
  *)
    echo "$(timestamp) Invalid db type: $DB_TYPE. Expected sqlite or duckdb."
    exit 1
    ;;
esac

# Get current directory
BASEDIR="$( cd "$(dirname "$0")" ; pwd -P )"
echo "$(timestamp) Base Directory is $BASEDIR"
echo ""


# Set JAVA_OPTS
#
# -XX:+UseCompactObjectHeaders (JDK 25, JEP 519)
#   Shrinks object headers from 12 to 8 bytes, lowers heap use for the millions of small record objects.
#
# JFR method-timing (JDK 25, JEP 520)
#   Records invocation count and min/avg/max time of the database write methods. View it after the run with:
#     jfr view method-timing ../log/profile.jfr
#   The value is single-quoted because ';' separates the methods and RUN_CMD goes through eval.
#   Do not add per-record methods (like bindSQLParameters): timing every call adds overhead.

JAVA_OPTS=" \
 -showversion \
 -verbose:module \
 -Xdiag \
 -Xlog:codecache,gc*,safepoint:file=../log/jvmunified.log:level,tags,time,uptime,pid:filesize=209715200,filecount=10 \
 -XshowSettings:all \
 -XX:+UnlockDiagnosticVMOptions \
 -XX:+ExtensiveErrorReports \
 -XX:+HeapDumpOnOutOfMemoryError \
 -XX:+PerfDataSaveToFile \
 -XX:+PrintClassHistogram \
 -XX:+PrintCommandLineFlags \
 -XX:+PrintConcurrentLocks \
 -XX:+PrintNMTStatistics \
 -XX:+DebugNonSafepoints \
 -XX:+UseCompactObjectHeaders \
 --enable-native-access=ALL-UNNAMED \
 -XX:FlightRecorderOptions=repository=../log \
 '-XX:StartFlightRecording=disk=true,dumponexit=true,filename=../log/profile.jfr,name=Profiling,settings=profile,method-timing=org.mavendb.loader.DatabaseRepository::storeSQL;org.mavendb.loader.DatabaseRepository::storeDuckDB;org.mavendb.loader.DatabaseRepository::executeSQLScript' \
"

DB_FILE="mavendb.$DB_TYPE"

# Start from an empty database file, and drop the facts of the previous load: the loader writes them anew on success
rm -rf "$DB_FILE" "$DB_FILE.wal" "$DB_FILE.tmp" "$DB_FILE.properties"

RUN_CMD="java $JAVA_OPTS -Xmx32g -server -jar $BASEDIR/../mavendb-loader.jar $INDEX_OPTION -d $DB_TYPE"
echo "$(timestamp) $RUN_CMD"
eval               $RUN_CMD
RUN_STATUS=$?

# A failed load leaves an incomplete database: do not package it, and pass the failure on to bin/pipeline.sh
if [ $RUN_STATUS -ne 0 ]; then
  echo "$(timestamp) Load into $DB_TYPE failed with exit code $RUN_STATUS, see the log folder. Packaging skipped."
  exit $RUN_STATUS
fi
if [ ! -f "$DB_FILE.properties" ]; then
  echo "$(timestamp) The loader did not write $DB_FILE.properties, see the log folder. Packaging skipped."
  exit 1
fi

# One folder per index server, so the databases of several servers (Maven Central, a company repository, ...) never mix.
# Named like the index download folder: the host, plus _<port> when the URL has one (':' is not allowed in Windows file names).
# indexUrl is missing when the index folder was not written by download.sh: then the files go to ../var itself.
INDEX_HOST=$(sed -n 's/^indexUrl=//p' "$DB_FILE.properties" | sed -e 's#^[A-Za-z][A-Za-z0-9+.-]*://##' -e 's#^[^@/]*@##' -e 's#/.*##' -e 's#:#_#')
if [ -n "$INDEX_HOST" ]; then
  VAR_DIR="../var/$INDEX_HOST"
else
  VAR_DIR=../var
  echo "$(timestamp) No indexUrl in $DB_FILE.properties: packaging into $VAR_DIR"
fi
mkdir -p "$VAR_DIR" || exit 1

# Package under temporary names, then rename: a half-written file is never taken for a finished one.
# zip adds to an existing archive, so the temporary zip is removed first.
ZIP="$DB_FILE.zip"
rm -f "$VAR_DIR/$ZIP.tmp"
zip "$VAR_DIR/$ZIP.tmp" "$DB_FILE" || exit 1
mv "$VAR_DIR/$ZIP.tmp" "$VAR_DIR/$ZIP"

# Run in the var folder: the checksum file names the zip without a path, so sha256sum -c works next to it
(
  cd "$VAR_DIR" || exit 1
  sha256sum "$ZIP" > "$ZIP.sha256.tmp" && mv "$ZIP.sha256.tmp" "$ZIP.sha256"
) || exit 1

# The loader's facts, plus the zip
{
  cat "$DB_FILE.properties"
  echo "zipFile=$ZIP"
  echo "zipSizeBytes=$(wc -c < "$VAR_DIR/$ZIP" | tr -d ' ')"
  echo "zipSha256=$(cut -d ' ' -f 1 "$VAR_DIR/$ZIP.sha256")"
} > "$VAR_DIR/$DB_FILE.properties.tmp" && mv "$VAR_DIR/$DB_FILE.properties.tmp" "$VAR_DIR/$DB_FILE.properties"

echo "$(timestamp) Packaged: $VAR_DIR/$ZIP $VAR_DIR/$ZIP.sha256 $VAR_DIR/$DB_FILE.properties"
cat "$VAR_DIR/$DB_FILE.properties"

echo "Finished"
