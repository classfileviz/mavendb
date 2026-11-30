#!/bin/sh
#
# Download the Maven Central index into the index folder, when a newer one is published.
# When the local copy is the published index already, nothing but the small .properties file is downloaded.
#
# Usage:
#   ./download.sh [index_folder]
#
#   index_folder  Default: org.mavendb.index.dir in ../etc/config.properties, else <user home>/.mavendb/<host>/<path> of the index URL
#
# Exits with code 0 when the index is downloaded or already up to date, non-zero when the download failed.
#

BASEDIR="$( cd "$(dirname "$0")" ; pwd -P )"

if [ -n "$1" ]; then
  exec java -Xmx256m -jar "$BASEDIR/../mavendb-loader.jar" --download --indexdir "$1"
else
  exec java -Xmx256m -jar "$BASEDIR/../mavendb-loader.jar" --download
fi
