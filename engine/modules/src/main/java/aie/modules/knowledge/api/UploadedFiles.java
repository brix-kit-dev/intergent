package aie.modules.knowledge.api;

import aie.core.tenancy.api.ApiKeyLookup.Owner;
import java.nio.file.Path;
import java.time.Instant;

/**
 * The files that hosts upload, each to become one document (ADR-0007, rule 8). {@link Documents#push} makes that of it. A file
 * that none has taken goes after a day, and one that has been taken goes with the last version that is made of it.
 */
public interface UploadedFiles {

    /** 50 MiB. */
    long MAX_SIZE = 50L * 1024 * 1024;
    /** What the files of one application may have in all: 10 GiB. */
    long MAX_IN_ALL = 10L * 1024 * 1024 * 1024;
    int MAX_NAME = 255;

    /** Keeps a file that has come whole. */
    Kept keep(Owner caller, Upload upload);

    /** How many bytes the files of the caller's application have, of {@link #MAX_IN_ALL}. */
    long size(Owner caller);

    /**
     * What has come.
     *
     * @param hash the SHA-256 of what it holds, in hexadecimal digits
     * @param content where it is, which is the caller's to delete
     */
    record Upload(String name, FileFormat format, long size, String hash, Path content) {
    }

    /** @param expiresAt when it goes, unless a document has taken it by then */
    record UploadedFile(String id, String name, long size, Instant expiresAt) {
    }

    sealed interface Kept {

        record Done(UploadedFile file) implements Kept {
        }

        /** With it the application's files would have more than {@link #MAX_IN_ALL}, so it was not kept. */
        record OverLimit(long size) implements Kept {
        }

        /** The storage of files did not take it, so it was not kept. The same may come again a moment later. */
        record NoStorage() implements Kept {
        }
    }
}
