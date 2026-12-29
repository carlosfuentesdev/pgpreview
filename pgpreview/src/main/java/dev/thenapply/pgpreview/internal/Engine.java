package dev.thenapply.pgpreview.internal;

import dev.thenapply.pgpreview.PgPreviewException;
import dev.thenapply.pgpreview.PreviewReport;
import dev.thenapply.pgpreview.PreviewReport.CellChange;
import dev.thenapply.pgpreview.PreviewReport.CrossCheck;
import dev.thenapply.pgpreview.PreviewReport.Environment;
import dev.thenapply.pgpreview.PreviewReport.Failure;
import dev.thenapply.pgpreview.PreviewReport.Operation;
import dev.thenapply.pgpreview.PreviewReport.Origin;
import dev.thenapply.pgpreview.PreviewReport.RowChange;
import dev.thenapply.pgpreview.PreviewReport.SchemaAction;
import dev.thenapply.pgpreview.PreviewReport.SchemaChange;
import dev.thenapply.pgpreview.PreviewReport.SequenceChange;
import dev.thenapply.pgpreview.PreviewReport.StatementInfo;
import dev.thenapply.pgpreview.PreviewReport.Synthetic;
import dev.thenapply.pgpreview.PreviewReport.TableChange;
import dev.thenapply.pgpreview.PreviewReport.Undo;
import dev.thenapply.pgpreview.PreviewReport.UndoStatus;
import dev.thenapply.pgpreview.diff.CellDiffer;
import dev.thenapply.pgpreview.internal.Servers.Server;
import dev.thenapply.pgpreview.internal.Tables.Table;
import dev.thenapply.pgpreview.internal.Undoing.TableRows;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** Prepares the servers, runs the migrations and puts together what each reading says. */
public final class Engine {
  private static final int UNDO_LIMIT = 5000;

  private final Settings settings;
  private final Migrator migrator;
  private volatile Map<String, String> sources = Map.of();

  public Engine(Settings settings) {
    this.settings = settings;
    this.migrator = new Migrator(settings);
  }

  /** What one watched run leaves behind. */
  private static final class Observation {
    Map<Long, Table> before;
    Map<Long, Table> after;
    Map<String, String> sequencesBefore;
    Map<String, String> sequencesAfter;
    /** Sequences of identity columns, which the schema does not list: name now and name before, if they were renamed. */
    final Map<String, String> renamedIdentities = new LinkedHashMap<>();
    List<Schema.Item> schemaBefore;
    List<Schema.Item> schemaAfter;
    Watch watch;
    Failure failure;
    final Map<Long, Lineage> rows = new TreeMap<>();
    final Set<Long> unexplained = new TreeSet<>();
    final Map<Long, Set<String>> seeded = new HashMap<>();
    Map<String, String> prints;
    /** Statements that changed some row, even if a later one put it back. */
    final Set<Integer> wrote = new HashSet<>();
  }

  /** Text of the new migrations by script name; complete once {@link #run} has returned. */
  public Map<String, String> sources() {
    return sources;
  }

  public PreviewReport run() {
    long start = System.nanoTime();
    ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor();
    try (Servers servers = new Servers(settings.image(), settings.isolation())) {
      var work = CompletableFuture.supplyAsync(() -> {
        try {
          return preview(servers, pool, start);
        } catch (SQLException e) {
          throw new PgPreviewException("The preview stopped: " + e.getMessage(), e);
        }
      }, pool);
      return work.get(settings.timeout().toMillis(), TimeUnit.MILLISECONDS);
    } catch (TimeoutException e) {
      throw new PgPreviewException("The preview took longer than " + settings.timeout().toSeconds() + " s and was stopped.", e);
    } catch (ExecutionException e) {
      throw unwrap(e.getCause());
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new PgPreviewException("The preview was interrupted.", e);
    } finally {
      pool.shutdownNow();
    }
  }

  private static PgPreviewException unwrap(Throwable t) {
    while (t instanceof CompletionException && t.getCause() != null) t = t.getCause();
    return t instanceof PgPreviewException p ? p : new PgPreviewException("The preview stopped: " + t, t);
  }

