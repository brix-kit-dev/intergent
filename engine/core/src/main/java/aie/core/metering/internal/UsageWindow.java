package aie.core.metering.internal;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * A tenant's uses in a window of time, for a query to sum (point 55-1). The whole hours of the window are read from {@code
 * metering_usage_hours}, which has the uses of each added up, and what is left at its ends, less than an hour at each, from
 * {@code metering_usage} itself. So the sums are exactly those of the uses, while what they cost to read depends on the
 * hours, the applications and their models, and not on the calls made: a month that starts on the hour reads no use at all.
 * The calls that began in the window and whose end is not recorded are in it too, with their estimates (point 120).
 *
 * @param from when the window starts, this moment included
 * @param to when it ends, this moment left out
 */
record UsageWindow(Instant from, Instant to) {

    private static final String COLUMNS = "application_id, paid_by, model, input_tokens, output_tokens, cost_usd";
    private static final String HOURS = "SELECT " + COLUMNS
            + " FROM metering_usage_hours WHERE tenant_id = ? AND hour >= ? AND hour < ?";
    private static final String USES = "SELECT " + COLUMNS
            + " FROM metering_usage WHERE tenant_id = ? AND created_at >= ? AND created_at < ?";
    private static final String OPEN_CALLS = "SELECT " + COLUMNS
            + " FROM metering_open_calls WHERE tenant_id = ? AND opened_at >= ? AND opened_at < ?";

    /** One stretch of the window, and what it is read with. */
    private record Part(String rows, Instant from, Instant to) {
    }

    /**
     * What to select from: the rows to sum, with the columns application_id, paid_by, model, input_tokens, output_tokens and
     * cost_usd. Its arguments are the first of {@link #arguments}.
     */
    String rows() {
        return parts().stream().map(Part::rows).collect(Collectors.joining(" UNION ALL ", "(", ") AS used"));
    }

    /** The arguments of {@link #rows} for this tenant, and then those of the rest of the query. */
    Object[] arguments(String tenantId, Object... rest) {
        Stream<Object> ofTheRows = parts().stream().flatMap(part -> Stream.of(tenantId, part.from(), part.to()));
        return Stream.concat(ofTheRows, Stream.of(rest)).toArray();
    }

    /**
     * What is left before the first whole hour, the whole hours, and what is left after the last, where there is any, or the
     * window as it is, when it holds no whole hour; and the open calls of the whole window.
     */
    private List<Part> parts() {
        Instant firstHour = from.truncatedTo(ChronoUnit.HOURS);
        if (firstHour.isBefore(from)) {
            firstHour = firstHour.plus(1, ChronoUnit.HOURS);
        }
        Instant afterLastHour = to.truncatedTo(ChronoUnit.HOURS);
        Part openCalls = new Part(OPEN_CALLS, from, to);
        if (!firstHour.isBefore(afterLastHour)) {
            return List.of(new Part(USES, from, to), openCalls);
        }
        return Stream.of(
                        new Part(USES, from, firstHour),
                        new Part(HOURS, firstHour, afterLastHour),
                        new Part(USES, afterLastHour, to),
                        openCalls)
                .filter(part -> part.from().isBefore(part.to())).toList();
    }
}
