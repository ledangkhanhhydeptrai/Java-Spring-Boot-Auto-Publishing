import org.flywaydb.core.Flyway;
import java.nio.file.Path;
public class FlywayV61Check {
    public static void main(String[] args){
        if(args.length!=2||!"true".equals(System.getenv("GITHUB_ACTIONS"))||!"github-hosted".equals(System.getenv("RUNNER_ENVIRONMENT")))throw new IllegalStateException("Disposable CI fixture only");
        var f=Flyway.configure().dataSource("jdbc:postgresql://127.0.0.1:55461/socialhub_oauth_test","fixture","fixture-only")
            .locations("filesystem:"+Path.of(args[1]).toAbsolutePath()).cleanDisabled(true).load();
        switch(args[0]){case "migrate" -> f.migrate();case "validate" -> f.validate();default -> throw new IllegalArgumentException();}
    }
}