  private PreviewReport preview(Servers servers, ExecutorService pool, long start) throws SQLException {
    int applied;
    long rowsBefore = 0;
    String version;
    Map<Long, Set<String>> seeded;
    Server first = servers.first();
    try {
      try (Connection c = first.watcher("postgres")) {
        version = Db.one(c, "SHOW server_version").split(" ")[0];
        if (Integer.parseInt(version.split("\\.")[0].replaceAll("\\D.*", "")) < 15) throw new PgPreviewException("PostgreSQL " + version + " is not supported: 15 or later is needed.");
        Db.exec(c, "CREATE ROLE " + Servers.OWNER + " LOGIN PASSWORD '" + first.password() + "'");
        for (String r : settings.roles()) if (!r.equals(Servers.OWNER)) Db.exec(c, "CREATE ROLE " + Db.id(r));
        Db.exec(c, "CREATE DATABASE " + Servers.DATABASE + " OWNER " + Servers.OWNER + " TEMPLATE template0");
      }
      try (Connection c = first.watcher(Servers.DATABASE)) {
        Db.exec(c, "ALTER SCHEMA public OWNER TO " + Servers.OWNER);
        scripts(c, settings.bootstrap());
      }
      try {
        applied = migrator.runBaseline(first);
      } catch (RuntimeException e) {
        throw new PgPreviewException("The migrations that are already on the base branch do not apply to an empty database: " + e.getMessage(), e);
      }
      seeded = seed(first);
      try (Connection c = first.watcher(Servers.DATABASE)) {
        for (Table t : Tables.read(c, settings.historyTable()).values()) if (t.kind() == 'r') rowsBefore += Tables.count(c, t);
      }
      servers.freeze(first);
    } finally {
      first.close();
    }

    var control = CompletableFuture.supplyAsync(() -> controlRun(servers), pool);
    Observation o;
    Undo undo;
    try (Server s = servers.copy()) {
      o = observe(s, seeded);
      undo = o.failure != null ? new Undo(UndoStatus.NOT_CHECKED, List.of("The migration did not finish."), List.of())
          : settings.undo() ? undo(s, o) : new Undo(UndoStatus.NOT_CHECKED, List.of(), List.of());
    }
    Control other;
    try {
      other = control.join();
    } catch (CompletionException e) {
      throw unwrap(e);
    }

    List<StatementInfo> statements = new ArrayList<>();
    for (var m : o.watch.moments) {
      boolean silent = m.sql == null ? !o.wrote.contains(m.id) : Sql.worksOnRows(m.sql) && !o.wrote.contains(m.id);
      statements.add(o.watch.describe(m, silent || m.onEmpty));
    }
    boolean inconclusive = statements.stream().anyMatch(StatementInfo::inconclusive);
    Synthetic synthetic = settings.synthetic() && inconclusive && o.failure == null ? synthetic(servers) : null;

    Map<Long, Set<Integer>> unstable = o.failure == null ? unstable(o, other) : Map.of();
    sources = Map.copyOf(o.watch.sources);
    Set<String> unstableNames = new TreeSet<>();
    unstable.forEach((oid, cols) -> cols.forEach(n -> {
      var col = o.after.get(oid).byNumber().get(n);
      if (col != null) unstableNames.add(o.after.get(oid).display() + "." + col.name());
    }));
    boolean same = o.failure == null ? other.failure == null && other.sameAs(o, unstable) : other.failure != null;

    List<TableChange> tables = o.failure == null ? tables(o, unstable, false) : List.of();
    List<SchemaChange> schema = o.failure == null ? schema(o) : List.of();
    int total = tables.size();
    int explained = (int) tables.stream().filter(TableChange::explained).count();
    return new PreviewReport(PreviewReport.FORMAT, false,
        new Environment(version, Migrator.version(), servers.isolated(), applied, rowsBefore, !seeded.isEmpty(), (System.nanoTime() - start) / 1_000_000),
        o.failure, List.copyOf(o.watch.migrations), statements, tables, schema, o.failure == null ? sequences(o) : List.of(), undo, synthetic,
        new CrossCheck(total, explained, same, List.copyOf(unstableNames)), List.of());
  }

  private static void scripts(Connection c, List<Path> files) throws SQLException {
    for (Path p : files) {
      try (Statement s = c.createStatement()) {
        s.execute(Files.readString(p));
      } catch (IOException e) {
        throw new PgPreviewException("Could not read " + p, e);
      } catch (SQLException e) {
        throw new PgPreviewException(p.getFileName() + " failed: " + e.getMessage(), e);
      }
    }
  }

  /** Loads the project's rows and remembers which ones they are, because they may be personal. */
  private Map<Long, Set<String>> seed(Server s) throws SQLException {
    Map<Long, Set<String>> out = new HashMap<>();
    if (settings.seed().isEmpty()) return out;
    try (Connection w = s.watcher(Servers.DATABASE); Connection c = s.owner(Servers.DATABASE)) {
      Db.plainOutput(w, false);
      var tables = Tables.read(w, settings.historyTable());
      Map<Long, Set<String>> before = new HashMap<>();
      for (Table t : tables.values()) before.put(t.oid(), texts(Tables.rows(w, t)));
      scripts(c, settings.seed());
      for (Table t : Tables.read(w, settings.historyTable()).values()) {
        Set<String> now = texts(Tables.rows(w, t));
        now.removeAll(before.getOrDefault(t.oid(), Set.of()));
        if (!now.isEmpty()) out.put(t.oid(), now);
      }
    }
    return out;
  }

