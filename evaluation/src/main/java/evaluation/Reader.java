package evaluation;

import java.io.StringWriter;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.flywaydb.core.Flyway;
import org.flywaydb.database.postgresql.PostgreSQLConfigurationExtension;
import org.postgresql.PGConnection;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.DockerImageName;

/**
 * The independent reader: its own server, plain Flyway without callbacks, whole tables written with
 * COPY. It shares no code with the tool, and only says how many rows left and came in each table.
 */
final class Reader implements AutoCloseable {
  /** @param gone rows whose text is no longer there; an updated row counts on both sides */
  record Change(long gone, long come) {}

  private final GenericContainer<?> server;
  private final Path folder;

  Reader(String image, List<String> roles, Path folder) throws SQLException {
    this.folder = folder;
    server = new GenericContainer<>(DockerImageName.parse(image).asCompatibleSubstituteFor("postgres")).withEnv("POSTGRES_PASSWORD", "reader").withExposedPorts(5432)
        .withCommand("postgres", "-c", "fsync=off").waitingFor(Wait.forLogMessage(".*database system is ready to accept connections.*\\s", 2));
    server.start();
    try (Connection c = connect("postgres"); Statement s = c.createStatement()) {
      for (String r : roles) s.execute("CREATE ROLE " + r);
      s.execute("CREATE DATABASE now");
    }
  }

  private Connection connect(String db) throws SQLException {
    return DriverManager.getConnection(url(db), "postgres", "reader");
  }

  private String url(String db) {
    return "jdbc:postgresql://" + server.getHost() + ":" + server.getMappedPort(5432) + "/" + db;
  }

  /** Applies up to this version and compares with the state before. */
  Map<String, Change> next(String version) throws Exception {
    try (Connection c = connect("postgres"); Statement s = c.createStatement()) {
      s.execute("DROP DATABASE IF EXISTS before WITH (FORCE)");
      s.execute("CREATE DATABASE before TEMPLATE now");
    }
    var f = Flyway.configure().dataSource(url("now"), "postgres", "reader").locations("filesystem:" + folder).placeholderReplacement(false).target(version);
    f.getConfigurationExtension(PostgreSQLConfigurationExtension.class).setTransactionalLock(false);
    f.load().migrate();
    try (Connection a = connect("before"); Connection b = connect("now")) {
      return compare(tables(a), tables(b), a, b);
    }
  }

  private record Table(String name, Map<Integer, String> columns) {}

  private static Map<Long, Table> tables(Connection c) throws SQLException {
    Map<Long, Table> out = new TreeMap<>();
    try (Statement s = c.createStatement(); ResultSet r = s.executeQuery("SELECT c.oid, c.oid::regclass::text, a.attnum, quote_ident(a.attname) FROM pg_class c JOIN pg_attribute a ON a.attrelid = c.oid"
        + " WHERE c.relkind = 'r' AND c.oid >= 16384 AND c.relname <> 'flyway_schema_history' AND a.attnum > 0 AND NOT a.attisdropped ORDER BY 1, 3")) {
      while (r.next()) out.computeIfAbsent(r.getLong(1), k -> new Table(text(r), new LinkedHashMap<>())).columns().put(r.getInt(3), r.getString(4));
    }
    return out;
  }

  private static String text(ResultSet r) {
    try {
      return r.getString(2);
    } catch (SQLException e) {
      throw new IllegalStateException(e);
    }
  }

  private static Map<String, Change> compare(Map<Long, Table> before, Map<Long, Table> after, Connection a, Connection b) throws Exception {
    Map<String, Change> out = new TreeMap<>();
    for (var e : before.entrySet()) {
      Table x = e.getValue();
      Table y = after.get(e.getKey());
      List<Integer> shared = new ArrayList<>(x.columns().keySet());
      if (y != null) shared.retainAll(y.columns().keySet());
      Map<String, Integer> bag = new HashMap<>();
      long gone = 0;
      long come = 0;
      for (String l : dump(a, x, shared)) bag.merge(l, 1, Integer::sum);
      if (y != null) for (String l : dump(b, y, shared)) bag.merge(l, -1, Integer::sum);
      for (int n : bag.values()) {
        if (n > 0) gone += n;
        else come -= n;
      }
      if (gone + come > 0) out.put((y == null ? x : y).name(), new Change(gone, come));
    }
    for (var e : after.entrySet()) {
      if (before.containsKey(e.getKey())) continue;
      long n = dump(b, e.getValue(), List.copyOf(e.getValue().columns().keySet())).size();
      if (n > 0) out.merge(e.getValue().name(), new Change(0, n), (p, q) -> new Change(p.gone() + q.gone(), p.come() + q.come()));
    }
    return out;
  }

  private static List<String> dump(Connection c, Table t, List<Integer> columns) throws Exception {
    if (columns.isEmpty()) return List.of();
    StringWriter w = new StringWriter();
    c.unwrap(PGConnection.class).getCopyAPI().copyOut("COPY (SELECT " + String.join(", ", columns.stream().map(t.columns()::get).toList()) + " FROM ONLY " + t.name() + ") TO STDOUT", w);
    return w.toString().lines().toList();
  }

  @Override
  public void close() {
    server.stop();
  }
}
