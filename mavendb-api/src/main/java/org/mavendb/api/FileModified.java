package org.mavendb.api;

/**
 * When a file was last modified.
 *
 * @param fileName     The file name asked about
 * @param fileModified Last modified, milliseconds since 1970-01-01 UTC
 * @param exactMatch   True if a file of this name exists; false if the date is the newest of the files of the
 *                     same version with a classifier, like <code>epoll-4.1-linux-x86_64.jar</code> for
 *                     <code>epoll-4.1.jar</code>
 */
public record FileModified(String fileName, Long fileModified, boolean exactMatch) {
}