  private static Set<String> texts(List<Map<Integer, String>> rows) {
    Set<String> s = new HashSet<>();
    rows.forEach(r -> s.add(r.toString()));
    return s;
  }

  // ---- the watched run -------------------------------------------------------------------------

  private Observation observe(Server s, Map<Long, Set<String>> seeded) throws SQLException {
    Observation o = new Observation();
    o.seeded.putAll(seeded);
    try (Connection w = s.watcher("postgres")) {
      Db.exec(w, "CREATE DATABASE before TEMPLATE " + Servers.DATABASE);
    }
    try (Connection w = s.watcher(Servers.DATABASE); Connection sampler = s.watcher(Servers.DATABASE); Connection old = s.watcher("before")) {
      Db.plainOutput(w, false);
      Db.plainOutput(old, false);
      o.before = Tables.read(old, settings.historyTable());
      o.schemaBefore = Schema.read(old, settings.historyTable());
      o.sequencesBefore = sequenceValues(old);
      // Tables without a key get a full identity on this copy only; it is left out of every reading.
      for (Table t : o.before.values()) {
        if (t.kind() == 'r' && t.persistence() == 'p' && t.identity() == 'd' && t.key().isEmpty()) Db.exec(w, "ALTER TABLE " + t.sql() + " REPLICA IDENTITY FULL");
      }
      var start = Tables.read(w, settings.historyTable());
      Db.exec(w, "SELECT pg_create_logical_replication_slot('pgpreview', 'test_decoding')");
      try (Watch watch = new Watch(w, sampler, settings, start)) {
        for (Table t : start.values()) if ("t".equals(Db.one(w, "SELECT EXISTS (SELECT 1 FROM ONLY " + t.sql() + ")"))) watch.hadRows.add(t.oid());
        o.watch = watch;
        long from = Watch.position(w);
        o.failure = migrator.tryRun(s, watch);
        if (watch.trouble() != null) throw new PgPreviewException("The migration could not be watched: " + watch.trouble().getMessage(), watch.trouble());
        o.after = Tables.read(w, settings.historyTable());
        o.schemaAfter = Schema.read(w, settings.historyTable());
        o.sequencesAfter = sequenceValues(w);
        var identities = identities(w);
        identities(old).forEach((oid, name) -> {
          String renamed = identities.get(oid);
          if (renamed != null && !renamed.equals(name)) o.renamedIdentities.put(renamed, name);
        });
        o.prints = prints(w, o.after);
        if (o.failure == null) replay(o, start, w, old, from);
      }
      Db.exec(w, "SELECT pg_drop_replication_slot('pgpreview')");
    }
    return o;
  }

  private String pendingText() {
    StringBuilder b = new StringBuilder();
    for (Path dir : settings.candidate()) {
      try (var files = Files.walk(dir)) {
        for (Path f : files.filter(x -> x.toString().endsWith(".sql") && !inBaseline(x)).toList()) b.append(Files.readString(f)).append('\n');
      } catch (IOException e) {
        throw new PgPreviewException("Could not read " + dir, e);
      }
    }
    return b.toString();
  }

  private boolean inBaseline(Path f) {
    if (settings.version() != null) return !f.getFileName().toString().replace('_', '.').startsWith("V" + settings.version() + "..");
    return settings.baseline().stream().anyMatch(d -> {
      try (var files = Files.walk(d)) {
        return files.anyMatch(x -> x.getFileName().equals(f.getFileName()));
      } catch (IOException e) {
        return false;
      }
    });
  }

  private static Map<String, String> sequenceValues(Connection c) throws SQLException {
    Map<String, String> out = new TreeMap<>();
    for (var r : Db.query(c, "SELECT c.oid::regclass::text n FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace WHERE c.relkind = 'S' AND n.nspname !~ '^pg_'")) {
      out.put(r.get("n"), Db.one(c, "SELECT last_value || ', ' || is_called FROM " + r.get("n")));
    }
    return out;
  }

