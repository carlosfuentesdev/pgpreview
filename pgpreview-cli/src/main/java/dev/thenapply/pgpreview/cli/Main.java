package dev.thenapply.pgpreview.cli;

import dev.thenapply.pgpreview.PgPreview;
import dev.thenapply.pgpreview.PgPreviewException;
import dev.thenapply.pgpreview.PreviewReport;
import dev.thenapply.pgpreview.report.Json;
import dev.thenapply.pgpreview.report.Markdown;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Command line: "run" previews, "comment" writes the result in the pull request. */
public final class Main {
  /** GitHub takes 65,536 characters; the margin is for the marker and the notes. */
  private static final int COMMENT = 60_000;
  /** A job summary takes 1 MiB, in bytes. */
  private static final int SUMMARY = 300_000;
  private static final long MAX_REPORT = 40_000_000;
  /** Next to the report when the options were not on the base branch, for the "comment" command. */
  private static final String PROPOSED = "options-from-pull-request";

  private static final String HELP = """
      pgpreview: see what a PostgreSQL migration really changes. It needs Docker.

      run --base DIR --head DIR [options]    preview the migrations that are in head and not in base
        --config FILE       options file inside the project (.pgpreview.yml)
        --report FILE       write the result as JSON, with personal data hidden
        --markdown FILE     write the result as Markdown instead of showing it
        --undo FILE         write the undo script, if it was verified. It holds real values
        --language en|es

      comment --report FILE                  write the result in the pull request of this workflow
        --language en|es

      Exit code: 0 all well, 1 the migration fails or breaks a rule, 2 the preview could not run.
      """;

  private final Map<String, String> env;

  Main(Map<String, String> env) {
    this.env = env;
  }

  public static void main(String[] args) {
    System.exit(new Main(System.getenv()).run(args));
  }

  int run(String... args) {
    try {
      if (args.length == 0 || Set.of("help", "--help", "-h").contains(args[0])) {
        System.out.print(HELP);
        return args.length == 0 ? 2 : 0;
      }
      return switch (args[0]) {
        case "run" -> preview(options(args, Set.of("base", "head", "config", "report", "markdown", "undo", "language")));
        case "comment" -> comment(options(args, Set.of("report", "language")));
        case "--version" -> {
          String v = Main.class.getPackage().getImplementationVersion();
          System.out.println(v == null ? "development" : v);
          yield 0;
        }
        default -> throw new Usage("Unknown command: " + args[0]);
      };
    } catch (Usage | PgPreviewException | IllegalArgumentException e) {
      return error(e.getMessage());
    } catch (IOException e) {
      return error(e.getClass().getSimpleName() + ": " + e.getMessage());
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return error("interrupted");
    }
  }

  private int error(String message) {
    System.err.println((env.containsKey("GITHUB_ACTIONS") ? "::error title=pgpreview::" : "pgpreview: ") + oneLine(message));
    return 2;
  }

  private void notice(String message) {
    System.err.println((env.containsKey("GITHUB_ACTIONS") ? "::warning title=pgpreview::" : "pgpreview: ") + oneLine(message));
  }

  /** A line break would let a file name or an error message give orders to the runner. */
  private static String oneLine(String s) {
    return String.valueOf(s).replace("%", "%25").replace("\r", "%0D").replace("\n", "%0A");
  }

  private static Map<String, String> options(String[] args, Set<String> valid) {
    Map<String, String> out = new HashMap<>();
    for (int i = 1; i < args.length; i += 2) {
      String name = args[i].startsWith("--") ? args[i].substring(2) : "";
      if (!valid.contains(name)) throw new Usage("Unknown option: " + args[i]);
      if (i + 1 == args.length) throw new Usage(args[i] + " needs a value");
      out.put(name, args[i + 1]);
    }
    return out;
  }

  // ---- run -------------------------------------------------------------------------------------

