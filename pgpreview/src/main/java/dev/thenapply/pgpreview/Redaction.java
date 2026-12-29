package dev.thenapply.pgpreview;

import dev.thenapply.pgpreview.PreviewReport.CellChange;
import dev.thenapply.pgpreview.PreviewReport.CellDiff;
import dev.thenapply.pgpreview.PreviewReport.DiffKind;
import dev.thenapply.pgpreview.PreviewReport.Failure;
import dev.thenapply.pgpreview.PreviewReport.Origin;
import dev.thenapply.pgpreview.PreviewReport.RowChange;
import dev.thenapply.pgpreview.PreviewReport.RuleResult;
import dev.thenapply.pgpreview.PreviewReport.SchemaChange;
import dev.thenapply.pgpreview.PreviewReport.StatementInfo;
import dev.thenapply.pgpreview.PreviewReport.Synthetic;
import dev.thenapply.pgpreview.PreviewReport.TableChange;
import dev.thenapply.pgpreview.PreviewReport.Undo;
import dev.thenapply.pgpreview.report.Json;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Takes out of a report what should not be read in a pull request.
 *
 * <p>Values written in the migrations are already in the repository, so they stay, unless their
 * column or their shape suggests personal data. Values that come from the project's own rows are
 * always hidden, whatever they look like, unless the project lists the column. This helps; it is
 * not a guarantee, and it is no reason to feed production data to the preview.
 */
public final class Redaction {
  /** Stands for a hidden value. */
  public static final String HIDDEN = "•••";

  private static final Pattern NAME = Pattern.compile(
      "(?:^|_)(?:e?_?mail|correo|phone|telephone|tel|mobile|movil|telefono|fax|password|passwd|pwd|contrasena|pass|secret|token|api_?key|private_?key|credentials?"
          + "|ssn|dni|nif|nie|nin|cif|passport|pasaporte|iban|bic|card|cvv|pan|account_?number|address|direccion|street|postcode|zip|birth|birthday|birthdate|dob|nacimiento"
          + "|first_?name|last_?name|sur_?name|full_?name|middle_?name|apellidos?|salary|ip|ip_?address|user_?agent|signature|hash|salt)(?:_|\\d|$)");
  private static final List<Pattern> SHAPES = List.of(
      Pattern.compile("[\\w.%+-]+@[\\w-]+(?:\\.[\\w-]+)+"),
      Pattern.compile("(?<![\\w-])\\+\\d[\\d ().-]{7,16}\\d(?!\\w)"),
      Pattern.compile("(?<!\\w)[A-Z]{2}\\d{2}(?: ?[A-Z0-9]{4}){3,7}(?: ?[A-Z0-9]{1,3})?(?!\\w)"),
      Pattern.compile("(?<!\\w)[XYZ]?\\d{7,8}-?[A-HJ-NP-TV-Z](?!\\w)"),
      Pattern.compile("eyJ[\\w-]{8,}\\.[\\w-]+"),
      Pattern.compile("(?<!\\w)(?:gh[pousr]_|github_pat_|sk-|sk_live_|xox[abp]-|AKIA)[\\w-]{10,}"),
      Pattern.compile("-----BEGIN [A-Z ]+-----"),
      Pattern.compile("\\$2[aby]\\$\\d\\d\\$"));

  private static final Pattern CARD = Pattern.compile("(?<![\\w-])(?:\\d[ -]?){12,18}\\d(?![\\w-])");

  private final Set<String> show;
  private final Set<String> hide;

  /**
   * @param show "table.column" names whose values may always be shown
   * @param hide "table.column" names that are always hidden
   */
  public Redaction(Set<String> show, Set<String> hide) {
    this.show = Set.copyOf(show);
    this.hide = Set.copyOf(hide);
  }

  public static Redaction standard() {
    return new Redaction(Set.of(), Set.of());
  }

  public PreviewReport apply(PreviewReport r) {
    if (r.redacted()) return r;
    boolean own = r.environment().seeded();
    Synthetic s = r.synthetic() == null ? null
        : new Synthetic(r.synthetic().filled(), tables(r.synthetic().tables()), failure(r.synthetic().failure(), false));
    Undo undo = new Undo(r.undo().status(), r.undo().reasons().stream().map(x -> message(x, own)).toList(), List.of());
    List<StatementInfo> statements = r.statements().stream()
        .map(x -> new StatementInfo(x.id(), x.migration(), x.line(), mask(x.sql()), x.kind(), x.locks(), x.rewrites(), x.scans(), x.inconclusive(), x.sampled())).toList();
    List<SchemaChange> schema = r.schema().stream().map(x -> new SchemaChange(x.action(), x.kind(), x.name(), mask(x.before()), mask(x.after()), x.values())).toList();
    // The detail of the undo rule is a message of PostgreSQL; the others are counts and names.
    List<RuleResult> rules = r.rules().stream().map(x -> new RuleResult(x.rule(), x.table(), x.migration(), x.line(),
        x.rule().equals("undo") ? message(x.detail(), own) : mask(x.detail()), mask(x.reason()))).toList();
    return new PreviewReport(r.format(), true, r.environment(), failure(r.failure(), own), r.migrations(), statements, tables(r.tables()), schema,
        r.sequences(), undo, s, r.check(), rules);
  }

