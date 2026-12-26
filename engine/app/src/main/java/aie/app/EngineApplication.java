package aie.app;

/** The only main class. It picks the role and starts it. */
public final class EngineApplication {

    static final int EXIT_FAILED = 1;
    static final int EXIT_USAGE = 2;
    static final int EXIT_NOT_IMPLEMENTED = 3;

    private EngineApplication() {
    }

    public static void main(String[] args) {
        int code = launch(args);
        if (code != 0) {
            System.exit(code);
        }
    }

    static int launch(String[] args) {
        return launch(args, CarrierThreads.JAVA);
    }

    /** On this Java, such as 25. What the JDK reads as its first virtual thread starts is set before anything else. */
    static int launch(String[] args, int java) {
        CarrierThreads.allowEnough(java);
        try {
            RoleSettings.refuseAnotherLog();
        } catch (IllegalArgumentException e) {
            System.err.println("Startup refused: " + e.getMessage());
            return EXIT_FAILED;
        }
        EngineRole role;
        try {
            role = EngineRole.parse(args);
        } catch (IllegalArgumentException e) {
            System.err.println(e.getMessage());
            return EXIT_USAGE;
        }
        return switch (role) {
            case API -> ApiRole.run(args);
            case MIGRATE -> MigrateRole.run(args);
            case ADMIN -> AdminRole.run(args);
            case WORKER -> notImplemented(role);
        };
    }

    /** Says on standard error why a role failed, masked as a line of the log is (S-6, point 116), and gives its exit code. */
    static int failed(String why) {
        System.err.println(RedactingEncoder.redacted(why));
        return EXIT_FAILED;
    }

    private static int notImplemented(EngineRole role) {
        System.err.println("Role " + role.argument() + " is not implemented yet.");
        return EXIT_NOT_IMPLEMENTED;
    }
}