  private static Map<String, String> identities(Connection c) throws SQLException {
    Map<String, String> out = new TreeMap<>();
    for (var r : Db.query(c, "SELECT c.oid, c.oid::regclass::text n FROM pg_class c WHERE c.relkind = 'S' AND EXISTS (SELECT 1 FROM pg_depend d"
        + " WHERE d.classid = 'pg_class'::regclass AND d.objid = c.oid AND d.refclassid = 'pg_class'::regclass AND d.deptype = 'i')")) out.put(r.get("oid"), r.get("n"));
    return out;
  }

  private static Map<String, String> prints(Connection c, Map<Long, Table> tables) throws SQLException {
    Map<String, String> out = new TreeMap<>();
    for (Table t : tables.values()) out.put(t.schema() + "." + t.name(), Tables.fingerprint(c, t));
    return out;
  }

  /** Follows every row through the journal, and compares the end of the story with the database. */
  private static void replay(Observation o, Map<Long, Table> start, Connection now, Connection old, long from) throws SQLException {
    List<Watch.Moment> moments = o.watch.moments;
    Map<Long, Lineage> all = o.rows;
    Set<Long> involved = new TreeSet<>();
    int next = 0;
    try (Statement st = now.createStatement()) {
      now.setAutoCommit(false);
      st.setFetchSize(1000);
      try (var r = st.executeQuery("SELECT (lsn - '0/0')::bigint, data FROM pg_logical_slot_get_changes('pgpreview', NULL, NULL, 'include-xids', '0', 'skip-empty-xacts', '1')")) {
        while (r.next()) {
          long position = r.getLong(1);
          TestDecoding d = TestDecoding.parse(r.getString(2));
          if (d == null || position < from) continue;
          while (next < moments.size() && position >= moments.get(next).position) finish(o, start, moments, next++, old, involved);
          Watch.Moment m = moments.isEmpty() ? null : moments.get(Math.min(next, moments.size() - 1));
          if (m == null) continue;
          boolean atCommit = next > 0 && next < moments.size() && position < m.from;
          if (atCommit) m = moments.get(next - 1);
          Map<Long, Table> then = m.tables;
          Map<Long, Table> prior = next == 0 ? start : moments.get(atCommit ? next - 1 : Math.min(next, moments.size()) - 1).tables;
          for (List<String> name : d.tables) {
            Table t = find(then, name);
            if (t == null) t = find(prior, name);
            if (t == null) continue;
            involved.add(t.oid());
            Table wasThen = prior.getOrDefault(t.oid(), t);
            // Rows are described with the columns they had when the statement began.
            Table shape = wasThen.shape().equals(t.shape()) ? t : wasThen;
            lineage(all, t.oid(), start, old).apply(d, shape, m.id, via(m, t));
            o.wrote.add(m.id);
          }
        }
      }
      now.commit();
      now.setAutoCommit(true);
    }
    while (next < moments.size()) finish(o, start, moments, next++, old, involved);

    for (Table t : o.after.values()) {
      Table was = o.before.get(t.oid());
      boolean changed = was == null || !was.shape().equals(t.shape()) || !Tables.fingerprint(old, was).equals(o.prints.get(t.schema() + "." + t.name()));
      if (!changed && !involved.contains(t.oid())) continue;
      Lineage l = lineage(all, t.oid(), start, old);
      List<Map<Integer, String>> real = Tables.rows(now, t);
      if (l.lost || !bag(l.values()).equals(bag(real))) {
        o.unexplained.add(t.oid());
        Lineage fresh = Lineage.of(was == null ? List.of() : Tables.rows(old, was));
        fresh.reread(real, t.key(), false, 0, null);
        all.put(t.oid(), fresh);
      }
    }
    for (Table t : o.before.values()) {
      if (o.after.containsKey(t.oid())) continue;
      Lineage l = Lineage.of(Tables.rows(old, t));
      int by = moments.stream().filter(m -> !m.tables.containsKey(t.oid())).map(m -> m.id).findFirst().orElse(0);
      l.reread(List.of(), List.of(), false, by, null);
      all.put(t.oid(), l);
    }
    // Tables that came and went leave nothing to report.
    all.keySet().removeIf(oid -> !o.before.containsKey(oid) && !o.after.containsKey(oid));
  }

  private static void finish(Observation o, Map<Long, Table> start, List<Watch.Moment> moments, int i, Connection old, Set<Long> involved) throws SQLException {
    Watch.Moment m = moments.get(i);
    for (var e : m.reread.entrySet()) {
      involved.add(e.getKey());
      Table t = m.tables.get(e.getKey());
      Lineage l = lineage(o.rows, e.getKey(), start, old);
      var known = bag(l.values());
      l.reread(e.getValue(), t.key(), m.sameOrder.contains(e.getKey()), m.id, via(m, t));
      if (!known.equals(bag(e.getValue()))) o.wrote.add(m.id);
    }
  }

