package dev.thenapply.pgpreview.internal;

import dev.thenapply.pgpreview.PreviewReport.Blocks;
import dev.thenapply.pgpreview.PreviewReport.LockTaken;
import dev.thenapply.pgpreview.PreviewReport.Migration;
import dev.thenapply.pgpreview.PreviewReport.StatementInfo;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Savepoint;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import org.flywaydb.core.api.callback.BaseCallback;
import org.flywaydb.core.api.callback.Context;
import org.flywaydb.core.api.callback.Event;

/**
 * Watches a migration from Flyway's own statement events.
 *
 * <p>Between statements it notes the position in the write-ahead log, the locks held and the
 * tables as the transaction sees them. Readings inside the transaction happen under a savepoint
 * that is always rolled back, so they leave no locks, no settings and no error behind.
 */
final class Watch extends BaseCallback implements AutoCloseable {
  /** Everything known right after one statement. */
  static final class Moment {
    int id;
    String migration;
    int line;
    String sql;
    String target;
    /** Start of its migration, for the first statement; what comes earlier belongs to the one before. */
    long from;
    long position;
    Map<Long, Tables.Table> tables;
    final Map<Long, List<Map<Integer, String>>> reread = new TreeMap<>();
    final Set<Long> sameOrder = new HashSet<>();
    List<LockTaken> locks = List.of();
    List<String> rewrites = new ArrayList<>();
    List<String> scans = new ArrayList<>();
    boolean sampled;
    boolean onEmpty;
  }

  private static final List<String> STRENGTH = List.of("AccessShareLock", "RowShareLock", "RowExclusiveLock",
      "ShareUpdateExclusiveLock", "ShareLock", "ShareRowExclusiveLock", "ExclusiveLock", "AccessExclusiveLock");

  final List<Migration> migrations = new ArrayList<>();
  final List<Moment> moments = new ArrayList<>();
  final Map<Integer, String> texts = new HashMap<>();
  final Map<String, String> sources = new HashMap<>();

  private final Connection watcher;
  private final Connection sampler;
  private final Settings settings;
  private final Map<Long, Tables.Table> first;
  private Map<Long, Tables.Table> tables;
  private Sql.Lines lines;
  private String current;
  private String pid;
  private long opening;
  private Set<String> held = Set.of();
  private Map<Long, long[]> counters = Map.of();
  private Sampling sampling;
  private Exception trouble;

  Watch(Connection watcher, Connection sampler, Settings settings, Map<Long, Tables.Table> before) {
    this.watcher = watcher;
    this.sampler = sampler;
    this.settings = settings;
    this.first = before;
    this.tables = before;
  }

  @Override
  public boolean supports(Event event, Context context) {
    return switch (event) {
      case BEFORE_EACH_MIGRATE, AFTER_EACH_MIGRATE, BEFORE_EACH_MIGRATE_STATEMENT, AFTER_EACH_MIGRATE_STATEMENT -> true;
      default -> false;
    };
  }

  @Override
  public String getCallbackName() {
    return "pgpreview";
  }

  @Override
  public void handle(Event event, Context context) {
    if (trouble != null) return;
    try {
      switch (event) {
        case BEFORE_EACH_MIGRATE -> begin(context);
        case BEFORE_EACH_MIGRATE_STATEMENT -> beforeStatement(context.getConnection());
        case AFTER_EACH_MIGRATE_STATEMENT -> after(context.getConnection(), context.getStatement().getSql());
        case AFTER_EACH_MIGRATE -> {
          if (Migrator.isJava(context.getMigrationInfo())) after(context.getConnection(), null);
        }
        default -> { }
      }
    } catch (SQLException | java.io.IOException | RuntimeException e) {
      trouble = e; // The migration goes on; the report fails later, with this as the cause.
    }
  }

  Exception trouble() {
    return trouble;
  }

  private void begin(Context context) throws SQLException, java.io.IOException {
    var info = context.getMigrationInfo();
    current = info.getScript();
    Connection c = context.getConnection();
    boolean java = Migrator.isJava(info);
    migrations.add(new Migration(current, info.getVersion() == null ? null : info.getVersion().getVersion(), java ? "JAVA" : "SQL", !c.getAutoCommit()));
    String text = "";
    if (!java && info.getPhysicalLocation() != null) {
      Path file = Path.of(info.getPhysicalLocation());
      if (Files.isRegularFile(file)) text = Files.readString(file);
    }
    sources.put(current, text);
    lines = new Sql.Lines(text);
    pid = String.valueOf(c.unwrap(org.postgresql.PGConnection.class).getBackendPID()); // Not a query: SET TRANSACTION may come first.
    held = Set.of();
    counters = Map.of();
    opening = position(watcher);
    if (java) beforeStatement(c);
  }

