package aie.core.jobs.api;

/**
 * Does the jobs of one type. A job may run again after it ended, and twice at once when a worker went silent, so each step
 * must bear that (blueprint 11.3).
 */
public interface JobHandler {

    /** The type of its jobs, such as {@code document_ingestion}. */
    String type();

    /** Does the job. Whatever it throws but {@link Failed}, the job is tried again a little later, a few times. */
    Outcome run(String tenantId, String jobId);

    /** Ends the job as failed at once, as another run would fare no better. What is thrown holds no stack, as nothing broke. */
    final class Failed extends RuntimeException {

        private static final long serialVersionUID = 1L;

        private final String code;

        /** @param code why, of blueprint 6.10, for whoever started the job */
        public Failed(String code) {
            super(code, null, false, false);
            this.code = code;
        }

        public String code() {
            return code;
        }
    }

    enum Outcome {
        /** It is done, now or by a run before. */
        DONE,
        /** A part of it is done, and the next run does more. Each part puts it behind others, as if its tenant had started one more job. */
        MORE,
        /** It could do nothing now, for a reason that is not its own and passes, so it looks again later, however long it takes. */
        LATER,
        /** It waits for its turn, as others like it are under way, and looks again soon. */
        BUSY,
        /**
         * What it is about is not there. Just after the job started it may still be on its way; later, something newer took
         * its place, or it was removed, and the job is canceled.
         */
        MISSING
    }
}
