package org.mavendb.api;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * All SQL of the API. Every query is an indexed lookup on the loader's SQLite schema
 * (<code>db/sqlite/create.sql</code> and <code>data-refresh.sql</code> in mavendb-loader).
 */
@Repository
public class GavRepository {

    /** Rows returned at most by a lookup by file name, sha1 or version. */
    static final int MAX_FILE_MATCHES = 100;

    private static final String GAV_COLUMNS = """
        group_id, artifact_id, artifact_version, classifier, packaging, file_extension,
        file_name, sha1, file_size, file_modified,
        major_version, version_seq, has_signature, has_sources, has_javadoc, name
        """;

    private final JdbcClient jdbc;

    GavRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Files with this name; uses index <code>idx_gav_file_name</code>.
     * The same name can exist in several groups, like <code>core-1.0.jar</code>.
     */
    List<Gav> findByFileName(String fileName) {
        return this.jdbc.sql("SELECT " + GAV_COLUMNS + """
                FROM gav WHERE file_name = ?
                ORDER BY group_id, artifact_id, version_seq LIMIT ?
                """)
            .params(fileName, MAX_FILE_MATCHES)
            .query(GavRepository::gav)
            .list();
    }

    /** Files with this sha1; uses index <code>idx_gav_sha1</code>. */
    List<Gav> findBySha1(String sha1) {
        return this.jdbc.sql("SELECT " + GAV_COLUMNS + """
                FROM gav WHERE sha1 = ?
                ORDER BY group_id, artifact_id, version_seq LIMIT ?
                """)
            .params(sha1, MAX_FILE_MATCHES)
            .query(GavRepository::gav)
            .list();
    }

    /** Files of one version, main file first; uses index <code>idx_gav</code>. */
    List<Gav> findByGav(String groupId, String artifactId, String version) {
        return this.jdbc.sql("SELECT " + GAV_COLUMNS + """
                FROM gav WHERE group_id = ? AND artifact_id = ? AND artifact_version = ?
                ORDER BY classifier IS NOT NULL, classifier, file_name LIMIT ?
                """)
            .params(groupId, artifactId, version, MAX_FILE_MATCHES)
            .query(GavRepository::gav)
            .list();
    }

    /**
     * A page of all rows by <code>seqid</code>, the primary key: every page is a range read of the table,
     * however deep, unlike <code>OFFSET</code> which reads and drops all the rows before it.
     */
    GavPage findPage(long after, int limit) {
        List<Long> seqids = new ArrayList<>(limit);
        List<Gav> items = this.jdbc.sql("SELECT seqid, " + GAV_COLUMNS + """
                FROM gav WHERE seqid > ?
                ORDER BY seqid LIMIT ?
                """)
            .params(after, limit)
            .query((rs, i) -> {
                seqids.add(rs.getLong("seqid"));
                return gav(rs, i);
            })
            .list();
        Long next = items.size() < limit ? null : seqids.getLast();
        return new GavPage(items, next);
    }

    /** Artifacts of a group, from the summary table <code>ga</code> (index <code>idx_ga</code>). */
    List<Artifact> findArtifacts(String groupId, int limit, int offset) {
        return this.jdbc.sql("""
                SELECT artifact_id, artifact_version_counter, file_modified_max
                FROM ga WHERE group_id = ?
                ORDER BY artifact_id LIMIT ? OFFSET ?
                """)
            .params(groupId, limit, offset)
            .query((rs, i) -> new Artifact(
                rs.getString("artifact_id"),
                rs.getLong("artifact_version_counter"),
                nullableLong(rs, "file_modified_max")))
            .list();
    }

    /**
     * Highest version of an artifact by <code>version_seq</code> (the loader's sortable version number,
     * so 3.10 sorts after 3.9); ties, like 2.0-RC1 and 2.0, go to the newer file. Uses index <code>idx_gav</code>.
     */
    Optional<LatestVersion> findLatest(String groupId, String artifactId) {
        return this.jdbc.sql("""
                SELECT group_id, artifact_id, artifact_version, file_modified
                FROM gav WHERE group_id = ? AND artifact_id = ?
                ORDER BY version_seq DESC, file_modified DESC LIMIT 1
                """)
            .params(groupId, artifactId)
            .query((rs, i) -> new LatestVersion(
                rs.getString("group_id"),
                rs.getString("artifact_id"),
                rs.getString("artifact_version"),
                nullableLong(rs, "file_modified")))
            .optional();
    }

    /** True if a file of this name exists; uses index <code>idx_gav_file_name</code>. */
    boolean fileExists(String fileName) {
        return this.jdbc.sql("SELECT EXISTS (SELECT 1 FROM gav WHERE file_name = ?)")
            .param(fileName)
            .query(Boolean.class)
            .single();
    }

    /** True if this version exists; uses index <code>idx_gav</code>. */
    boolean gavExists(String groupId, String artifactId, String version) {
        return this.jdbc.sql("""
                SELECT EXISTS (SELECT 1 FROM gav WHERE group_id = ? AND artifact_id = ? AND artifact_version = ?)
                """)
            .params(groupId, artifactId, version)
            .query(Boolean.class)
            .single();
    }

