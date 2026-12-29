package dev.thenapply.pgpreview;

import dev.thenapply.pgpreview.internal.Engine;
import dev.thenapply.pgpreview.internal.Settings;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * Runs new migrations on a throwaway PostgreSQL and reports what they really change.
 *
 * <pre>{@code
 * PreviewReport report = PgPreview.builder()
 *     .image("postgres:18")
 *     .baseline(Path.of("main/db/migration"))
 *     .candidate(Path.of("pr/db/migration"))
 *     .build()
 *     .run();
 * }</pre>
 *
 * <p>It only works on containers that it starts itself. There is no way to give it a connection,
 * so it cannot touch a real database by mistake.
 */
public final class PgPreview {
  private static final Pattern IMAGE = Pattern.compile("[\\w.:/@-]{1,300}");
  private static final Pattern ROLE = Pattern.compile("[A-Za-z_][\\w$-]{0,62}");

  private final Settings settings;
  private final Rules rules;

  private PgPreview(Builder b) {
    this.rules = b.rules;
    this.settings = new Settings(b.image, List.copyOf(b.baseline), List.copyOf(b.candidate), b.version, List.copyOf(b.bootstrap), List.copyOf(b.seed), List.copyOf(b.roles),
        Map.copyOf(b.placeholders), b.placeholderReplacement, List.copyOf(b.schemas), b.historyTable, b.outOfOrder, b.mixed, b.superuser, b.isolation, b.synthetic, b.undo, b.timeout, b.maxRows,
        b.classLoader, List.copyOf(b.javaPackages));
  }

  public static Builder builder() {
    return new Builder();
  }

  /**
   * Runs the preview. The report holds real values: see {@link Redaction}.
   *
   * @throws PgPreviewException when the preview itself cannot run; a failing migration is a report
   */
  public PreviewReport run() {
    Engine engine = new Engine(settings);
    PreviewReport r = engine.run();
    return new PreviewReport(r.format(), r.redacted(), r.environment(), r.failure(), r.migrations(), r.statements(), r.tables(), r.schema(), r.sequences(), r.undo(),
        r.synthetic(), r.check(), rules.check(r, engine.sources()));
  }

  public static final class Builder {
    private String image = "postgres:18";
    private final List<Path> baseline = new ArrayList<>();
    private final List<Path> candidate = new ArrayList<>();
    private final List<Path> bootstrap = new ArrayList<>();
    private final List<Path> seed = new ArrayList<>();
    private final List<String> roles = new ArrayList<>();
    private final Map<String, String> placeholders = new LinkedHashMap<>();
    private final List<String> schemas = new ArrayList<>();
    private final List<String> javaPackages = new ArrayList<>();
    private String version;
    private boolean placeholderReplacement = true;
    private String historyTable = "flyway_schema_history";
    private boolean outOfOrder;
    private boolean mixed;
    private boolean superuser;
    private Boolean isolation;
    private boolean synthetic = true;
    private boolean undo = true;
    private Duration timeout = Duration.ofMinutes(5);
    private int maxRows = 1000;
    private Rules rules = Rules.none();
    private ClassLoader classLoader = Thread.currentThread().getContextClassLoader();

    private Builder() {}

    /** Docker image, from PostgreSQL 15. Use the version that runs in production. */
    public Builder image(String image) {
      if (!IMAGE.matcher(image).matches()) throw new IllegalArgumentException("Not a Docker image name: " + image);
      this.image = image;
      return this;
    }

    /** Folders with the migrations that are already applied. None means an empty database. */
    public Builder baseline(Path... folders) {
      baseline.addAll(checked(folders, true));
      return this;
    }

    /** Folders with all the migrations, old and new. */
    public Builder candidate(Path... folders) {
      candidate.addAll(checked(folders, true));
      return this;
    }

    /**
     * Previews one version of a single set of migrations: the earlier ones become the baseline and
     * the later ones are ignored. Repeatable migrations are left out, since they expect the latest.
     */
    public Builder version(String version) {
      if (!version.matches("\\d+([._]\\d+)*")) throw new IllegalArgumentException("Not a version: " + version);
      this.version = version.replace('_', '.');
      return this;
    }

    /** SQL that a superuser runs first, for extensions or permissions that the migrations expect. */
    public Builder bootstrap(Path... files) {
      bootstrap.addAll(checked(files, false));
      return this;
    }

    /** SQL with the project's own rows, loaded after the baseline. Never use production data. */
    public Builder seed(Path... files) {
      seed.addAll(checked(files, false));
      return this;
    }

    /** Roles without login that the migrations mention, for example in GRANT. */
    public Builder roles(String... names) {
      for (String n : names) if (!ROLE.matcher(n).matches()) throw new IllegalArgumentException("Not a role name: " + n);
      roles.addAll(List.of(names));
      return this;
    }

    public Builder placeholder(String name, String value) {
      placeholders.put(name, value);
      return this;
    }

    /** False when the scripts hold texts such as ${name} that are not placeholders. */
    public Builder placeholderReplacement(boolean yes) {
      placeholderReplacement = yes;
      return this;
    }

    /** Schemas that Flyway manages; the first one holds its history. */
    public Builder schemas(String... names) {
      schemas.addAll(List.of(names));
      return this;
    }

    /** Packages with Java migrations. They run in this process, so only use code you trust. */
    public Builder javaMigrations(String... packages) {
      for (String p : packages) javaPackages.add(p.replace('.', '/'));
      return this;
    }

    public Builder classLoader(ClassLoader loader) {
      classLoader = Objects.requireNonNull(loader);
      return this;
    }

    public Builder historyTable(String name) {
      historyTable = Objects.requireNonNull(name);
      return this;
    }

    public Builder outOfOrder(boolean allow) {
      outOfOrder = allow;
      return this;
    }

    public Builder mixed(boolean allow) {
      mixed = allow;
      return this;
    }

    /** Runs the migrations as a superuser. They can then run programs inside the container. */
    public Builder superuser(boolean yes) {
      superuser = yes;
      return this;
    }

    /** True demands a container without internet access; false gives it up. By default, when possible. */
    public Builder isolated(boolean demand) {
      isolation = demand;
      return this;
    }

    /** Whether to try again with invented rows when a statement finds nothing to work on. */
    public Builder synthetic(boolean yes) {
      synthetic = yes;
      return this;
    }

    /** Whether to write an undo script and check it. */
    public Builder undo(boolean yes) {
      undo = yes;
      return this;
    }

    public Builder timeout(Duration limit) {
      timeout = Objects.requireNonNull(limit);
      return this;
    }

    /** How many rows of each table the report details. The counts are always complete. */
    public Builder maxRows(int rows) {
      if (rows < 1) throw new IllegalArgumentException("At least one row");
      maxRows = rows;
      return this;
    }

    public Builder rules(Rules rules) {
      this.rules = Objects.requireNonNull(rules);
      return this;
    }

    public PgPreview build() {
      if (candidate.isEmpty() && javaPackages.isEmpty()) throw new IllegalArgumentException("Say where the migrations are with candidate(...)");
      if (version != null && !baseline.isEmpty()) throw new IllegalArgumentException("Use either baseline(...) or version(...)");
      return new PgPreview(this);
    }

    private static List<Path> checked(Path[] paths, boolean folder) {
      for (Path p : paths) {
        if (folder ? !Files.isDirectory(p) : !Files.isRegularFile(p)) throw new IllegalArgumentException((folder ? "Not a folder: " : "Not a file: ") + p);
      }
      return List.of(paths);
    }
  }
}
