package aie.core.jobs.api;

/**
 * Does the jobs of one type. A job may run again after it ended, and twice at once when a worker went silent, so each step
 * must bear that (blueprint 11.3).
 */
public interface JobHandler {

    /** The type of its jobs, such as {@code document_ingestion}. */
    String type();

    /** Does the job. Whatever it throws, the job is tried again a little later, a few times. */
    Outcome run(String tenantId, String jobId);

    enum Outcome {
        /** It is done, now or by a run before. */
        DONE,
        /** A part of it is done, and the next run, which comes as soon as the jobs of others leave room, does more. */
        MORE,
        /** It could do nothing now, for a reason that is not its own and passes, so it looks again later, however long it takes. */
        LATER,
        /**
         * What it is about is not there. Just after the job started it may still be on its way; later, something newer took
         * its place, or it was removed, and the job is canceled.
         */
        MISSING
    }
}
