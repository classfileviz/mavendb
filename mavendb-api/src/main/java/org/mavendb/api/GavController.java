package org.mavendb.api;

import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.regex.Pattern;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/**
 * Metadata queries, version 1. Lookups by key only: no free text search, so every request is an index lookup.
 */
@RestController
@RequestMapping("/v1")
public class GavController {

    /** Longest accepted group or artifact id; the schema allows 256 (longest in Maven Central: 129). */
    static final int MAX_ID_LENGTH = 256;
    /** Longest accepted file name. */
    static final int MAX_FILE_NAME_LENGTH = 512;
    /** Default and largest page of {@link #artifacts}. */
    static final int DEFAULT_PAGE_SIZE = 100;
    static final int MAX_PAGE_SIZE = 1000;
    /** Default and largest page of {@link #gavPage}: its rows are wide. */
    static final int MAX_GAV_PAGE_SIZE = 100;
    /** Default and largest number of newer versions. */
    static final int MAX_NEWER_VERSIONS = 1000;

    private static final Pattern SHA1 = Pattern.compile("[0-9a-f]{40}");
    private static final String JAR = ".jar";

    /** The data only changes when the SQLite file is replaced, so clients and proxies may cache answers. */
    private static final CacheControl CACHE = CacheControl.maxAge(Duration.ofHours(1)).cachePublic();

    private final GavRepository repository;

    GavController(GavRepository repository) {
        this.repository = repository;
    }

    /** Which GAV has this file, like <code>commons-lang3-3.12.0.jar</code>. */
    @GetMapping("/files/{fileName}")
    ResponseEntity<List<Gav>> byFileName(@PathVariable String fileName) {
        checkLength("fileName", fileName, MAX_FILE_NAME_LENGTH);
        return found(this.repository.findByFileName(fileName));
    }

    /**
     * Versions newer than the version of this file, like <code>commons-lang3-3.12.0.jar</code>, oldest first.
     * A name in several groups gives the newer versions of each. Unknown file: 404; nothing newer: an empty list.
     */
    @GetMapping("/files/{fileName}/upgrades")
    ResponseEntity<List<NewerVersion>> fileUpgrades(@PathVariable String fileName,
                                                    @RequestParam(defaultValue = "" + MAX_NEWER_VERSIONS) int limit) {
        checkLength("fileName", fileName, MAX_FILE_NAME_LENGTH);
        checkLimit(limit, MAX_NEWER_VERSIONS);
        List<NewerVersion> newer = this.repository.findNewerThanFile(fileName, limit);
        if (newer.isEmpty() && !this.repository.fileExists(fileName)) {
            throw notFound("file not found");
        }
        return ok(newer);
    }

    /**
     * When this jar was last modified. A file name not in Maven Central, like <code>epoll-4.1.jar</code>, gets the
     * newest date of the files of that version with a classifier, like <code>epoll-4.1-linux-x86_64.jar</code>.
     */
    @GetMapping("/files/{fileName}/last-modified")
    ResponseEntity<FileModified> fileLastModified(@PathVariable String fileName) {
        checkLength("fileName", fileName, MAX_FILE_NAME_LENGTH);
        if (!fileName.endsWith(JAR)) {
            throw badRequest("only .jar files are supported");
        }
        String base = fileName.substring(0, fileName.length() - JAR.length());
        if (base.indexOf('-') < 1) {
            throw badRequest("not a Maven file name: expected artifactId-version.jar");
        }
        Optional<Long> exact = this.repository.findFileModified(fileName);
        if (exact.isPresent()) {
            return ok(new FileModified(fileName, exact.get(), true));
        }
        // base + "-": "x-3.1.jar" matches "x-3.1-linux.jar", not "x-3.10.jar"
        return this.repository.findFileModifiedByPrefix(base + "-")
            .map(m -> ok(new FileModified(fileName, m, false)))
            .orElseThrow(() -> notFound("file not found"));
    }

    /** Which GAV has a file with this SHA-1. */
    @GetMapping("/sha1/{sha1}")
    ResponseEntity<List<Gav>> bySha1(@PathVariable String sha1) {
        String normalized = sha1.toLowerCase(Locale.ROOT);
        if (!SHA1.matcher(normalized).matches()) {
            throw badRequest("sha1 must be 40 hex characters");
        }
        return found(this.repository.findBySha1(normalized));
    }

