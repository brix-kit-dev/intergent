package aie.core.jobs.api;

import aie.core.tenancy.api.ApiKeyLookup.Owner;
import aie.ports.JobPort.Line;
import java.time.Instant;
import java.util.Optional;

/** The work that an application started and no request waits for (blueprint 11.3). */
public interface Jobs {

    /**
     * Starts a job and returns its ID. A worker may be at it before this returns, so what it is about is written next, with
     * that ID: the job waits for it a while, and is canceled when it does not come ({@link JobHandler.Outcome#MISSING}).
     *
     * @param type the {@link JobHandler#type()} of who does it
     * @param line the line that it waits in
     */
    String start(Owner caller, String type, Line line);

    /** Starts a job in the ordinary line. */
    default String start(Owner caller, String type) {
        return start(caller, type, Line.ORDINARY);
    }

    /**
     * Ends the caller's application's job as canceled, as what it is about is gone or has a newer job. One that has ended
     * stays as it is. A run that is under way goes on, and finds nothing to do.
     */
    void cancel(Owner caller, String jobId);

    /** The caller's application's job, or empty. A job is kept for {@value #KEPT_DAYS} days. */
    Optional<Job> find(Owner caller, String jobId);

    /** How long a job can be read after it was started. */
    int KEPT_DAYS = 30;

    /**
     * A job as it stands.
     *
     * @param finishedAt when it ended, or null while it has not
     * @param errorCode why it failed, a code of blueprint 6.10, or null
     */
    record Job(String jobId, String type, Status status, Instant createdAt, Instant finishedAt, String errorCode) {
    }

    enum Status {
        QUEUED, RUNNING, SUCCEEDED, FAILED, CANCELED;

        /** Whether it is still to end. */
        public boolean underWay() {
            return this == QUEUED || this == RUNNING;
        }
    }
}
