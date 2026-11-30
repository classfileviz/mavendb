# Deploying mavendb-api

The cloud VPS that serves the weekly download (Ubuntu 24.04 or later). Its Apache (apache2) already terminates HTTPS for
`mavendb.org` and serves the files; it also passes `/v1/` and `/health` to the API on `127.0.0.1:8080`.

| File | Goes to |
|---|---|
| [mavendb-api.service](mavendb-api.service) | `/etc/systemd/system/mavendb-api.service` |
| [mavendb-api.apache.conf](mavendb-api.apache.conf) | `/etc/apache2/mavendb-api.conf`, included in the `mavendb.org` HTTPS site |
| `mavendb-api/target/mavendb-api.jar` | `/opt/mavendb-api/mavendb-api.jar` |
| `mavendb.sqlite`, from the weekly `mavendb.sqlite.zip` | `/var/lib/mavendb-api/mavendb.sqlite` |

## First install

```sh
# Java 25
sudo apt install openjdk-25-jre-headless

# A system user without login, and the folders
sudo useradd --system --no-create-home --shell /usr/sbin/nologin mavendb
sudo mkdir -p /opt/mavendb-api /var/lib/mavendb-api
sudo cp mavendb-api.jar /opt/mavendb-api/
# The API only reads: root owns the files, the mavendb user can read them
sudo chmod 644 /opt/mavendb-api/mavendb-api.jar
# The database: see "New data" below

# The API
sudo cp mavendb-api.service /etc/systemd/system/
sudo systemctl daemon-reload
sudo systemctl enable --now mavendb-api
curl http://127.0.0.1:8080/actuator/health

# Apache: add the proxy to the existing HTTPS site of mavendb.org
sudo cp mavendb-api.apache.conf /etc/apache2/mavendb-api.conf
sudo a2enmod proxy proxy_http headers
# In the <VirtualHost *:443> block of the site, like /etc/apache2/sites-available/mavendb.org-le-ssl.conf, add:
#     Include /etc/apache2/mavendb-api.conf
sudo apache2ctl configtest && sudo systemctl reload apache2
curl https://mavendb.org/health
curl https://mavendb.org/v1/files/commons-lang3-3.12.0.jar/upgrades
```

The proxy only claims `/v1/` and `/health`: everything else, like the downloads, stays with the site as it is.

## New data

The weekly run copies `mavendb.sqlite.zip` and `mavendb.sqlite.zip.sha256` to the VPS. Check the zip, unpack it under a
temporary name, then rename it over the old file and restart. The API keeps the SQLite file open, so the rename leaves
requests in progress on the old file.

```sh
cd /path/to/downloads
sha256sum -c mavendb.sqlite.zip.sha256
sudo sh -c 'unzip -p mavendb.sqlite.zip mavendb.sqlite > /var/lib/mavendb-api/mavendb.sqlite.new'
sudo chmod 644 /var/lib/mavendb-api/mavendb.sqlite.new
sudo mv /var/lib/mavendb-api/mavendb.sqlite.new /var/lib/mavendb-api/mavendb.sqlite
sudo systemctl restart mavendb-api
```

`/var/lib/mavendb-api` needs room for two copies while the new one is unpacked: about 2 x 52 GiB in Nov 2026.
Never copy over the open file: the API would read a half-written database.

## New version of the API

```sh
sudo cp mavendb-api.jar /opt/mavendb-api/mavendb-api.jar
sudo systemctl restart mavendb-api
```

## Settings

Environment variables in the unit (`sudo systemctl edit mavendb-api`), like
`Environment=MAVENDB_API_RATE_LIMIT_PER_CLIENT_PER_MINUTE=120`, or an `/opt/mavendb-api/application.properties`.
All settings: [application.properties](../src/main/resources/application.properties).

Memory: the heap is capped at 512 MiB (`JAVA_OPTS` in the unit). The SQLite page cache comes on top of it,
`pool-size` x `cache-size-kib` = 8 x 32 MiB, plus the memory map of the file, which the OS shares with its page cache.
A host with 2 GiB of RAM is enough; more RAM keeps more of the file in the OS page cache.