    /**
     * Versions newer than the version of each file with this name, oldest first, one row per version.
     * A name in several groups gives the newer versions of each of them.
     * Uses index <code>idx_gav_file_name</code> for the file, then <code>idx_gav</code>, which covers the rest.
     */
    List<NewerVersion> findNewerThanFile(String fileName, int limit) {
        return this.jdbc.sql("""
                SELECT u.group_id, u.artifact_id, u.artifact_version,
                       max(u.file_modified) AS file_modified, min(u.version_seq) AS seq
                FROM (SELECT DISTINCT group_id, artifact_id, version_seq FROM gav WHERE file_name = ?) f
                JOIN gav u ON u.group_id = f.group_id AND u.artifact_id = f.artifact_id
                          AND u.version_seq > f.version_seq
                GROUP BY u.group_id, u.artifact_id, u.artifact_version
                ORDER BY u.group_id, u.artifact_id, seq, u.artifact_version
                LIMIT ?
                """)
            .params(fileName, limit)
            .query(GavRepository::newerVersion)
            .list();
    }

    /** Versions newer than this version, oldest first; uses index <code>idx_gav</code>, which covers the query. */
    List<NewerVersion> findNewerThanGav(String groupId, String artifactId, String version, int limit) {
        return this.jdbc.sql("""
                SELECT group_id, artifact_id, artifact_version,
                       max(file_modified) AS file_modified, min(version_seq) AS seq
                FROM gav
                WHERE group_id = ? AND artifact_id = ?
                  AND version_seq > (SELECT max(version_seq) FROM gav
                                     WHERE group_id = ? AND artifact_id = ? AND artifact_version = ?)
                GROUP BY artifact_version
                ORDER BY seq, artifact_version
                LIMIT ?
                """)
            .params(groupId, artifactId, groupId, artifactId, version, limit)
            .query(GavRepository::newerVersion)
            .list();
    }

    /**
     * Newest <code>file_modified</code> of the files with this exact name; empty if there is no such file.
     * Uses index <code>idx_gav_file_name</code>.
     */
    Optional<Long> findFileModified(String fileName) {
        return fileModified("WHERE file_name = ?", fileName);
    }

    /**
     * Newest <code>file_modified</code> of the files whose name starts with this prefix; empty if there is none.
     * A range on index <code>idx_gav_file_name</code>, not a <code>LIKE</code>: SQLite's <code>LIKE</code> ignores
     * case, so it cannot use the index and would read every row.
     */
    Optional<Long> findFileModifiedByPrefix(String prefix) {
        String last = prefix.substring(prefix.length() - 1);
        // The smallest string after every string that starts with the prefix: its last character plus one
        String upper = prefix.substring(0, prefix.length() - 1) + (char) (last.charAt(0) + 1);
        return fileModified("WHERE file_name >= ? AND file_name < ?", prefix, upper);
    }

    private Optional<Long> fileModified(String where, Object... params) {
        return this.jdbc.sql("SELECT count(*) AS n, max(file_modified) AS m FROM gav " + where)
            .params(params)
            .query((rs, i) -> rs.getLong("n") == 0 ? Optional.<Long>empty()
                                                   : Optional.ofNullable(nullableLong(rs, "m")))
            .single();
    }

    private static NewerVersion newerVersion(ResultSet rs, int rowNum) throws SQLException {
        return new NewerVersion(
            rs.getString("group_id"),
            rs.getString("artifact_id"),
            rs.getString("artifact_version"),
            nullableLong(rs, "file_modified"));
    }

    private static Gav gav(ResultSet rs, int rowNum) throws SQLException {
        return new Gav(
            rs.getString("group_id"),
            rs.getString("artifact_id"),
            rs.getString("artifact_version"),
            rs.getString("classifier"),
            rs.getString("packaging"),
            rs.getString("file_extension"),
            rs.getString("file_name"),
            rs.getString("sha1"),
            nullableLong(rs, "file_size"),
            nullableLong(rs, "file_modified"),
            nullableInt(rs, "major_version"),
            nullableLong(rs, "version_seq"),
            nullableBoolean(rs, "has_signature"),
            nullableBoolean(rs, "has_sources"),
            nullableBoolean(rs, "has_javadoc"),
            rs.getString("name"));
    }

    private static Long nullableLong(ResultSet rs, String column) throws SQLException {
        long value = rs.getLong(column);
        return rs.wasNull() ? null : value;
    }

    private static Integer nullableInt(ResultSet rs, String column) throws SQLException {
        int value = rs.getInt(column);
        return rs.wasNull() ? null : value;
    }

    /** SQLite has no boolean type: the loader stores 0 and 1. */
    private static Boolean nullableBoolean(ResultSet rs, String column) throws SQLException {
        int value = rs.getInt(column);
        return rs.wasNull() ? null : value != 0;
    }
}
