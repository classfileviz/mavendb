# mavendb

Maven Central's artifacts as an SQL database. mavendb reads the
[Maven Central index](https://repo.maven.apache.org/maven2/.index/) and loads its ~115 million records into a
single database file, for offline bulk analysis (classfileviz), and serves that file through a read-only REST API.

- **Two database files:** `SQLite`, for mavendb-api and local bulk analysis, and `DuckDB`, columnar, for analysis.
  No database server to set up.
- **Index data only:** groups, artifacts, versions, files, SHA-1, sizes and dates, as the index has them.
  No dependencies, licenses or vulnerabilities.

| Module | What it does |
|---|---|
| [mavendb-loader](mavendb-loader/) | Loads the index into a SQLite or DuckDB file, then zips it with a checksum and a properties file |
| [mavendb-api](mavendb-api/) | Read-only REST API on the SQLite file, for a small public server |

### Dependency graphs

The 3rd party jars each module uses, and the jars and JDK modules they use in turn, from the
[javadoc](https://classfileviz.github.io/mavendb/apidocs/) on the published site (see [Site](#site)):

<details>
<summary>mavendb-loader: jar graph and module graph</summary>

![Jar graph of mavendb-loader](https://classfileviz.github.io/mavendb/apidocs/org/mavendb/loader/doc-files/jar-graph.svg)

![Module graph of mavendb-loader](https://classfileviz.github.io/mavendb/apidocs/org/mavendb/loader/doc-files/module-graph.svg)
</details>

<details>
<summary>mavendb-api: jar graph and module graph</summary>

![Jar graph of mavendb-api](https://classfileviz.github.io/mavendb/apidocs/org/mavendb/api/doc-files/jar-graph.svg)

![Module graph of mavendb-api](https://classfileviz.github.io/mavendb/apidocs/org/mavendb/api/doc-files/module-graph.svg)
</details>

Contents:
[The database](#the-database) ·
[Build your own database](#build-your-own-database) ·
[Metadata API](#metadata-api-mavendb-api) ·
[Development](#development) ·
[Index data reference](#index-data-reference)

## The database

| Table | One row per | Main columns |
|---|---|---|
| `gav` | File of an artifact version (jar, pom, sources, ...) | `group_id`, `artifact_id`, `artifact_version`, `classifier`, `file_extension`, `file_name`, `sha1`, `file_size`, `file_modified`, `version_seq`, `major_version`; the remaining index fields in `json` |
| `ga` | Artifact | `group_id`, `artifact_id`, `artifact_version_counter`, `major_version_counter`, `version_seq_max`, `file_modified_max` |
| `g` | Group | `group_id` and the same counters as `ga` |

- `version_seq` is a number that sorts versions the way people do: `3.10` after `3.9`.
- Times (`file_modified`, `record_modified`) are milliseconds since 1970-01-01 UTC.
- The schemas: [SQLite](mavendb-loader/src/main/resources/db/sqlite/create.sql),
  [DuckDB](mavendb-loader/src/main/resources/db/duckdb/create.sql).

Query a file with any SQLite or DuckDB client, for example the [DuckDB CLI](https://duckdb.org/docs/installation/):

```sh
duckdb mavendb.duckdb "SELECT * FROM g LIMIT 10"
sqlite3 mavendb.sqlite "SELECT artifact_version FROM gav WHERE group_id = 'org.apache.commons' AND artifact_id = 'commons-lang3' AND classifier IS NULL ORDER BY version_seq"
```

## Build your own database

### Requirements

- OpenJDK `25` or later
- Maven: the bundled wrapper `./mvnw` downloads the pinned version (see `.mvn/wrapper/maven-wrapper.properties`)
- `graphviz`, for the dependency graphs in the javadoc: `./build.sh` runs [graphs.sh](graphs.sh), which needs `dot`
  - macOS: `brew install graphviz`
  - Ubuntu: `sudo apt install graphviz -y`
- For the load: a machine with plenty of memory and disk. The measured runs below used 64 CPUs and a 32 GB Java heap
  (`-Xmx32g` in `run.sh`), and the SQLite file is 52 GiB.

### 1. Build

```sh
./build.sh
```

This builds and tests all modules, then unpacks the loader into `mavendb-loader/dist/mavendb-loader-<version>/`, from `mavendb-loader-<version>-bin.zip`:

| Folder | What is in it |
|---|---|
| `bin` | `download.sh`, `run.sh` and `pipeline.sh` |
| `etc` | `config.properties`: index folder, database file paths, batch sizes, writer threads. The defaults are tuned; change them only when needed |
| `db` | The SQL scripts of each database |
| `lib` | The jars |
| `log` | The logs and the run summary (`<timestamp>-<db>.json`) of each run |
| `var` | The output: the zipped database, its checksum and its properties file |

### 2. Download the index

From the `bin` folder:

```sh
bin $ ./download.sh
```

It downloads the two files the loader reads, `nexus-maven-repository-index.gz` (3.4 GB on 28 Nov 2026) and
`nexus-maven-repository-index.properties`, from [Maven Central](https://repo.maven.apache.org/maven2/.index/):

- **No download when nothing changed:** it fetches the small `.properties` file first. When its
  `nexus.index.timestamp` is the same as the local copy's, the local `.gz` is the server's file, and nothing more is
  downloaded: a week without a new index costs one 1 KB request.
- **Retried:** network errors, `429 Too Many Requests` and `5xx` get up to 3 attempts, after Maven Central's
  `Retry-After` when it sends one. Each attempt downloads the whole `.gz` again.
- **Checked:** the `.gz` is written to a `.part` file, and must have the size the server announced and decompress to
  the end before it replaces the previous copy. When the download or the check fails, the previous copy stays.

To download from another Maven repository that publishes an index, like a company repository manager, set
`org.mavendb.index.url` in `etc/config.properties`.

The index folder, first match wins:

| | |
|---|---|
| `./download.sh <folder>` | A folder given on the command line |
| `org.mavendb.index.dir` in `etc/config.properties` | For example a folder on a large disk |
| `<user home>/.mavendb/<host>/<path>` of the index URL | The default: the same layout on macOS, Linux and Windows, kept across loader versions, and one folder per server |

Default folders, by index URL:

| `org.mavendb.index.url` | Index folder |
|---|---|
| `https://repo.maven.apache.org/maven2/.index/` (the default) | `~/.mavendb/repo.maven.apache.org/maven2/.index` |
| `https://repo.spring.io/release/.index/` | `~/.mavendb/repo.spring.io/release/.index` |
| `https://nexus.corp.example:8443/repository/maven-public/.index/` | `~/.mavendb/nexus.corp.example_8443/repository/maven-public/.index` (`:` is not allowed in Windows folder names) |

By hand, `download.sh` does the same as these two commands, into any folder; give that folder to `run.sh` as a
`file://` URI (step 3):

```sh
cd ~/maven-index
wget https://repo.maven.apache.org/maven2/.index/nexus-maven-repository-index.gz
wget https://repo.maven.apache.org/maven2/.index/nexus-maven-repository-index.properties
```

```sh
~/maven-index$ ls -alh
total 4.1G
-rw-rw-r-- 1 4.1G Nov  9 23:12 nexus-maven-repository-index.gz
-rw-r--r-- 1 1.2K Nov  9 22:37 nexus-maven-repository-index.properties
```

### 3. Load

From the `bin` folder, load the downloaded index into a database:

```sh
bin $ ./run.sh sqlite
bin $ ./run.sh duckdb
```

Or download and load both, one after the other; `pipeline.sh` also appends the file size of each database to
`log/db-size.txt`. This is what the weekly job runs:

```sh
bin $ ./pipeline.sh
```

- `run.sh` reads the index folder of step 2. To load from another folder, give it as a `file://` URI first:
  `./run.sh file:///data/maven-index/ sqlite`.
- The database file is created in `bin` (`mavendb.sqlite`, `mavendb.duckdb`); `run.sh` deletes the previous one first.
  To put it elsewhere, set `org.mavendb.sqlite.url` or `org.mavendb.duckdb.url` in `etc/config.properties`.
- A failed download or load exits with a non-zero code and packages nothing: rerun it.

### 4. Output

After a successful load, `run.sh` writes three files to `var`, shown here for SQLite (DuckDB: `mavendb.duckdb.*`):

| File | What it is |
|---|---|
| `mavendb.sqlite.zip` | The database file, zipped |
| `mavendb.sqlite.zip.sha256` | SHA-256 of the zip: `sha256sum -c mavendb.sqlite.zip.sha256` |
| `mavendb.sqlite.properties` | The facts of the load, plus the zip's size and SHA-256: check a copy without downloading it |

A sample `mavendb.sqlite.properties` (illustrative values):

```properties
# mavendb data, written by mavendb-loader after a successful load
# Times are UTC (ISO 8601), sizes in bytes
dbType=sqlite
databaseFile=mavendb.sqlite
databaseSizeBytes=55834574848
indexId=central
indexTimestamp=2026-10-22T10:15:30Z
records=115697725
rows.g=...
rows.ga=...
loadedTime=2026-11-15T21:30:00Z
loaderVersion=6.0
loaderGitRevision=...
zipFile=mavendb.sqlite.zip
zipSizeBytes=8482560000
zipSha256=...
```

### Run time and size

The run time grows with Maven Central. Latest full run, 15 Nov 2026: `mavendb-loader 6.0` (`4d1dc9c`), Java 25,
64 CPUs, 32 GB heap, 8 converters; index of `2026-10-22`, `115,697,725` records stored, `3` skipped.

| Database | Run time | Import + refresh (ms), writers x batch | Database size | Zip in `var` |
|---|---:|---|---:|---:|
| SQLite | `22.5` min | `828,297` + `520,170`, 1 x 100k | `52.0` GiB | `7.9` GiB |
| DuckDB | `11.8` min | `705,700` + `3,056`, 4 x 100k | `10.0` GiB | `2.2` GiB |

- SQLite is a row store; DuckDB is columnar and compressed.
- The database size is what the database reports (`database.sizeGiB` in the run summary in `log`); on disk, the file
  has the same size.
- The SQLite refresh is `150` s longer than before Nov 2026: it now builds the index `idx_gav_sha1` for mavendb-api.

Earlier SQLite runs:

| When | Records | Run time | Import + refresh (ms), batch |
|---|---:|---:|---|
| Feb 2026 | `89,587,849` | `40.2` min | `1,317,668` + `479,457`, 50k |
| Nov 2026, baseline | `115,697,728` | `30.3` min | `1,338,312` + `482,009`, 100k |

Measurements of MySQL, MariaDB, PostgreSQL, MongoDB and OpenSearch, supported until Nov 2026, are in the git history
of this file.

## Metadata API (mavendb-api)

Serves the SQLite file built by the loader, opened read-only:

```sh
java --enable-native-access=ALL-UNNAMED -jar mavendb-api/target/mavendb-api.jar \
     --mavendb.api.sqlite.path=/data/mavendb.sqlite
```

### Endpoints

| Request | Answer |
|---|---|
| `GET /v1/files/{fileName}` | GAVs with this file name, like `commons-lang3-3.12.0.jar` (a name can exist in several groups) |
| `GET /v1/files/{fileName}/upgrades?limit=1000` | Versions newer than this file's version, oldest first, one per version; empty list if none |
| `GET /v1/files/{fileName}/last-modified` | Last modified of a `.jar`; a name not in Maven Central, like `epoll-4.1.jar`, gets the newest of that version's classifier files (`exactMatch: false`) |
| `GET /v1/sha1/{sha1}` | GAVs with a file of this SHA-1 |
| `GET /v1/groups/{groupId}/artifacts?limit=100&offset=0` | Artifacts of a group, by artifact id; `limit` at most 1000 |
| `GET /v1/groups/{groupId}/artifacts/{artifactId}/latest` | Latest version of an artifact (numeric order: `3.10` after `3.9`) |
| `GET /v1/groups/{groupId}/artifacts/{artifactId}/versions/{version}` | Files of one version, main file first |
| `GET /v1/groups/{groupId}/artifacts/{artifactId}/versions/{version}/upgrades?limit=1000` | Versions newer than this one, oldest first; empty list if none |
| `GET /v1/gav?after=0&limit=100` | All files in pages: `{items, next}`; pass `next` as `after` for the next page, `next` is null on the last page |
| `GET /actuator/health` | Health check, not rate limited |

- Errors: not found is `404`, bad input `400`, over the rate limit `429`.
- Every `/v1` answer has the `RateLimit` and `RateLimit-Policy` headers, like `RateLimit-Policy: "per-ip";q=60;w=60`
  and `RateLimit: "per-ip";r=59`: the quota per window of `w` seconds, and the requests left in the current window.

### Settings

Settings are in [application.properties](mavendb-api/src/main/resources/application.properties). Change them without a
rebuild, on the command line (`--mavendb.api.rate-limit.per-client-per-minute=120`) or as an environment variable
(`MAVENDB_API_RATE_LIMIT_PER_CLIENT_PER_MINUTE=120`).

| Setting | Default | |
|---|---|---|
| `mavendb.api.sqlite.path` | `mavendb.sqlite` | The SQLite file, opened read-only |
| `mavendb.api.rate-limit.per-client-per-minute` | `60` | Requests per client IP per one-minute window (Tomcat's built-in `RateLimitFilter`) |
| `mavendb.api.rate-limit.enabled` | `true` | |
| `server.tomcat.threads.max` | `50` | Requests served at the same time, for all clients together |
| `server.tomcat.accept-count` | `100` | Requests waiting for a thread; more are refused |

### Deployment

The API listens on `127.0.0.1:8080`, behind a reverse proxy on the same host that terminates HTTPS. It takes the client
IP from the proxy's `X-Forwarded-For`, so the rate limit applies per real client. The Apache proxy settings, the systemd
unit, and the install and data refresh steps are in [mavendb-api/deploy](mavendb-api/deploy/README.md).

## Development

### Dependencies

All 3rd party versions are set once, in the `<dependencyManagement>` of the root [pom.xml](pom.xml); the module poms
declare dependencies without versions. The dependency graphs of both modules are at the [top](#dependency-graphs).

### Site

Build:
- `./build.sh` builds and tests all modules, then stages the site of all modules in `target/staging`:
  - `target/staging/index.html`: the parent site, with links to the module sites
  - `target/staging/apidocs/index.html`: the javadoc of all modules
- The javadoc of mavendb-loader and of mavendb-api embeds the jar graph and the module graph that
  [graphs.sh](graphs.sh) generates; `./mvnw clean site` alone leaves them out.
- Each package folder has a README.md with the UML diagrams of its classes, for example
  [org.mavendb.loader](mavendb-loader/src/main/java/org/mavendb/loader/). [graphs.sh](graphs.sh) regenerates them:
  commit them when a class is added, removed or renamed. CI fails when they are out of date.

Publish:
- After each merge into `main`, the [Site](.github/workflows/site.yml) workflow builds the site and publishes it to the
  `gh-pages` branch. The branch holds only the latest site (one commit, force-pushed).
- It can also be started by hand: Actions → Site → Run workflow.

## Index data reference

### Record counts

From the index of Jan 2026:

```
indexRepoId=central
indexLastPublished=Thu Jan 15 04:26:25 PST 2026
isIncremental=false
indexRequiredChunkNames=[nexus-maven-repository-index.gz]
chunkName=nexus-maven-repository-index.gz
chunkVersion=1
chunkPublished=Thu Jan 15 04:26:25 PST 2026
Chunk stats:

ALL_GROUPS = 1
ARTIFACT_ADD = 89587846
ROOT_GROUPS = 1
DESCRIPTOR = 1
```

### Longest text values

Maximum length of each text field in the Maven Central index:

```
sha1=106

groupId=129
artifactId=98
version=118
classifier=67
packaging=113
fileExtension=113
name=486
description=53217

Bundle-Description=2503
Bundle-DocURL=221
Bundle-License=463
Bundle-Name=155
Bundle-SymbolicName=179
Bundle-Version=122

Export-Package=1247534
Export-Service=3529
Import-Package=140582
Require-Bundle=3245

repositoryId=7
```

### Sample records

An index record, as `org.apache.maven.index.reader.Record`:

```json
record=Record{
  type=ARTIFACT_ADD,
  expanded={
      Key{name='Bundle-License', type=String}=https://www.apache.org/licenses/LICENSE-2.0.txt, 
      Key{name='version', type=String}=17-0.9.2, 
      Key{name='groupId', type=String}=us.ihmc, 
      Key{name='Bundle-Name', type=String}=sourceJar, 
      Key{name='packaging', type=String}=jar, 
      Key{name='description', type=String}=SCS2 Simulation, 
      Key{name='hasJavadoc', type=Boolean}=false, 
      Key{name='sha1', type=String}=8a16ffef75fef5f5c46d4290ef126ac59f71fcf9, 
      Key{name='recordModified', type=Long}=1765382166548, 
      Key{name='fileSize', type=Long}=229462, 
      Key{name='Bundle-Version', type=String}=17-0.9.2, 
      Key{name='fileExtension', type=String}=jar, 
      Key{name='classifier', type=String}=sources, 
      Key{name='name', type=String}=scs2-simulation, 
      Key{name='artifactId', type=String}=scs2-simulation, 
      Key{name='hasSources', type=Boolean}=false, 
      Key{name='hasSignature', type=Boolean}=false, 
      Key{name='fileModified', type=Long}=1657893876000
  }
}
```

The keys and their types, for another record:

```json
Key{name='version', type=String}=2.7.15.0, name=version, type=String
Key{name='groupId', type=String}=xyz.opcal.cloud, name=groupId, type=String
Key{name='packaging', type=String}=jar, name=packaging, type=String
Key{name='description', type=String}=logback api for webflux request, name=description, type=String
Key{name='hasJavadoc', type=Boolean}=false, name=hasJavadoc, type=Boolean
Key{name='sha1', type=String}=2cb6eeb2b4e0bd77fd00f661d69b69db4ff098ad, name=sha1, type=String
Key{name='recordModified', type=Long}=1765379584124, name=recordModified, type=Long
Key{name='fileSize', type=Long}=371874, name=fileSize, type=Long
Key{name='fileExtension', type=String}=jar, name=fileExtension, type=String
Key{name='classifier', type=String}=javadoc, name=classifier, type=String
Key{name='name', type=String}=opcal-cloud-commons-logback-webflux, name=name, type=String
Key{name='artifactId', type=String}=opcal-cloud-commons-logback-webflux, name=artifactId, type=String
Key{name='hasSources', type=Boolean}=false, name=hasSources, type=Boolean
Key{name='hasSignature', type=Boolean}=true, name=hasSignature, type=Boolean
Key{name='fileModified', type=Long}=1692943727000, name=fileModified, type=Long
```

A record as the loader's JSON document (`_id` becomes `seqid`), before its fields are split into the `gav` columns;
fields without a column of their own stay in the `json` column:

```json
{
  "_id": 13535,
  "Bundle-Description": "JaCoCo Core",
  "Bundle-DocURL": "https://www.absa.africa",
  "Bundle-License": "https://www.eclipse.org/legal/epl-2.0/",
  "Bundle-Name": "JaCoCo Core",
  "Bundle-SymbolicName": "za.co.absa.jacoco.org.jacoco.core",
  "Bundle-Version": "0.8.10.202305020106",
  "Export-Package": "org.jacoco.core.internal;x-internal:=true;version=\"0.8.10\",org.jacoco.core.internal.analysis;x-internal:=true;version=\"0.8.10\";uses:=\"org.jacoco.core.analysis,org.jacoco.core.internal.analysis.filter,org.jacoco.core.internal.flow,org.objectweb.asm,org.objectweb.asm.tree\",org.jacoco.core.internal.analysis.filter;x-internal:=true;version=\"0.8.10\";uses:=\"org.objectweb.asm.tree\",org.jacoco.core.internal.data;x-internal:=true;version=\"0.8.10\",org.jacoco.core.internal.flow;x-internal:=true;version=\"0.8.10\";uses:=\"org.jacoco.core.internal.analysis,org.objectweb.asm,org.objectweb.asm.commons,org.objectweb.asm.tree\",org.jacoco.core.internal.instr;x-internal:=true;version=\"0.8.10\";uses:=\"org.jacoco.core.internal.flow,org.jacoco.core.runtime,org.objectweb.asm\",org.jacoco.core;version=\"0.8.10\",org.jacoco.core.analysis;version=\"0.8.10\";uses:=\"org.jacoco.core.data,org.jacoco.core.internal.analysis\",org.jacoco.core.data;version=\"0.8.10\";uses:=\"org.jacoco.core.internal.data\",org.jacoco.core.instr;version=\"0.8.10\";uses:=\"org.jacoco.core.runtime\",org.jacoco.core.runtime;version=\"0.8.10\";uses:=\"org.jacoco.core.data,org.objectweb.asm\",org.jacoco.core.tools;version=\"0.8.10\";uses:=\"org.jacoco.core.data",
  "Import-Package": "org.jacoco.core;version=\"[0.8.10,0.8.11)\",org.jacoco.core.analysis;version=\"[0.8.10,0.8.11)\",org.jacoco.core.data;version=\"[0.8.10,0.8.11)\",org.jacoco.core.internal;version=\"[0.8.10,0.8.11)\",org.jacoco.core.internal.analysis;version=\"[0.8.10,0.8.11)\",org.jacoco.core.internal.data;version=\"[0.8.10,0.8.11)\",org.jacoco.core.internal.flow;version=\"[0.8.10,0.8.11)\",org.jacoco.core.internal.instr;version=\"[0.8.10,0.8.11)\",org.jacoco.core.runtime;version=\"[0.8.10,0.8.11)\",org.objectweb.asm;version=\"[9.5.0,9.6)\",org.objectweb.asm.commons;version=\"[9.5.0,9.6)\",org.objectweb.asm.tree;version=\"[9.5.0,9.6)"
}
```