  private static Failure failure(Failure f, boolean own) {
    return f == null ? null : new Failure(f.migration(), f.line(), message(f.message(), own));
  }

  /** PostgreSQL repeats values in its messages, so with the project's own rows only the first part stays. */
  static String message(String m, boolean own) {
    m = m.split("\\R| Detail: | Where: ")[0];
    if (own) m = m.replaceAll("\"[^\"]*\"(?=\\s*$)", '"' + HIDDEN + '"').replaceAll(": \".*", ": " + HIDDEN);
    return mask(m);
  }

  private List<TableChange> tables(List<TableChange> tables) {
    return tables.stream().map(t -> new TableChange(t.table(), t.inserted(), t.updated(), t.deleted(), t.explained(),
        t.rows().stream().map(r -> row(t.table(), r)).toList())).toList();
  }

  private RowChange row(String table, RowChange r) {
    Map<String, String> key = new LinkedHashMap<>();
    r.key().forEach((c, v) -> key.put(c, hidden(table, c, r.origin()) && !(identifier(v) && !secret(table, c)) ? HIDDEN : mask(v)));
    List<CellChange> cells = new ArrayList<>();
    for (CellChange c : r.cells()) {
      if (hidden(table, c.column(), r.origin())) {
        CellDiff d = c.diff() == null ? null : new CellDiff(DiffKind.PLAIN, List.of(), List.of(), 0, false, List.of());
        cells.add(new CellChange(c.column(), c.type(), c.before() == null ? null : HIDDEN, c.after() == null ? null : HIDDEN, d, true, c.unstable()));
      } else {
        cells.add(show.contains(table + "." + c.column()) ? c : masked(c));
      }
    }
    return new RowChange(r.operation(), key, cells, r.statements(), r.via(), r.origin());
  }

  /** A plain number says which row it is without saying whose. */
  private static boolean identifier(String v) {
    return v != null && v.matches("\\d{1,7}");
  }

  /** Hidden for what the column is, not for where the row comes from: a short number can be a postcode. */
  private boolean secret(String table, String column) {
    return hide.contains(table + "." + column) || sensitive(column);
  }

  private boolean hidden(String table, String column, Origin origin) {
    String full = table + "." + column;
    if (hide.contains(full)) return true;
    if (show.contains(full) || origin == Origin.SYNTHETIC) return false;
    return origin == Origin.SEED || sensitive(column);
  }

  static boolean sensitive(String column) {
    String snake = column.replaceAll("(?<=[a-z0-9])(?=[A-Z])", "_").replaceAll("[^\\p{L}\\d]+", "_").toLowerCase(Locale.ROOT);
    return NAME.matcher(snake).find();
  }

  private static CellChange masked(CellChange c) {
    CellDiff d = c.diff();
    if (d != null) {
      d = new CellDiff(d.kind(), d.removed().stream().map(Redaction::mask).toList(), d.added().stream().map(Redaction::mask).toList(), d.same(), d.reordered(),
          d.paths().stream().map(p -> {
            boolean s = sensitive(p.path().substring(p.path().lastIndexOf('/') + 1));
            return new PreviewReport.PathChange(p.path(), s && p.before() != null ? HIDDEN : json(p.before()), s && p.after() != null ? HIDDEN : json(p.after()));
          }).toList());
    }
    String before = c.type().startsWith("json") ? json(c.before()) : mask(c.before());
    String after = c.type().startsWith("json") ? json(c.after()) : mask(c.after());
    return new CellChange(c.column(), c.type(), before, after, d, false, c.unstable());
  }

  private static String json(String v) {
    if (v == null) return null;
    try {
      return Json.write(clean(Json.parse(v)));
    } catch (IllegalArgumentException e) {
      return mask(v);
    }
  }

  private static Object clean(Object v) {
    if (v instanceof Map<?, ?> m) {
      Map<String, Object> out = new LinkedHashMap<>();
      m.forEach((k, x) -> out.put((String) k, x != null && sensitive((String) k) ? HIDDEN : clean(x)));
      return out;
    }
    if (v instanceof List<?> l) {
      List<Object> out = new ArrayList<>();
      l.forEach(x -> out.add(clean(x)));
      return out;
    }
    return v instanceof String s ? mask(s) : v;
  }

  static String mask(String v) {
    if (v == null) return null;
    for (Pattern p : SHAPES) v = p.matcher(v).replaceAll(HIDDEN);
    return CARD.matcher(v).replaceAll(m -> luhn(m.group()) ? HIDDEN : Matcher.quoteReplacement(m.group()));
  }

  /** Check digit of payment cards, so that ordinary long numbers stay readable. */
  private static boolean luhn(String number) {
    String d = number.replaceAll("\\D", "");
    int sum = 0;
    for (int i = 0; i < d.length(); i++) {
      int n = d.charAt(d.length() - 1 - i) - '0';
      if (i % 2 == 1) n = n * 2 > 9 ? n * 2 - 9 : n * 2;
      sum += n;
    }
    return sum % 10 == 0;
  }
}