  private void beforeStatement(Connection c) throws SQLException {
    if (c.getAutoCommit()) sampling = new Sampling(sampler, pid);
  }

  private void after(Connection c, String sql) throws SQLException {
    Moment m = new Moment();
    m.id = moments.size() + 1;
    m.migration = current;
    m.sql = sql;
    m.line = sql == null ? 0 : lines.next(sql);
    m.target = sql == null ? null : Sql.target(sql);
    m.position = position(watcher);
    m.from = opening;
    opening = 0;
    texts.put(m.id, sql == null ? "" : sql);
    Set<String> now;
    if (sampling != null) {
      now = sampling.stop();
      sampling = null;
      m.sampled = true;
    } else {
      now = Sampling.read(watcher, pid);
    }
    m.tables = tables;
    // SET TRANSACTION must stay the first command, so nothing is read after a bare SET.
    if (sql == null || !Sql.kind(sql).equals("SET")) inside(c, m);
    m.locks = locks(now, m.tables);
    held = m.sampled ? Set.of() : now;
    moments.add(m);
    tables = m.tables;
  }

  private void inside(Connection c, Moment m) throws SQLException {
    boolean auto = c.getAutoCommit();
    if (auto) c.setAutoCommit(false);
    Savepoint sp = auto ? null : c.setSavepoint("pgpreview");
    try {
      Db.exec(c, "SET LOCAL ROLE NONE");
      Db.plainOutput(c, true);
      Map<Long, long[]> count = counters(c);
      m.tables = Tables.read(c, settings.historyTable());
      for (var t : m.tables.values()) {
        var was = tables.get(t.oid());
        long[] n = count.getOrDefault(t.oid(), new long[5]);
        long[] p = counters.getOrDefault(t.oid(), new long[5]);
        // A statement that already committed took its counters with it.
        boolean wrote = auto || n[1] != p[1] || n[2] != p[2] || n[3] != p[3];
        boolean moved = was != null && was.file() != t.file();
        boolean reshaped = was != null && !was.shape().equals(t.shape());
        boolean emptied = m.sql != null && Sql.kind(m.sql).equals("TRUNCATE");
        if (first.containsKey(t.oid()) && moved && !emptied) m.rewrites.add(t.display());
        if (first.containsKey(t.oid()) && n[0] != p[0] && m.sql != null && !Sql.worksOnRows(m.sql) && !emptied) m.scans.add(t.display());
        // TRUNCATE keeps the file of a table that was rewritten in the same transaction, and counts nothing.
        boolean cleared = p[4] > 0 && n[4] == 0;
        boolean blind = !t.followed() && (wrote || moved || cleared || was == null);
        if (blind || reshaped || (moved && !emptied)) {
          m.reread.put(t.oid(), Tables.rows(c, t));
          if (reshaped || moved) m.sameOrder.add(t.oid());
        }
      }
      m.onEmpty = m.sql != null && Sql.needsRows(m.sql) && worksOnEmpty(c, m);
      counters = m.reread.isEmpty() ? count : counters(c);
    } finally {
      if (sp != null) {
        c.rollback(sp);
        c.releaseSavepoint(sp);
      } else {
        c.rollback();
        c.setAutoCommit(true);
        counters = Map.of();
      }
    }
  }

  /** A statement that could lose data, or fail, but whose tables from before have no rows. */
  private boolean worksOnEmpty(Connection c, Moment m) throws SQLException {
    boolean some = false;
    for (var t : first.values()) {
      if (t.kind() != 'r' || !Sql.mentions(m.sql, t.name())) continue;
      some = true;
      var now = m.tables.get(t.oid());
      if (now != null && !"f".equals(Db.one(c, "SELECT EXISTS (SELECT 1 FROM ONLY " + now.sql() + ")"))) return false;
      if (now == null && hadRows.contains(t.oid())) return false;
    }
    return some;
  }

