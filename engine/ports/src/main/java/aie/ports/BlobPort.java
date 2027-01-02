package aie.ports;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Path;
import java.util.Optional;

/**
 * Keeps whole files outside the database (ADR-0007 rule 8). Each belongs to a tenant, and nobody reaches it but by that
 * tenant and its name. It takes part in no transaction, and is called in none (A-14): what the database says of a file is
 * written before the file comes and after it has gone, so that none is left that nothing knows of.
 */
public interface BlobPort {

    /**
     * Keeps a file, in place of one of the same name. Another reader sees all of it or none.
     *
     * @param name letters, digits and underscores
     * @throws BlobException when it could not be kept. Some of it may be there all the same
     */
    void put(String tenantId, String name, Path file);

    /**
     * The file from its start, or empty when it is not there. Whoever gets it closes it.
     *
     * @throws BlobException when the storage does not answer
     */
    Optional<InputStream> open(String tenantId, String name) throws IOException;

    /**
     * Removes a file. One that is not there is none to remove.
     *
     * @throws BlobException when the storage does not answer
     */
    void remove(String tenantId, String name);
}
