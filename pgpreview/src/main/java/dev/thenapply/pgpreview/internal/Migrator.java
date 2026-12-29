package dev.thenapply.pgpreview.internal;

import dev.thenapply.pgpreview.PgPreviewException;
import dev.thenapply.pgpreview.PreviewReport.Failure;
import dev.thenapply.pgpreview.internal.Servers.Server;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.CoreMigrationType;
import org.flywaydb.core.api.FlywayException;
import org.flywaydb.core.api.MigrationVersion;
import org.flywaydb.core.api.callback.Callback;
import org.flywaydb.database.postgresql.PostgreSQLConfigurationExtension;

/** Runs migrations with the project's own Flyway, only through its open source API. */
final class Migrator {
  private static final Pattern LINE = Pattern.compile("(?m)^Line\\s*:\\s*(\\d+)");
  private static final Pattern MESSAGE = Pattern.compile("(?m)^Message\\s*:\\s*(.+)$");

  private final Settings settings;

  Migrator(Settings settings) {
    this.settings = settings;
  }

  private Flyway flyway(Server server, List<Path> folders, Callback watcher, String target) {
    List<String> locations = new ArrayList<>();
    folders.forEach(f -> locations.add("filesystem:" + f.toAbsolutePath()));
    settings.javaPackages().forEach(p -> locations.add("classpath:" + p));
    var f = Flyway.configure(settings.classLoader())
        .dataSource(server.url(Servers.DATABASE), settings.superuser() ? Servers.WATCHER : Servers.OWNER, server.password())
        .locations(locations.toArray(String[]::new))
        .placeholders(settings.placeholders())
        .placeholderReplacement(settings.placeholderReplacement())
        .table(settings.historyTable())
        .outOfOrder(settings.outOfOrder())
        .mixed(settings.mixed());
    if (!settings.schemas().isEmpty()) f.schemas(settings.schemas().toArray(String[]::new));
    // Its lock would make CREATE INDEX CONCURRENTLY wait forever, and nobody else uses this database.
    f.getConfigurationExtension(PostgreSQLConfigurationExtension.class).setTransactionalLock(false);
    if (settings.version() != null) f.repeatableSqlMigrationPrefix("left out by pgpreview");
    if (target != null) f.target(target);
    if (watcher != null) f.callbacks(watcher);
    return f.load();
  }

  /** Runs what is already on the base branch, and returns how many migrations that was. */
  int runBaseline(Server server) {
    if (settings.version() == null) {
      return settings.baseline().isEmpty() ? 0 : flyway(server, settings.baseline(), null, null).migrate().migrationsExecuted;
    }
    MigrationVersion wanted = MigrationVersion.fromVersion(settings.version());
    MigrationVersion last = null;
    boolean found = false;
    for (var m : flyway(server, settings.candidate(), null, null).info().all()) {
      if (m.getVersion() == null) continue;
      int order = m.getVersion().compareTo(wanted);
      found |= order == 0;
      if (order < 0 && (last == null || m.getVersion().compareTo(last) > 0)) last = m.getVersion();
    }
    if (!found) throw new PgPreviewException("There is no migration with version " + settings.version() + ".");
    return last == null ? 0 : flyway(server, settings.candidate(), null, last.getVersion()).migrate().migrationsExecuted;
  }

  /** Runs the new ones; a migration that fails is a result, not an error. */
  Failure tryRun(Server server, Callback watcher) {
    Flyway flyway = flyway(server, settings.candidate(), watcher, settings.version());
    try {
      flyway.migrate();
      return null;
    } catch (FlywayException e) {
      String text = String.valueOf(e.getMessage());
      StringBuilder all = new StringBuilder(text);
      for (Throwable t = e.getCause(); t != null; t = t.getCause()) all.append('\n').append(t.getMessage());
      Matcher line = LINE.matcher(all);
      Matcher message = MESSAGE.matcher(all);
      return new Failure(script(flyway), line.find() ? Integer.parseInt(line.group(1)) : 0,
          message.find() ? message.group(1).strip() : text.strip());
    }
  }

  /** The first migration still pending is the one that failed. */
  private static String script(Flyway flyway) {
    var info = flyway.info();
    for (var m : info.all()) if (m.getState().isFailed()) return m.getScript();
    var pending = info.pending();
    return pending.length == 0 ? null : pending[0].getScript();
  }

  static boolean isJava(org.flywaydb.core.api.MigrationInfo m) {
    return m.getType() == CoreMigrationType.JDBC;
  }

  static String version() {
    String v = Flyway.class.getPackage().getImplementationVersion();
    return v == null ? "" : v;
  }
}