  /** Tables with rows when the migration began. */
  final Set<Long> hadRows = new HashSet<>();

  private static Map<Long, long[]> counters(Connection c) throws SQLException {
    Map<Long, long[]> out = new HashMap<>();
    for (var r : Db.query(c, "SELECT relid, seq_scan, n_tup_ins, n_tup_upd, n_tup_del, COALESCE(pg_catalog.pg_relation_size(relid), 0) AS size"
        + " FROM pg_catalog.pg_stat_xact_all_tables WHERE relid >= 16384")) {
      out.put(Long.parseLong(r.get("relid")), new long[] {Long.parseLong(r.get("seq_scan")), Long.parseLong(r.get("n_tup_ins")),
          Long.parseLong(r.get("n_tup_upd")), Long.parseLong(r.get("n_tup_del")), Long.parseLong(r.get("size"))});
    }
    return out;
  }

  private List<LockTaken> locks(Set<String> now, Map<Long, Tables.Table> after) {
    Map<String, String> strongest = new TreeMap<>();
    for (String l : now) {
      if (held.contains(l)) continue;
      long oid = Long.parseLong(l.substring(0, l.indexOf(' ')));
      String mode = l.substring(l.indexOf(' ') + 1);
      var t = first.get(oid); // A table born in this migration has nobody to block.
      if (t == null || !STRENGTH.contains(mode)) continue;
      var name = after.getOrDefault(oid, t).display();
      strongest.merge(name, mode, (a, b) -> STRENGTH.indexOf(a) >= STRENGTH.indexOf(b) ? a : b);
    }
    List<LockTaken> out = new ArrayList<>();
    strongest.forEach((t, mode) -> out.add(new LockTaken(t, readable(mode), blocks(mode))));
    out.sort((a, b) -> b.blocks().compareTo(a.blocks()));
    return out;
  }

  private static String readable(String mode) {
    return mode.replaceFirst("Lock$", "").replaceAll("(?<=[a-z])(?=[A-Z])", " ").toUpperCase(java.util.Locale.ROOT);
  }

  /** From PostgreSQL's lock conflict table, reduced to what an application would notice. */
  static Blocks blocks(String mode) {
    return switch (mode) {
      case "AccessShareLock", "RowShareLock" -> Blocks.NOTHING;
      case "RowExclusiveLock", "ShareUpdateExclusiveLock" -> Blocks.SCHEMA_CHANGES;
      case "ShareLock", "ShareRowExclusiveLock", "ExclusiveLock" -> Blocks.WRITES;
      default -> Blocks.READS_AND_WRITES;
    };
  }

  static long position(Connection c) throws SQLException {
    return Long.parseLong(Db.one(c, "SELECT (pg_current_wal_insert_lsn() - '0/0')::bigint"));
  }

  StatementInfo describe(Moment m, boolean inconclusive) {
    return new StatementInfo(m.id, m.migration, m.line, m.sql == null ? "" : Sql.brief(m.sql, 160), m.sql == null ? "JAVA" : Sql.kind(m.sql),
        m.locks, List.copyOf(new LinkedHashSet<>(m.rewrites)), List.copyOf(new LinkedHashSet<>(m.scans)), inconclusive, m.sampled);
  }

  @Override
  public void close() {
    if (sampling != null) sampling.stop();
  }

  /** Reads the locks of another session again and again, for statements that release them at once. */
  private static final class Sampling {
    private final Set<String> seen = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private final Thread thread;
    private volatile boolean on = true;

    Sampling(Connection c, String pid) {
      thread = Thread.ofPlatform().daemon().start(() -> {
        while (on) {
          try {
            seen.addAll(read(c, pid));
            Thread.sleep(2);
          } catch (SQLException e) {
            return;
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return;
          }
        }
      });
    }

    Set<String> stop() {
      on = false;
      try {
        thread.join(2000);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
      return Set.copyOf(seen);
    }

    static Set<String> read(Connection c, String pid) throws SQLException {
      Set<String> out = new HashSet<>();
      for (var r : Db.query(c, "SELECT relation, mode FROM pg_locks WHERE locktype = 'relation' AND granted AND relation >= 16384"
          + " AND database = (SELECT oid FROM pg_database WHERE datname = current_database()) AND pid = " + pid)) {
        out.add(r.get("relation") + " " + r.get("mode"));
      }
      return out;
    }
  }
}
