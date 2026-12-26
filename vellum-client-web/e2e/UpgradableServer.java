import com.humanfactor.emf.repository.launch.ServerLauncher;
import com.humanfactor.emf.repository.migration.AttributeRenameMigration;
import com.humanfactor.emf.repository.migration.MigrationStrategy;
import com.humanfactor.emf.repository.model.Project;
import com.humanfactor.emf.repository.security.Credentials;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Optional;

/**
 * The packaged server with migrations registered, for {@code run-model-upgrade.mjs} and
 * {@code run-operator-console.mjs}, which runs them from the console. A packaged server has none of its own: a migration is code, which an embedder registers, and this is the smallest embedder there is. Run as a source
 * file on the dist's own class path, so it is the shipped server that upgrades the project.
 *
 * <p>Each line on stdin names a project to upgrade ({@code title} becomes {@code name}); the answer is one line on
 * stdout, {@code UPGRADED <project> <version>} or {@code FAILED <project> <reason>}.
 */
public final class UpgradableServer {

    private static final String FROM = "http://example.org/library/1.0.0";
    private static final String TO = "http://example.org/library/2.0.0";

    public static void main(String[] args) throws Exception {
        AttributeRenameMigration rename = new AttributeRenameMigration("title", "name");
        try (ServerLauncher.Node node = ServerLauncher.launch(ServerLauncher.Config.fromEnvironment())) {
            node.admin().withMigration("title-to-name", new MigrationStrategy() {
                @Override
                public Project migrate(Project state) {
                    return rename.migrate(state);
                }

                @Override
                public Optional<String> targetMetamodelId() {
                    return Optional.of(TO);
                }
            });
            node.admin().withMigration("library-2", new MigrationStrategy() {
                @Override
                public Project migrate(Project state) {
                    return rename.migrate(state);
                }

                @Override
                public Optional<String> sourceMetamodelId() {
                    return Optional.of(FROM);
                }

                @Override
                public Optional<String> targetMetamodelId() {
                    return Optional.of(TO);
                }
            }).withMigration("slow", new MigrationStrategy() { // long enough for a console to see its job running
                @Override
                public Project migrate(Project state) {
                    try {
                        Thread.sleep(1500);
                    } catch (InterruptedException e) {
                        throw new IllegalStateException(e);
                    }
                    return rename.migrate(state);
                }

                @Override
                public Optional<String> sourceMetamodelId() {
                    return Optional.of(FROM);
                }

                @Override
                public Optional<String> targetMetamodelId() {
                    return Optional.of(TO);
                }
            }).withMigration("broken", new MigrationStrategy() {
                @Override
                public Project migrate(Project state) {
                    throw new IllegalStateException("no <b>shelf</b> for it");
                }

                @Override
                public Optional<String> sourceMetamodelId() {
                    return Optional.of(FROM);
                }

                @Override
                public Optional<String> targetMetamodelId() {
                    return Optional.of(TO);
                }
            });
            var operator = node.sessions().login(new Credentials("e2e", "e2epass")).id();
            BufferedReader in = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
            for (String project; (project = in.readLine()) != null; ) {
                try {
                    var version = node.admin().migrate(operator, project, "trunk", "title-to-name");
                    System.out.println("UPGRADED " + project + " " + version.id());
                } catch (RuntimeException e) {
                    System.out.println("FAILED " + project + " " + e);
                }
            }
        }
    }
}