  private static Lineage lineage(Map<Long, Lineage> all, long oid, Map<Long, Table> start, Connection old) throws SQLException {
    Lineage l = all.get(oid);
    if (l == null) {
      Table t = start.get(oid);
      l = Lineage.of(t == null ? List.of() : Tables.rows(old, t));
      all.put(oid, l);
    }
    return l;
  }

  private static Table find(Map<Long, Table> tables, List<String> name) {
    for (Table t : tables.values()) if (t.kind() == 'r' && t.schema().equals(name.get(0)) && t.name().equals(name.get(1))) return t;
    return null;
  }

  /** The table named by the statement, when the change landed in another one. */
  private static String via(Watch.Moment m, Table t) {
    return m.target == null || m.target.equals(t.name()) || m.tables.values().stream().noneMatch(x -> x.name().equals(m.target)) ? null : m.target;
  }

  private static Map<String, Integer> bag(List<Map<Integer, String>> rows) {
    Map<String, Integer> b = new HashMap<>();
    for (var r : rows) b.merge(r.toString(), 1, Integer::sum);
    return b;
  }

  // ---- the untouched run -----------------------------------------------------------------------

  /** End state of the same migrations with nobody watching. */
  private record Control(Failure failure, Map<String, String> prints, List<Schema.Item> schema, Map<Long, List<Map<Integer, String>>> small) {
    boolean sameAs(Observation o, Map<Long, Set<Integer>> unstable) {
      if (!Schema.differences(o.schemaAfter, schema).isEmpty()) return false;
      for (Table t : o.after.values()) {
        String name = t.schema() + "." + t.name();
        if (!Objects.equals(o.prints.get(name), prints.get(name)) && !unstable.containsKey(t.oid())) return false;
      }
      return o.prints.keySet().equals(prints.keySet());
    }
  }

  private Control controlRun(Servers servers) {
    try (Server s = servers.copy()) {
      Failure f = migrator.tryRun(s, null);
      try (Connection w = s.watcher(Servers.DATABASE)) {
        Db.plainOutput(w, false);
        var tables = Tables.read(w, settings.historyTable());
        Map<Long, List<Map<Integer, String>>> rows = new HashMap<>();
        for (Table t : tables.values()) if (Tables.count(w, t) <= settings.maxRows()) rows.put(t.oid(), Tables.rows(w, t));
        return new Control(f, prints(w, tables), Schema.read(w, settings.historyTable()), rows);
      }
    } catch (SQLException e) {
      throw new PgPreviewException("The unwatched run stopped: " + e.getMessage(), e);
    }
  }

  /** Columns that got another value the second time: production will get a third one. */
  private static Map<Long, Set<Integer>> unstable(Observation o, Control c) {
    Map<Long, Set<Integer>> out = new TreeMap<>();
    for (Table t : o.after.values()) {
      String name = t.schema() + "." + t.name();
      if (Objects.equals(o.prints.get(name), c.prints().get(name))) continue;
      Lineage l = o.rows.get(t.oid());
      List<Map<Integer, String>> b = c.small().get(t.oid());
      if (l == null || b == null) continue;
      List<Map<Integer, String>> a = l.values();
      if (a.size() != b.size()) continue;
      Set<Integer> columns = new TreeSet<>();
      List<Integer> key = t.key();
      Map<String, Map<Integer, String>> byKey = new HashMap<>();
      if (!key.isEmpty()) b.forEach(r -> byKey.put(keyText(r, key), r));
      for (int i = 0; i < a.size(); i++) {
        var x = a.get(i);
        var y = key.isEmpty() ? b.get(i) : byKey.getOrDefault(keyText(x, key), b.get(i));
        for (var e : x.entrySet()) if (!Objects.equals(e.getValue(), y.get(e.getKey()))) columns.add(e.getKey());
      }
      if (!columns.isEmpty()) out.put(t.oid(), columns);
    }
    return out;
  }

  private static String keyText(Map<Integer, String> r, List<Integer> key) {
    StringBuilder b = new StringBuilder();
    key.forEach(k -> b.append(r.get(k)).append('\u0001'));
    return b.toString();
  }

  // ---- taking it back --------------------------------------------------------------------------

