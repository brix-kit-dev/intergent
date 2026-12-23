package aie.app;

/** The only main class. It picks the role and starts it. */
public final class EngineApplication {

    static final int EXIT_FAILED = 1;
    static final int EXIT_USAGE = 2;
    static final int EXIT_NOT_IMPLEMENTED = 3;

    private EngineApplication() {
    }

    public static void main(String[] args) {
        CarrierThreads.allowEnough(CarrierThreads.JAVA);
        int code = launch(args);
        if (code != 0) {
            System.exit(code);
        }
    }

    static int launch(String[] args) {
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

    private static int notImplemented(EngineRole role) {
        System.err.println("Role " + role.argument() + " is not implemented yet.");
        return EXIT_NOT_IMPLEMENTED;
    }
}
