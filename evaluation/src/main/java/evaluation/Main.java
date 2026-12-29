package evaluation;

import dev.thenapply.pgpreview.PgPreview;
import dev.thenapply.pgpreview.PgPreviewException;
import dev.thenapply.pgpreview.PreviewReport;
import dev.thenapply.pgpreview.PreviewReport.Blocks;
import dev.thenapply.pgpreview.PreviewReport.DiffKind;
import dev.thenapply.pgpreview.PreviewReport.SchemaAction;
import dev.thenapply.pgpreview.PreviewReport.StatementInfo;
import dev.thenapply.pgpreview.PreviewReport.TableChange;
import dev.thenapply.pgpreview.PreviewReport.UndoStatus;
import dev.thenapply.pgpreview.Redaction;
import dev.thenapply.pgpreview.report.Json;
import dev.thenapply.pgpreview.report.Markdown;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.flywaydb.core.api.MigrationVersion;

/**
 * Previews every migration of a project as if each one were a pull request on top of the earlier
 * ones. It only writes counts and file names: no value of these projects leaves the machine.
 *
 * <p>Arguments: project, folders, roles, shard, shards, output file.
 */
public final class Main {
  private Main() {}

  public static void main(String[] a) throws Exception {
    String project = a[0];
    List<String> roles = a[2].isBlank() ? List.of() : List.of(a[2].split(","));
    int shard = Integer.parseInt(a[3]);
    int shards = Integer.parseInt(a[4]);
    Path out = Path.of(a[5]);
    String image = System.getProperty("pg.image", "postgres:18");

    Path all = Files.createTempDirectory("versioned");
    for (String d : a[1].split(",")) {
      try (var files = Files.walk(Path.of(d))) {
        for (Path f : files.filter(x -> x.getFileName().toString().matches("[VB].*__.*\\.sql")).toList()) Files.copy(f, all.resolve(f.getFileName()));
      }
    }
    List<MigrationVersion> versions = new ArrayList<>();
    MigrationVersion start = null;
    Map<String, String> names = new LinkedHashMap<>();
    try (var files = Files.list(all)) {
      for (Path f : files.toList()) {
        String n = f.getFileName().toString();
        var v = MigrationVersion.fromVersion(n.substring(1, n.indexOf("__")).replace('_', '.'));
        if (n.startsWith("B")) {
          if (start == null || v.compareTo(start) > 0) start = v;
          continue;
        }
        versions.add(v);
        names.put(v.getVersion(), n);
      }
    }
    // A baseline file stands for everything up to its version.
    if (start != null) {
      var from = start;
      versions.removeIf(v -> v.compareTo(from) <= 0);
    }
    versions.sort(null);

    // The reader goes through all of them in order; the tool takes its share, several at a time.
    Map<String, Map<String, Reader.Change>> truth = new LinkedHashMap<>();
    var pool = Executors.newFixedThreadPool(3);
    List<Future<Map<String, Object>>> work = new ArrayList<>();
    for (int i = 0; i < versions.size(); i++) {
      String v = versions.get(i).getVersion();
      if (i % shards == shard) work.add(pool.submit(() -> one(project, names.get(v), v, all, image, roles)));
    }
    try (Reader reader = new Reader(image, roles, all)) {
      for (var v : versions) truth.put(v.getVersion(), reader.next(v.getVersion()));
    } catch (Exception e) {
      // One more result: the tool's share is written anyway, with nothing to compare it with.
      System.out.println("The reader stopped after " + truth.size() + " migrations: " + String.valueOf(e.getMessage()).strip());
    }
    for (var w : work) {
      Map<String, Object> r = w.get();
      @SuppressWarnings("unchecked")
      var said = (Map<String, long[]>) r.remove("said");
      if (said != null && truth.containsKey((String) r.get("version"))) judge(r, said, truth.get((String) r.get("version")));
      Files.writeString(out, Json.write(r) + "\n", StandardOpenOption.CREATE, StandardOpenOption.APPEND);
    }
    pool.shutdown();
    System.exit(0);
  }

