package aie.ports;

import java.time.Duration;
import java.util.Optional;

/**
 * Hands work to the workers (blueprint 11.3): it runs soon on one of them, and again until that says it is over.
 *
 * <p>It takes part in no transaction, as what is behind it may one day be no database. So what a job is about is written
 * after the job was handed over, and a job that comes before it waits for it a while.
 */
public interface JobPort {

    /**
     * Hands a tenant's job over. Once this returns, a worker will run it, whatever becomes of this instance. The same job
     * twice is one.
     *
     * @param ahead how many jobs of this type the tenant has under way already. The more, the later is this one's turn among those of all
     *     tenants, so however many one tenant starts, the first of another comes next (blueprint 11.3)
     * @param line the line that it waits in
     * @throws DatabaseException when it could not be handed over; it may have been all the same
     */
    void schedule(String tenantId, String jobId, int ahead, Line line);

    /** Jobs of one line never wait for those of another. */
    enum Line {
        ORDINARY,
        /** For jobs that wait for minutes until a file is read, outside the engine ({@link ParserPort}). */
        FILES
    }

    /** What a worker does with the jobs handed over. */
    @FunctionalInterface
    interface Runner {

        /**
         * Runs the job once. Returns how long to wait before it runs again, or empty when it is over. No wait at all is for one that
         * did a part of its work: it waits for its turn alone, which comes later with each part, as if its tenant had started one more.
         */
        Optional<Duration> run(String tenantId, String jobId);
    }
}