  private Undo undo(Server s, Observation o) throws SQLException {
    long rows = 0;
    List<TableRows> data = new ArrayList<>();
    for (var e : o.rows.entrySet()) {
      Table before = o.before.get(e.getKey());
      Table after = o.after.get(e.getKey());
      // If a column changed, a row that stays may look like one that goes back, and both are needed.
      boolean all = before != null && after != null && before.key().isEmpty() && !before.shape().equals(after.shape());
      var chosen = e.getValue().rows().stream().filter(r -> all || !Objects.equals(r.original, r.now)).toList();
      rows += chosen.size();
      data.add(new TableRows(before, after, chosen));
    }
    if (rows > UNDO_LIMIT) return new Undo(UndoStatus.NOT_CHECKED, List.of("More than " + UNDO_LIMIT + " rows changed."), List.of());
    Map<String, String[]> sequences = new LinkedHashMap<>();
    o.sequencesBefore.forEach((n, v) -> {
      if (!v.equals(o.sequencesAfter.get(n))) sequences.put(n, v.split(", "));
    });
    List<Undoing.Step> steps;
    try {
      steps = new Undoing(o.schemaBefore, Schema.diff(o.schemaBefore, o.schemaAfter)).write(data, sequences, o.renamedIdentities);
    } catch (RuntimeException e) {
      return new Undo(UndoStatus.NOT_POSSIBLE, List.of("The undo script could not be written."), List.of());
    }
    List<String> script = new ArrayList<>();
    List<String> preamble = new ArrayList<>();
    for (String p : Db.PLAIN_OUTPUT) preamble.add("SET LOCAL " + p);
    preamble.add("SET LOCAL check_function_bodies = off");
    script.add("BEGIN");
    script.addAll(preamble);
    steps.forEach(x -> script.add(x.sql()));
    script.add("COMMIT");

    try (Connection w = s.watcher("postgres")) {
      Db.exec(w, "CREATE DATABASE undone TEMPLATE " + Servers.DATABASE);
    }
    List<String> reasons = new ArrayList<>();
    try (Connection c = settings.superuser() ? s.watcher("undone") : s.owner("undone")) {
      c.setAutoCommit(false);
      for (String p : preamble) Db.exec(c, p);
      for (Undoing.Step x : steps) {
        try (Statement st = c.createStatement()) {
          boolean result = st.execute(x.sql());
          if (!result && x.rows() >= 0 && st.getUpdateCount() != x.rows()) {
            reasons.add("A row could not be found again: " + Sql.brief(x.sql(), 60).split(" WHERE ")[0]);
            break;
          }
        } catch (SQLException e) {
          String what = Sql.brief(x.sql(), 90).split(" (?:SET|VALUES|WHERE|OVERRIDING) ")[0];
          reasons.add(what + ": " + String.valueOf(e.getMessage()).split("\n")[0].replaceFirst("^ERROR: ", ""));
          break;
        }
      }
      if (reasons.isEmpty()) c.commit();
      else c.rollback();
    } catch (SQLException e) {
      reasons.add(String.valueOf(e.getMessage()).split("\n")[0]);
    }
    if (!reasons.isEmpty()) return new Undo(UndoStatus.NOT_POSSIBLE, reasons, script);

    try (Connection a = s.watcher("before"); Connection b = s.watcher("undone")) {
      Db.plainOutput(a, false);
      Db.plainOutput(b, false);
      var undone = Schema.read(b, settings.historyTable());
      reasons.addAll(Schema.differences(Schema.asCreatedAgain(a, settings.historyTable(), Schema.read(a, settings.historyTable()), undone), undone));
      var want = prints(a, Tables.read(a, settings.historyTable()));
      var have = prints(b, Tables.read(b, settings.historyTable()));
      want.forEach((t, p) -> {
        if (have.containsKey(t) && !p.equals(have.get(t))) reasons.add("the rows of " + t.replaceFirst("^public\\.", "") + " are different");
      });
      if (!sequenceValues(a).equals(sequenceValues(b))) reasons.add("a sequence is at another position");
    }
    return new Undo(reasons.isEmpty() ? UndoStatus.VERIFIED : UndoStatus.NOT_POSSIBLE, reasons, script);
  }

  // ---- invented rows ---------------------------------------------------------------------------

  private Synthetic synthetic(Servers servers) throws SQLException {
    Filler filler = new Filler(settings.historyTable(), pendingText());
    for (int attempt = 1; ; attempt++) {
      try (Server s = servers.copy()) {
        int filled;
        try (Connection c = s.owner(Servers.DATABASE)) {
          filled = filler.fill(c);
          if (filled == 0) return null;
        }
        Observation o = observe(s, Map.of());
        // A text that should have looked like a date or a number is our mistake: try again with one.
        if (o.failure != null && attempt < 4 && filler.learn(o.failure.message())) continue;
        return new Synthetic(filled, o.failure == null ? tables(o, Map.of(), true) : List.of(), o.failure);
      }
    }
  }