    /** All artifacts of a group, sorted by artifact id, in pages. */
    @GetMapping("/groups/{groupId}/artifacts")
    ResponseEntity<List<Artifact>> artifacts(@PathVariable String groupId,
                                             @RequestParam(defaultValue = "" + DEFAULT_PAGE_SIZE) int limit,
                                             @RequestParam(defaultValue = "0") int offset) {
        checkLength("groupId", groupId, MAX_ID_LENGTH);
        checkLimit(limit, MAX_PAGE_SIZE);
        if (offset < 0) {
            throw badRequest("offset must not be negative");
        }
        List<Artifact> page = this.repository.findArtifacts(groupId, limit, offset);
        // An empty first page means the group does not exist; an empty later page is just the end of the list
        return offset == 0 ? found(page) : ok(page);
    }

    /** The latest version of an artifact. */
    @GetMapping("/groups/{groupId}/artifacts/{artifactId}/latest")
    ResponseEntity<LatestVersion> latest(@PathVariable String groupId, @PathVariable String artifactId) {
        checkLength("groupId", groupId, MAX_ID_LENGTH);
        checkLength("artifactId", artifactId, MAX_ID_LENGTH);
        return this.repository.findLatest(groupId, artifactId)
            .map(GavController::ok)
            .orElseThrow(() -> notFound("artifact not found"));
    }

    /** The files of one version, main file first. */
    @GetMapping("/groups/{groupId}/artifacts/{artifactId}/versions/{version}")
    ResponseEntity<List<Gav>> version(@PathVariable String groupId, @PathVariable String artifactId,
                                      @PathVariable String version) {
        checkGav(groupId, artifactId, version);
        return found(this.repository.findByGav(groupId, artifactId, version));
    }

    /** Versions newer than this version, oldest first. Unknown version: 404; nothing newer: an empty list. */
    @GetMapping("/groups/{groupId}/artifacts/{artifactId}/versions/{version}/upgrades")
    ResponseEntity<List<NewerVersion>> versionUpgrades(@PathVariable String groupId, @PathVariable String artifactId,
                                                       @PathVariable String version,
                                                       @RequestParam(defaultValue = "" + MAX_NEWER_VERSIONS) int limit) {
        checkGav(groupId, artifactId, version);
        checkLimit(limit, MAX_NEWER_VERSIONS);
        List<NewerVersion> newer = this.repository.findNewerThanGav(groupId, artifactId, version, limit);
        if (newer.isEmpty() && !this.repository.gavExists(groupId, artifactId, version)) {
            throw notFound("version not found");
        }
        return ok(newer);
    }

    /**
     * All files, in pages. Start without <code>after</code>, then pass the <code>next</code> of each page;
     * <code>next</code> is null on the last page.
     */
    @GetMapping("/gav")
    ResponseEntity<GavPage> gavPage(@RequestParam(defaultValue = "0") long after,
                                    @RequestParam(defaultValue = "" + MAX_GAV_PAGE_SIZE) int limit) {
        checkLimit(limit, MAX_GAV_PAGE_SIZE);
        if (after < 0) {
            throw badRequest("after must not be negative");
        }
        return ok(this.repository.findPage(after, limit));
    }

    private static <T> ResponseEntity<List<T>> found(List<T> rows) {
        if (rows.isEmpty()) {
            throw notFound("not found");
        }
        return ok(rows);
    }

    private static <T> ResponseEntity<T> ok(T body) {
        return ResponseEntity.ok().cacheControl(CACHE).body(body);
    }

    private static void checkGav(String groupId, String artifactId, String version) {
        checkLength("groupId", groupId, MAX_ID_LENGTH);
        checkLength("artifactId", artifactId, MAX_ID_LENGTH);
        checkLength("version", version, MAX_ID_LENGTH);
    }

    private static void checkLimit(int limit, int max) {
        if (limit < 1 || limit > max) {
            throw badRequest("limit must be 1 to " + max);
        }
    }

    private static ResponseStatusException notFound(String reason) {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, reason);
    }

    private static void checkLength(String name, String value, int max) {
        if (value.length() > max) {
            throw badRequest(name + " is longer than " + max + " characters");
        }
    }

    private static ResponseStatusException badRequest(String reason) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, reason);
    }
}
