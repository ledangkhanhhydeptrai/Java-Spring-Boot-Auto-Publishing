import org.flywaydb.core.Flyway;
import java.nio.file.Path;

/** Disposable CI database only. Never starts the SocialHub application. */
public class FlywayCheck {
    public static void main(String[] args) {
        if (args.length != 2 || !"true".equals(System.getenv("GITHUB_ACTIONS"))
                || !"github-hosted".equals(System.getenv("RUNNER_ENVIRONMENT"))) {
            throw new IllegalStateException("CI fixture only");
        }
        var flyway = Flyway.configure()
                .dataSource("jdbc:postgresql://127.0.0.1:55460/socialhub_migration_test", "fixture", "fixture-only")
                .locations("filesystem:" + Path.of(args[1]).toAbsolutePath())
                .cleanDisabled(true)
                .load();
        switch (args[0]) {
            case "migrate" -> flyway.migrate();
            case "validate" -> flyway.validate();
            default -> throw new IllegalArgumentException("Unknown operation");
        }
    }
}