  // ---- report ----------------------------------------------------------------------------------

  /** Tables dropped and created again under the same name: new identifier by old one. */
  private static Map<Long, Long> replaced(Observation o) {
    Map<Long, Long> out = new TreeMap<>();
    for (Table b : o.before.values()) {
      if (o.after.containsKey(b.oid())) continue;
      for (Table a : o.after.values()) if (!o.before.containsKey(a.oid()) && a.display().equals(b.display())) out.put(b.oid(), a.oid());
    }
    return out;
  }

  /** Reads "copy to a new table, drop the old one, rename" as what it means for the rows. */
  private static Lineage merged(Observation o, Table before, Table after) {
    var numbers = before.numbers();
    List<Map<Integer, String>> was = o.rows.get(before.oid()).rows().stream().map(r -> r.original).filter(Objects::nonNull).toList();
    List<Map<Integer, String>> is = new ArrayList<>();
    var now = o.rows.get(after.oid());
    for (var r : now == null ? List.<Map<Integer, String>>of() : now.values()) {
      Map<Integer, String> row = new TreeMap<>();
      after.columns().forEach(c -> row.put(numbers.getOrDefault(c.name(), c.num() + 10_000), r.get(c.num())));
      is.add(row);
    }
    int by = o.watch.moments.stream().filter(m -> !m.tables.containsKey(before.oid())).map(m -> m.id).findFirst().orElse(0);
    Lineage l = Lineage.of(was);
    l.reread(is, before.key(), false, by, null);
    return l;
  }

  /** The new table described with the column numbers of the one it replaces. */
  private static Table renumbered(Table before, Table after) {
    var numbers = before.numbers();
    return new Table(after.oid(), after.schema(), after.name(), after.kind(), after.persistence(), after.identity(), after.file(),
        after.columns().stream().map(c -> new Tables.Column(numbers.getOrDefault(c.name(), c.num() + 10_000), c.name(), c.type(), c.key(), c.generated())).toList());
  }

  private List<TableChange> tables(Observation o, Map<Long, Set<Integer>> unstable, boolean synthetic) {
    List<TableChange> out = new ArrayList<>();
    var replaced = replaced(o);
    for (var entry : o.rows.entrySet()) {
      if (replaced.containsValue(entry.getKey())) continue;
      Table before = o.before.get(entry.getKey());
      Table after = o.after.get(entry.getKey());
      var e = entry;
      if (replaced.containsKey(entry.getKey())) {
        Table now = o.after.get(replaced.get(entry.getKey()));
        e = Map.entry(entry.getKey(), merged(o, before, now));
        after = renumbered(before, now);
      }
      // What a materialized view holds is a copy of other rows; the view itself is in the schema.
      if ((after == null ? before : after).kind() == 'm') continue;
      Set<Integer> shared = new HashSet<>();
      if (before != null && after != null) {
        shared.addAll(before.byNumber().keySet());
        shared.retainAll(after.byNumber().keySet());
      }
      long[] n = new long[Operation.values().length];
      List<RowChange> rows = new ArrayList<>();
      for (var r : e.getValue().rows()) {
        Operation op;
        if (r.original == null) op = Operation.INSERTED;
        else if (r.now == null) op = Operation.DELETED;
        else if (shared.stream().anyMatch(c -> !Objects.equals(r.original.get(c), r.now.get(c)))) op = Operation.UPDATED;
        else continue;
        n[op.ordinal()]++;
        if (rows.size() < settings.maxRows()) rows.add(row(o, before, after, shared, r, op, unstable.getOrDefault(e.getKey(), Set.of()), synthetic));
      }
      if (n[0] + n[1] + n[2] == 0) continue;
      out.add(new TableChange((after == null ? before : after).display(), n[0], n[1], n[2], !o.unexplained.contains(e.getKey()), rows));
    }
    out.sort((a, b) -> a.deleted() != b.deleted() ? Long.compare(b.deleted(), a.deleted()) : a.table().compareTo(b.table()));
    return out;
  }

