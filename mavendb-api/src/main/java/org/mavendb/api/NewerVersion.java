package org.mavendb.api;

/**
 * A version newer than the one asked about.
 *
 * @param groupId      Group
 * @param artifactId   Artifact
 * @param version      Newer version
 * @param fileModified Newest file of that version, milliseconds since 1970-01-01 UTC
 */
public record NewerVersion(String groupId, String artifactId, String version, Long fileModified) {
}