  private static void judge(Map<String, Object> r, Map<String, long[]> said, Map<String, Reader.Change> truth) {
    var tables = new TreeSet<>(said.keySet());
    tables.addAll(truth.keySet());
    int agree = 0;
    List<String> differ = new ArrayList<>();
    for (String t : tables) {
      long[] n = said.getOrDefault(t, new long[2]);
      var x = truth.getOrDefault(t, new Reader.Change(0, 0));
      if (n[0] == x.gone() && n[1] == x.come()) agree++;
      else differ.add(t + " tool " + Arrays.toString(n) + " reader [" + x.gone() + ", " + x.come() + "]");
    }
    r.put("tablesCompared", tables.size());
    r.put("tablesAgree", agree);
    r.put("differ", differ);
  }

  private static Map<String, Object> one(String project, String name, String version, Path folder, String image, List<String> roles) {
    Map<String, Object> o = new LinkedHashMap<>();
    o.put("project", project);
    o.put("migration", name);
    o.put("version", version);
    try {
      PreviewReport r = PgPreview.builder().image(image).candidate(folder).version(version).roles(roles.toArray(String[]::new)).placeholderReplacement(false).timeout(Duration.ofMinutes(5)).build().run();
      o.put("millis", r.environment().millis());
      o.put("failed", r.failure() == null ? null : r.failure().message().split("\n")[0]);
      o.put("statements", r.statements().size());
      o.put("inserted", r.tables().stream().mapToLong(TableChange::inserted).sum());
      o.put("updated", r.tables().stream().mapToLong(TableChange::updated).sum());
      o.put("deleted", r.tables().stream().mapToLong(TableChange::deleted).sum());
      o.put("tables", r.tables().size());
      o.put("explained", r.tables().stream().filter(TableChange::explained).count());
      o.put("authored", r.tables().stream().flatMap(t -> t.rows().stream()).filter(x -> !x.statements().isEmpty()).count());
      o.put("detailed", r.tables().stream().mapToLong(t -> t.rows().size()).sum());
      o.put("observed", r.check().observed());
      o.put("unstable", r.check().unstable().size());
      o.put("undo", r.undo().status());
      o.put("undoReason", r.undo().status() == UndoStatus.VERIFIED || r.undo().reasons().isEmpty() ? null : r.undo().reasons().get(0));
      o.put("schema", r.schema().size());
      o.put("dataDropped", r.schema().stream().filter(c -> c.action() == SchemaAction.REMOVED && c.values() > 0).count());
      o.put("dropsSomething", r.schema().stream().anyMatch(c -> c.action() == SchemaAction.REMOVED && (c.kind().equals("table") || c.kind().equals("column"))));
      o.put("elementsLost", r.tables().stream().flatMap(t -> t.rows().stream()).flatMap(x -> x.cells().stream())
          .filter(c -> c.diff() != null && c.diff().kind() == DiffKind.LIST && !c.diff().removed().isEmpty()).count());
      o.put("inconclusive", r.statements().stream().filter(StatementInfo::inconclusive).count());
      o.put("rewrites", r.statements().stream().filter(s -> !s.rewrites().isEmpty()).count());
      o.put("blocksReads", r.statements().stream().anyMatch(s -> s.locks().stream().anyMatch(l -> l.blocks() == Blocks.READS_AND_WRITES)));
      var y = r.synthetic();
      o.put("synthetic", y == null ? null : y.failure() != null ? "fails" : y.tables().isEmpty() ? "nothing" : "changes");
      o.put("syntheticFailure", y == null || y.failure() == null ? null : y.failure().message().split("\n")[0]);
      o.put("comment", Markdown.render(Redaction.standard().apply(r), "en", 60_000).length());
      Map<String, long[]> said = new LinkedHashMap<>();
      for (var t : r.tables()) said.merge(t.table(), new long[] {t.updated() + t.deleted(), t.updated() + t.inserted()}, (p, q) -> new long[] {p[0] + q[0], p[1] + q[1]});
      if (r.failure() == null) o.put("said", said);
    } catch (PgPreviewException | IllegalArgumentException e) {
      o.put("error", String.valueOf(e.getMessage()).split("\n")[0]);
    }
    return o;
  }
}
