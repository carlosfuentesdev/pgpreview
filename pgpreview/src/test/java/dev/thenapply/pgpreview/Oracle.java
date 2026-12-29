package dev.thenapply.pgpreview;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.StringWriter;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.postgresql.PGConnection;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.DockerImageName;

/**
 * A second opinion that shares no code with the tool: its own server, no Flyway, no journal. It
 * dumps whole tables with COPY before and after, and counts lines that came and went.
 */
final class Oracle {
  private static final Map<String, GenericContainer<?>> SERVERS = new ConcurrentHashMap<>();
  private static final AtomicInteger NEXT = new AtomicInteger();

  private Oracle() {}

  static void check(String image, String before, String after, PreviewReport report) {
    try {
      var server = SERVERS.computeIfAbsent(image, i -> {
        var c = new GenericContainer<>(DockerImageName.parse(i)).withEnv("POSTGRES_PASSWORD", "oracle").withExposedPorts(5432).withCommand("postgres", "-c", "fsync=off")
            .waitingFor(Wait.forLogMessage(".*database system is ready to accept connections.*\\s", 2));
        c.start();
        return c;
      });
      String url = "jdbc:postgresql://" + server.getHost() + ":" + server.getMappedPort(5432) + "/";
      String db = "o" + NEXT.incrementAndGet();
      try (Connection c = DriverManager.getConnection(url + "postgres", "postgres", "oracle"); Statement s = c.createStatement()) {
        s.execute("CREATE DATABASE " + db);
      }
      Map<String, List<String>> a;
      Map<String, List<String>> b;
      try (Connection c = DriverManager.getConnection(url + db, "postgres", "oracle"); Statement s = c.createStatement()) {
        s.execute(before);
        a = dump(c);
        if (after.contains("CONCURRENTLY")) {
          s.execute(after);
        } else {
          c.setAutoCommit(false);
          s.execute(after);
          c.commit();
          c.setAutoCommit(true);
        }
        b = dump(c);
      }
      // Rows that are not the same line any more, table by table. An updated row is one of each.
      Set<String> names = new TreeSet<>(a.keySet());
      names.addAll(b.keySet());
      Set<String> renamed = new TreeSet<>();
      report.schema().stream().filter(c -> c.kind().equals("column") || c.action() == PreviewReport.SchemaAction.RENAMED).forEach(c -> {
        renamed.add(table(c.name(), c.kind()));
        if (c.action() == PreviewReport.SchemaAction.RENAMED) renamed.add(table(c.before(), c.kind()));
      });
      for (String t : names) {
        if (renamed.contains(t)) continue; // Lines are not comparable when the columns or the name change.
        List<String> gone = new ArrayList<>(a.getOrDefault(t, List.of()));
        List<String> come = new ArrayList<>(b.getOrDefault(t, List.of()));
        for (String line : a.getOrDefault(t, List.of())) if (come.remove(line)) gone.remove(line);
        var said = report.table(t);
        assertEquals(gone.size(), said.map(x -> x.updated() + x.deleted()).orElse(0L), "rows that left " + t);
        assertEquals(come.size(), said.map(x -> x.updated() + x.inserted()).orElse(0L), "rows that came to " + t);
      }
    } catch (Exception e) {
      throw new AssertionError("The oracle could not decide", e);
    }
  }

  private static String table(String name, String kind) {
    return (kind.equals("column") ? name.substring(0, name.lastIndexOf('.')) : name).replace("\"", "");
  }

  private static Map<String, List<String>> dump(Connection c) throws Exception {
    Map<String, List<String>> out = new TreeMap<>();
    List<String[]> tables = new ArrayList<>();
    try (Statement s = c.createStatement(); ResultSet r = s.executeQuery("SELECT tablename, format('%I', tablename) FROM pg_tables WHERE schemaname = 'public' AND NOT EXISTS (SELECT 1 FROM pg_partitioned_table WHERE partrelid = format('%I', tablename)::regclass)")) {
      while (r.next()) tables.add(new String[] {r.getString(1), r.getString(2)});
    }
    for (String[] t : tables) {
      StringWriter w = new StringWriter();
      c.unwrap(PGConnection.class).getCopyAPI().copyOut("COPY " + t[1] + " TO STDOUT", w);
      out.put(t[0], w.toString().lines().toList());
    }
    return out;
  }
}
