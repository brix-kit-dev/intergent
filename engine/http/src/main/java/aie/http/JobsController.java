package aie.http;

import aie.core.jobs.api.Jobs;
import aie.core.tenancy.api.ApiKeyLookup.Owner;
import aie.http.api.JobsApi;
import jakarta.servlet.http.HttpServletRequest;
import java.time.ZoneOffset;
import java.util.Locale;
import java.util.Objects;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/** The jobs operation of the contract (point 144): how a job of the caller's application stands. Server keys only (S-10). */
@RestController
class JobsController implements JobsApi {

    /** The contract's JobId. */
    private static final Pattern JOB_ID = Pattern.compile("job_[0-9A-Za-z]{1,60}");
    private static final String JOB_ID_RULE = "job_id must be job_ followed by 1 to 60 letters or digits";

    private final Jobs jobs;
    private final HttpServletRequest request;

    JobsController(Jobs jobs, HttpServletRequest request) {
        this.jobs = jobs;
        this.request = request;
    }

    @Override
    public ResponseEntity<aie.http.api.model.Job> getJob(String jobId, @Nullable String engineVersion,
            @Nullable String traceparent, @Nullable String onBehalfOf) {
        if (!JOB_ID.matcher(jobId).matches()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, JOB_ID_RULE);
        }
        Owner caller = Objects.requireNonNull((Owner) request.getAttribute(ApiKeyFilter.CALLER), "No caller on a /v1 request");
        return jobs.find(caller, jobId).map(job -> ResponseEntity.ok(shown(job)))
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
    }

    private static aie.http.api.model.Job shown(Jobs.Job job) {
        return new aie.http.api.model.Job(job.jobId(), job.type(), job.status().name().toLowerCase(Locale.ROOT),
                job.createdAt().atOffset(ZoneOffset.UTC))
                .finishedAt(job.finishedAt() == null ? null : job.finishedAt().atOffset(ZoneOffset.UTC))
                .errorCode(job.errorCode());
    }
}