  private int preview(Map<String, String> o) throws IOException {
    Path head = root(o, "head");
    Path base = root(o, "base");
    String file = o.getOrDefault("config", Config.FILE);
    // The options come from the base, so that a pull request cannot relax its own rules. Only a project
    // that has none there yet uses those of the pull request, and the comment says so.
    Path options = Folders.inside(base, file);
    boolean own = options != null;
    if (!own) options = Folders.inside(head, file);
    boolean proposed = !own && options != null;
    if (options == null && o.containsKey("config")) throw new Usage("There is no " + file);
    Config c = Config.read(options);
    String language = o.getOrDefault("language", c.text("language", "en"));
    if (!Set.of("en", "es").contains(language)) throw new Usage("language must be en or es");
    // For the "comment" command, which may run in another workflow without the options file.
    if (o.containsKey("report")) Files.writeString(Path.of(o.get("report")).resolveSibling("language"), language);

    List<String> names = c.list("migrations");
    if (names.isEmpty()) {
      names = Folders.find(head);
      if (names.isEmpty()) throw new Usage("No src/main/resources/db/migration folder. Say where the migrations are with \"migrations\" in " + Config.FILE);
      if (names.size() > 1) throw new Usage("Several migration folders: " + String.join(", ", names) + ". Choose with \"migrations\" in " + Config.FILE);
    }
    List<Path> before = folders(base, names);
    List<Path> after = folders(head, names);
    if (after.isEmpty()) throw new Usage("The migrations folder does not exist: " + String.join(", ", names));
    boolean java = Folders.hasJava(head, names);
    if (java) notice("Java migrations are not run here. Preview them with the JUnit extension.");
    if (Folders.contents(before).equals(Folders.contents(after))) {
      output("changed", "false");
      show(o, language.equals("es") ? "### pgpreview\n\nEsta PR ya no añade migraciones.\n" : "### pgpreview\n\nThis pull request no longer adds migrations.\n");
      return 0;
    }

    if (proposed) {
      // Nobody has reviewed them yet, so they cannot lower the protection of the machine that runs this.
      if (Boolean.TRUE.equals(c.flag("superuser"))) throw new Usage("\"superuser: true\" has to be in " + file + " on the base branch first: a pull request cannot give it to itself");
      if (Boolean.FALSE.equals(c.flag("isolated"))) throw new Usage("\"isolated: false\" has to be in " + file + " on the base branch first: a pull request cannot give it to itself");
    }
    if (o.containsKey("report")) {
      Path mark = Path.of(o.get("report")).resolveSibling(PROPOSED);
      if (proposed) Files.writeString(mark, "");
      else Files.deleteIfExists(mark);
    }

    var b = PgPreview.builder().baseline(before.toArray(Path[]::new)).candidate(after.toArray(Path[]::new))
        .bootstrap(bootstrap(base, c.list("bootstrap"))).seed(files(base, head, c.list("seed")))
        .roles(c.list("roles").toArray(String[]::new)).schemas(c.list("schemas").toArray(String[]::new))
        .timeout(Duration.ofSeconds(c.seconds())).rules(c.rules());
    if (c.text("image", null) != null) b.image(c.text("image", null));
    if (c.text("history-table", null) != null) b.historyTable(c.text("history-table", null));
    if (c.flag("placeholder-replacement") != null) b.placeholderReplacement(c.flag("placeholder-replacement"));
    if (c.flag("out-of-order") != null) b.outOfOrder(c.flag("out-of-order"));
    if (c.flag("mixed") != null) b.mixed(c.flag("mixed"));
    if (c.flag("superuser") != null) b.superuser(c.flag("superuser"));
    if (c.flag("isolated") != null) b.isolated(c.flag("isolated"));
    if (c.flag("synthetic") != null) b.synthetic(c.flag("synthetic"));
    if (c.flag("undo") != null) b.undo(c.flag("undo"));
    c.placeholders().forEach(b::placeholder);
    var redaction = c.redaction();

    PreviewReport real = b.build().run();
    PreviewReport report = redaction.apply(real);
    if (o.containsKey("report")) Files.writeString(Path.of(o.get("report")), Json.write(report));
    if (o.containsKey("undo") && real.undo().status() == PreviewReport.UndoStatus.VERIFIED) {
      Files.writeString(Path.of(o.get("undo")), String.join(";\n\n", real.undo().script()) + ";\n");
    }
    show(o, Markdown.render(report, language, SUMMARY) + (proposed ? proposedNote(language) : "") + (java ? javaNote(language) : ""));
    output("changed", "true");
    boolean bad = report.failure() != null || !report.violations().isEmpty();
    output("passed", String.valueOf(!bad));
    if (report.failure() != null) notice("The migration fails: " + report.failure().message());
    for (var v : report.violations()) notice("Rule broken: " + v.rule() + (v.table() == null ? "" : " on " + v.table()));
    return bad ? 1 : 0;
  }

  private static String proposedNote(String language) {
    return language.equals("es") ? "\n<sub>Las opciones salen de esta PR, porque la rama base aún no tiene fichero de opciones: las ha elegido su autor.</sub>\n"
        : "\n<sub>The options come from this pull request, because the base branch has no options file yet: its author chose them.</sub>\n";
  }

  private static String javaNote(String language) {
    return language.equals("es") ? "\nEl proyecto tiene migraciones en Java, que aquí no se ejecutan.\n" : "\nThis project has Java migrations, which are not run here.\n";
  }

  private static Path root(Map<String, String> o, String name) {
    if (!o.containsKey(name)) throw new Usage("Missing option: --" + name);
    Path p = Path.of(o.get(name)).toAbsolutePath().normalize();
    if (!Files.isDirectory(p)) throw new Usage("Not a folder: " + p);
    return p;
  }

  private static List<Path> folders(Path root, List<String> names) {
    List<Path> out = new ArrayList<>();
    for (String n : names) {
      Path p = Folders.inside(root, n);
      if (p != null && !Files.isDirectory(p)) throw new Usage("Not a folder: " + n);
      if (p != null) out.add(p);
    }
    return out;
  }

