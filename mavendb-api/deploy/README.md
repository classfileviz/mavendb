# Deploying mavendb-api

One Linux host (Ubuntu 24.04 or later): nginx terminates HTTPS and passes `/v1/` to the API on `127.0.0.1:8080`.

| File | Goes to |
|---|---|
| [mavendb-api.service](mavendb-api.service) | `/etc/systemd/system/mavendb-api.service` |
| [mavendb-api.nginx.conf](mavendb-api.nginx.conf) | `/etc/nginx/sites-available/mavendb-api` |
| `mavendb-api/target/mavendb-api.jar` | `/opt/mavendb-api/mavendb-api.jar` |
| `mavendb.sqlite`, built by `run.sh <index> sqlite` | `/var/lib/mavendb-api/mavendb.sqlite` |

## First install

```sh
# Java 25 and nginx
sudo apt install openjdk-25-jre-headless nginx certbot

# A system user without login, and the folders
sudo useradd --system --no-create-home --shell /usr/sbin/nologin mavendb
sudo mkdir -p /opt/mavendb-api /var/lib/mavendb-api
sudo cp mavendb-api.jar /opt/mavendb-api/
sudo cp mavendb.sqlite  /var/lib/mavendb-api/
# The API only reads: root owns the files, the mavendb user can read them
sudo chmod 644 /opt/mavendb-api/mavendb-api.jar /var/lib/mavendb-api/mavendb.sqlite

# The API
sudo cp mavendb-api.service /etc/systemd/system/
sudo systemctl daemon-reload
sudo systemctl enable --now mavendb-api
curl http://127.0.0.1:8080/actuator/health

# HTTPS certificate: first comment out the "listen 443" server block, so nginx starts without the certificate
sudo cp mavendb-api.nginx.conf /etc/nginx/sites-available/mavendb-api
sudo ln -s /etc/nginx/sites-available/mavendb-api /etc/nginx/sites-enabled/
sudo rm /etc/nginx/sites-enabled/default
sudo nginx -t && sudo systemctl reload nginx
sudo certbot certonly --webroot -w /var/www/html -d mavendb.org -d www.mavendb.org
# Then restore the 443 block
sudo nginx -t && sudo systemctl reload nginx
curl https://mavendb.org/v1/files/commons-lang3-3.12.0.jar/upgrades
```

certbot renews the certificate by itself (systemd timer `certbot.timer`). To reload nginx after a renewal, add
`deploy-hook = systemctl reload nginx` to `/etc/letsencrypt/cli.ini`.

## New data

The API keeps the SQLite file open, so replace it with a rename on the same file system, then restart:
requests in progress finish on the old file.

```sh
sudo cp mavendb.sqlite /var/lib/mavendb-api/mavendb.sqlite.new
sudo chmod 644 /var/lib/mavendb-api/mavendb.sqlite.new
sudo mv /var/lib/mavendb-api/mavendb.sqlite.new /var/lib/mavendb-api/mavendb.sqlite
sudo systemctl restart mavendb-api
```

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