  private RowChange row(Observation o, Table before, Table after, Set<Integer> shared, Lineage.Row r, Operation op, Set<Integer> unstable, boolean synthetic) {
    Table t = after == null || op == Operation.DELETED && before != null ? before : after;
    Map<String, String> key = new LinkedHashMap<>();
    var from = r.original != null && before != null ? r.original : r.now;
    Table keyed = r.original != null && before != null ? before : after;
    for (int k : keyed.key()) key.put(keyed.byNumber().get(k).name(), from.get(k));
    List<CellChange> cells = new ArrayList<>();
    for (var c : t.columns()) {
      String was = r.original == null ? null : r.original.get(c.num());
      String is = r.now == null ? null : r.now.get(c.num());
      if (op == Operation.UPDATED && (!shared.contains(c.num()) || Objects.equals(was, is))) continue;
      cells.add(new CellChange(c.name(), c.type(), was, is, op == Operation.UPDATED ? CellDiffer.diff(c.type(), was, is) : null, false, unstable.contains(c.num())));
    }
    Origin origin = synthetic ? Origin.SYNTHETIC : origin(o, t, r);
    return new RowChange(op, key, cells, r.authors.stream().filter(a -> a > 0).toList(), r.via, origin);
  }

  /**
   * A row is only known to come from the migrations when nothing the project supplied could have
   * reached it: neither the row itself nor a table read by a statement that wrote it.
   */
  private static Origin origin(Observation o, Table t, Lineage.Row r) {
    if (o.seeded.isEmpty()) return Origin.MIGRATION;
    if (r.original != null && o.seeded.getOrDefault(t.oid(), Set.of()).contains(r.original.toString())) return Origin.SEED;
    if (r.now == null) return Origin.MIGRATION;
    for (int a : r.authors) {
      String sql = a == 0 ? "" : o.watch.texts.getOrDefault(a, "");
      String kind = Sql.kind(sql);
      if (!Set.of("INSERT", "UPDATE", "MERGE").contains(kind) || r.via != null) return Origin.SEED;
      for (long oid : o.seeded.keySet()) {
        Table seeded = o.before.get(oid);
        boolean own = oid == t.oid() && !Sql.withoutComments(sql).matches("(?is).*\\b(?:select|from)\\b.*");
        if (!own && seeded != null && Sql.mentions(sql, seeded.name())) return Origin.SEED;
      }
      if (Sql.withoutComments(sql).matches("(?is).*\\bselect\\b.*\\(.*") && !kind.equals("INSERT")) return Origin.SEED;
    }
    return Origin.MIGRATION;
  }

  private static List<SchemaChange> schema(Observation o) {
    List<SchemaChange> out = new ArrayList<>();
    var replaced = replaced(o);
    for (var c : Schema.withoutParts(Schema.diff(o.schemaBefore, o.schemaAfter))) {
      var b = c.before();
      var a = c.after();
      if (c.kind() == Schema.Kind.TABLE && a == null && replaced.containsKey(b.oid())) {
        out.add(new SchemaChange(SchemaAction.CHANGED, "table", b.display(), columns(o.before.get(b.oid())), columns(o.after.get(replaced.get(b.oid()))), 0));
        continue;
      }
      if (c.kind() == Schema.Kind.TABLE && b == null && replaced.containsValue(a.oid())) continue;
      SchemaAction action = b == null ? SchemaAction.ADDED : a == null ? SchemaAction.REMOVED : c.altered() ? SchemaAction.CHANGED : SchemaAction.RENAMED;
      out.add(new SchemaChange(action, c.kind().text(), (a == null ? b : a).display(),
          b == null ? null : action == SchemaAction.RENAMED ? b.display() : b.definition(), a == null ? null : action == SchemaAction.RENAMED ? a.display() : a.definition(), values(o, c)));
    }
    return out;
  }

  private static String columns(Table t) {
    return t.columns().stream().map(c -> c.name() + " " + c.type()).collect(java.util.stream.Collectors.joining(", "));
  }

  /** How many rows had, got or changed a value in this column. */
  private static long values(Observation o, Schema.Change c) {
    if (c.kind() == Schema.Kind.TABLE && c.after() == null) {
      Lineage l = o.rows.get(c.before().oid());
      return l == null ? 0 : l.rows().stream().filter(r -> r.original != null).count();
    }
    if (c.kind() != Schema.Kind.COLUMN) return 0;
    Schema.Item i = c.before() != null ? c.before() : c.after();
    Lineage l = o.rows.get(i.oid());
    if (l == null) return 0;
    return l.rows().stream().filter(r -> r.original != null && r.now != null)
        .filter(r -> !Objects.equals(r.original.get(i.sub()), r.now.get(i.sub()))).count();
  }

  private static List<SequenceChange> sequences(Observation o) {
    List<SequenceChange> out = new ArrayList<>();
    o.sequencesBefore.forEach((n, v) -> {
      String now = o.sequencesAfter.get(n);
      if (now != null && !now.equals(v)) out.add(new SequenceChange(n.replaceFirst("^public\\.", ""), v.split(", ")[0], now.split(", ")[0]));
    });
    return out;
  }
}