  /** The base copy when there is one: the seed prepares the database as it is before the change. */
  private static Path[] files(Path base, Path head, List<String> names) {
    List<Path> out = new ArrayList<>();
    for (String n : names) {
      Path p = Folders.inside(base, n);
      if (p == null) p = Folders.inside(head, n);
      if (p == null) throw new Usage("The file does not exist: " + n);
      out.add(p);
    }
    return out.toArray(Path[]::new);
  }

  /** These run as superuser, so only the reviewed copy will do. */
  private static Path[] bootstrap(Path base, List<String> names) {
    List<Path> out = new ArrayList<>();
    for (String n : names) {
      Path p = Folders.inside(base, n);
      if (p == null) throw new Usage("The bootstrap file " + n + " has to be on the base branch first, because it runs as superuser");
      out.add(p);
    }
    return out.toArray(Path[]::new);
  }

  private void show(Map<String, String> o, String markdown) throws IOException {
    if (o.containsKey("markdown")) Files.writeString(Path.of(o.get("markdown")), markdown);
    else System.out.println(markdown);
  }

  private void output(String name, String value) throws IOException {
    String file = env.get("GITHUB_OUTPUT");
    if (file != null) Files.writeString(Path.of(file), name + "=" + value + "\n", StandardOpenOption.CREATE, StandardOpenOption.APPEND);
  }

  // ---- comment ---------------------------------------------------------------------------------

  private int comment(Map<String, String> o) throws IOException, InterruptedException {
    Path file = Path.of(o.getOrDefault("report", "pgpreview.json"));
    Path chosen = file.resolveSibling("language");
    String language = o.containsKey("language") ? o.get("language") : Files.exists(chosen) && Files.size(chosen) == 2 && Files.readString(chosen).equals("es") ? "es" : "en";
    boolean none = !Files.exists(file);
    PreviewReport report = null;
    if (!none) {
      if (Files.size(file) > MAX_REPORT) throw new Usage("The report is too big");
      report = Json.read(Files.readString(file), PreviewReport.class);
      if (report.format() != PreviewReport.FORMAT) throw new Usage("The report was made by another version of pgpreview");
    }
    Object event = Json.parse(Files.readString(Path.of(need("GITHUB_EVENT_PATH"))));
    String repo = need("GITHUB_REPOSITORY");
    GitHub hub = new GitHub(env.getOrDefault("GITHUB_API_URL", "https://api.github.com"), repo, env.get("GITHUB_TOKEN"));
    Object run = GitHub.path(event, "workflow_run");
    int number;
    boolean fork;
    if (run != null) {
      String owner = String.valueOf(GitHub.path(run, "head_repository", "owner", "login"));
      number = hub.pullRequest(owner, String.valueOf(GitHub.path(run, "head_branch")), String.valueOf(GitHub.path(run, "head_sha")));
      fork = !repo.equals(GitHub.path(run, "head_repository", "full_name"));
      if (number == 0) {
        notice("No open pull request has this commit as its last one, so there is nothing to comment.");
        return 0;
      }
    } else {
      Object pr = GitHub.path(event, "pull_request");
      if (pr == null) throw new Usage("This event has no pull request");
      number = Integer.parseInt(String.valueOf(GitHub.path(pr, "number")));
      fork = !repo.equals(GitHub.path(pr, "head", "repo", "full_name"));
      if (fork) {
        notice("The pull request comes from a fork, so the result stays in the job summary. The documentation explains how to comment there too.");
        return 0;
      }
    }
    String body = none ? (language.equals("es") ? "### pgpreview\n\nEsta PR ya no añade migraciones.\n" : "### pgpreview\n\nThis pull request no longer adds migrations.\n")
        : Markdown.render(report, language, COMMENT) + (Files.exists(file.resolveSibling(PROPOSED)) ? proposedNote(language) : "");
    if (fork) {
      body += language.equals("es") ? "\n<sub>La PR viene de un fork: su autor podría haber alterado este informe.</sub>\n"
          : "\n<sub>This pull request comes from a fork, so its author could have altered this report.</sub>\n";
    }
    String url = env.get("GITHUB_SERVER_URL");
    Object id = run != null ? GitHub.path(run, "id") : env.get("GITHUB_RUN_ID");
    if (url != null && id != null && !none) {
      body += "\n<sub>[" + (language.equals("es") ? "Informe completo" : "Full report") + "](" + url + "/" + repo + "/actions/runs/" + id + ")</sub>\n";
    }
    try {
      hub.comment(number, body, none);
    } catch (GitHub.Forbidden e) {
      notice(e.getMessage() + ". Give the job \"pull-requests: write\". The result is in the job summary.");
    }
    return 0;
  }

  private String need(String name) {
    String v = env.get(name);
    if (v == null || v.isBlank()) throw new Usage("This command runs inside GitHub Actions: " + name + " is missing");
    return v;
  }
}
