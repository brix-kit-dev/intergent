package aie.guard.supply;

import aie.guard.supply.DependencyLock.Entry;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * The S-8 and S-9 checks that need a finished clean build. {@code engine/verify.sh} runs this class.
 *
 * <p>{@code check-downloads} is the eval gate's (M3-13-3): {@code engine/evals.sh} builds only what the eval run needs,
 * and the step that then holds the eval key runs only files the lock records, of versions that have waited 7 days.
 *
 * <p>The repository argument must hold only what that build downloaded, so never pass {@code ~/.m2}.
 */
public final class SupplyCheck {

    private static final int EXIT_FAILED = 1;
    private static final int EXIT_USAGE = 2;

    private SupplyCheck() {
    }

    public static void main(String[] args) throws IOException {
        int status = run(args, CentralDates.CENTRAL);
        if (status != 0) {
            System.exit(status);
        }
    }

    /**
     * Runs one command and gives its exit status: 0 when it passed, 1 when it found problems, 2 for bad arguments.
     * check-downloads reads the release dates from {@code central}.
     */
    static int run(String[] args, String central) throws IOException {
        if (args.length != 3 || !List.of("check", "write-lock", "check-downloads").contains(args[0])) {
            System.err.println("Usage: SupplyCheck check|write-lock|check-downloads <engine directory> <clean repository>");
            return EXIT_USAGE;
        }
        Path engine = Path.of(args[1]);
        Path repository = Path.of(args[2]);
        Path lock = engine.resolve("dependency-lock.txt");
        if (args[0].equals("write-lock")) {
            DependencyLock.write(lock, DependencyLock.scan(repository));
            return 0;
        }
        List<String> problems = args[0].equals("check") ? check(engine, lock, repository) : downloads(engine, repository, central);
        problems.forEach(System.err::println);
        return problems.isEmpty() ? 0 : EXIT_FAILED;
    }

    /**
     * Every file a smaller build downloaded is in the lock with the same hash, and each of their versions has waited 7
     * days, unless a person approved it, as verify.sh holds the whole lock to (S-8). So a version too new to trust cannot
     * run beside the eval key on the push that brings it in, before verify.sh reports it. The licenses stay verify.sh's,
     * since they are about what engine.jar ships. An empty repository fails, since then nothing was checked.
     */
    static List<String> downloads(Path engine, Path repository, String central) throws IOException {
        List<Entry> downloaded = DependencyLock.scan(repository);
        List<Entry> locked = DependencyLock.read(engine.resolve("dependency-lock.txt"));
        List<String> problems = new ArrayList<>(DependencyLock.unlocked(locked, downloaded));
        if (downloaded.isEmpty()) {
            problems.add("S-8: nothing was downloaded into " + repository + ", so nothing was checked");
        }
        System.out.println("S-8 downloads: " + downloaded.size() + " files checked against the lock");

        Map<String, String> versions = ReleaseAge.versions(downloaded.stream().map(Entry::path).toList());
        problems.addAll(ReleaseAge.violations(
                versions,
                CentralDates.published(versions.values(), central, CentralDates.RETRY_DELAY, System.err),
                ReleaseAge.readExceptions(engine.resolve("release-age-exceptions.txt")),
                Instant.now()));
        System.out.println("S-8 release age: " + versions.size() + " versions checked");
        return problems;
    }

    private static List<String> check(Path engine, Path lock, Path repository) throws IOException {
        List<Entry> locked = DependencyLock.read(lock);
        List<String> problems = new ArrayList<>(DependencyLock.differences(locked, DependencyLock.scan(repository)));
        System.out.println("S-8 lock: " + locked.size() + " files checked");

        Map<String, String> versions = ReleaseAge.versions(locked.stream().map(Entry::path).toList());
        problems.addAll(ReleaseAge.violations(
                versions,
                CentralDates.published(versions.values()),
                ReleaseAge.readExceptions(engine.resolve("release-age-exceptions.txt")),
                Instant.now()));
        System.out.println("S-8 release age: " + versions.size() + " versions checked");

        problems.addAll(EngineLicenses.violations(
                engine.resolve("app/target/engine.jar"),
                locked,
                repository,
                EngineLicenses.readPolicy(engine.resolve("license-policy.txt"))));
        System.out.println("S-9 licenses: engine.jar checked");
        return problems;
    }
}
