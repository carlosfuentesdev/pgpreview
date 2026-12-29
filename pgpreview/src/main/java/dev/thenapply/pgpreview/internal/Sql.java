package dev.thenapply.pgpreview.internal;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** What can be told about a statement from its text. Only used to label; never to decide what changed. */
final class Sql {
  private static final String STRING = "'[^']*+(?:''[^']*+)*+'";
  private static final Pattern LITERAL = Pattern.compile(
      "(?i)\"?([a-z_][a-z0-9_]*+)\"?\\s*+(?:::\\s*+\\w+\\s*+)?(?:=|<>|!=|~~\\*?|\\bi?like\\b|\\bin\\b|\\bnot in\\b|= ANY)"
          + "\\s*+\\(*+(?:ARRAY\\[)?\\(*+(" + STRING + "(?:(?:::[a-z \\[\\]]++)?\\)?,\\s*+\\(?" + STRING + ")*+)");
  private static final Pattern QUOTED = Pattern.compile("'([^']*+(?:''[^']*+)*+)'");
  private static final Pattern WORK = Pattern.compile(
      "(?is)(?:^|[;)(]|\\bbegin\\b|\\bthen\\b|\\bloop\\b|\\belse\\b|\\bas\\b)\\s*+(?:update\\b|delete\\s+from\\b|insert\\s+into\\b|merge\\s+into\\b)");
  private static final Pattern NEEDS_ROWS = Pattern.compile(
      "(?is)\\b(?:drop\\s+table|drop\\s+column|alter\\s+(?:column\\s+)?\\S+\\s+(?:set\\s+data\\s+)?type\\b|set\\s+not\\s+null"
          + "|add\\s+(?:constraint|check|foreign|unique|primary)|create\\s+unique\\s+index)");
  private static final Set<String> ROW_KINDS = Set.of("UPDATE", "DELETE", "INSERT", "MERGE", "TRUNCATE", "DO", "CALL", "WITH", "COPY");

  private Sql() {}

  /** Blanks comments, keeping positions, strings and quoted bodies. */
  static String withoutComments(String sql) {
    StringBuilder b = new StringBuilder(sql);
    int i = 0;
    int n = sql.length();
    while (i < n) {
      char c = sql.charAt(i);
      if (c == '\'' || c == '"') {
        i = skipQuoted(sql, i, c);
      } else if (c == '$') {
        int end = dollarEnd(sql, i);
        i = end > 0 ? end : i + 1;
      } else if (sql.startsWith("--", i)) {
        while (i < n && sql.charAt(i) != '\n') b.setCharAt(i++, ' ');
      } else if (sql.startsWith("/*", i)) {
        int depth = 0;
        do {
          int step = 1;
          if (sql.startsWith("/*", i)) {
            depth++;
            step = 2;
          } else if (sql.startsWith("*/", i)) {
            depth--;
            step = 2;
          }
          for (int k = 0; k < step && i < n; k++, i++) if (b.charAt(i) != '\n') b.setCharAt(i, ' ');
        } while (depth > 0 && i < n);
      } else {
        i++;
      }
    }
    return b.toString();
  }

  private static int skipQuoted(String s, int i, char q) {
    boolean escapes = q == '\'' && i > 0 && (s.charAt(i - 1) == 'E' || s.charAt(i - 1) == 'e');
    for (i++; i < s.length(); i++) {
      if (escapes && s.charAt(i) == '\\') i++;
      else if (s.charAt(i) == q) return i + 1;
    }
    return s.length();
  }

  private static int dollarEnd(String s, int i) {
    int j = i + 1;
    while (j < s.length() && (Character.isLetterOrDigit(s.charAt(j)) || s.charAt(j) == '_')) j++;
    if (j >= s.length() || s.charAt(j) != '$') return -1;
    String tag = s.substring(i, j + 1);
    int end = s.indexOf(tag, j + 1);
    return end < 0 ? -1 : end + tag.length();
  }

  static String kind(String sql) {
    String[] w = withoutComments(sql).strip().toUpperCase(Locale.ROOT).split("\\W+", 3);
    if (w.length < 2) return w.length == 0 ? "" : w[0];
    return Set.of("ALTER", "CREATE", "DROP", "REFRESH", "COMMENT").contains(w[0]) ? w[0] + " " + w[1] : w[0];
  }

  private static boolean definesCode(String sql) {
    return withoutComments(sql).strip().matches("(?is)create\\s+(?:or\\s+replace\\s+)?(?:constraint\\s+)?(?:function|procedure|trigger|view|rule)\\b.*");
  }

  /** Whether it reads or writes rows when it runs, and not just later when something calls it. */
  static boolean worksOnRows(String sql) {
    if (definesCode(sql)) return false;
    String kind = kind(sql);
    String plain = withoutComments(sql);
    return kind.equals("CREATE TABLE") ? plain.matches("(?is).*\\bas\\s*\\(?\\s*(?:select|with)\\b.*")
        : ROW_KINDS.contains(kind.split(" ")[0]) && (Set.of("UPDATE", "DELETE", "MERGE", "TRUNCATE", "COPY").contains(kind) || WORK.matcher(plain).find());
  }

  /** Whether existing rows decide if it loses something or fails. */
  static boolean needsRows(String sql) {
    return !definesCode(sql) && NEEDS_ROWS.matcher(withoutComments(sql)).find();
  }

  /** The table a data statement names first, or null. */
  static String withoutValues(String sql) {
    Matcher m = Pattern.compile("(?is)^\\s*(?:update\\s+(?:only\\s+)?|delete\\s+from\\s+(?:only\\s+)?|insert\\s+into\\s+|merge\\s+into\\s+(?:only\\s+)?|truncate\\s+(?:table\\s+)?(?:only\\s+)?)((?:\"[^\"]+\"|[\\w$]+)(?:\\s*\\.\\s*(?:\"[^\"]+\"|[\\w$]+))?)")
        .matcher(withoutComments(sql));
    if (!m.find()) return null;
    String t = m.group(1);
    String last = t.substring(t.lastIndexOf('.') + 1).strip();
    return last.startsWith("\"") ? last.substring(1, last.length() - 1) : last.toLowerCase(Locale.ROOT);
  }

  static boolean mentions(String sql, String name) {
    return Pattern.compile("(?i)(?<![\\w$])" + Pattern.quote(name) + "(?![\\w$])").matcher(sql).find();
  }

  /** Text constants that the statement compares with each column, by lower-case column name. */
  static Map<String, List<String>> literals(String sql) {
    Map<String, List<String>> out = new HashMap<>();
    Matcher m = LITERAL.matcher(sql);
    while (m.find()) {
      var list = out.computeIfAbsent(m.group(1).toLowerCase(Locale.ROOT), k -> new ArrayList<>());
      Matcher q = QUOTED.matcher(m.group(2));
      while (q.find()) {
        String v = q.group(1).replace("''", "'").replace("%", "");
        if (!list.contains(v)) list.add(v);
      }
    }
    return out;
  }

  static String brief(String sql, int max) {
    String s = withoutComments(sql).strip().replaceAll("\\s+", " ");
    if (s.endsWith(";")) s = s.substring(0, s.length() - 1).strip();
    return s.length() <= max ? s : s.substring(0, max - 1) + "…";
  }

  /** What a statement of the undo script acts on, without the values it carries. */
  static String withoutValues(String sql) {
    return brief(sql, 90).split(" (?:SET|VALUES|WHERE|OVERRIDING) ")[0];
  }

  /** Line of each statement in its file, found in order; 0 when the text is not there as is. */
  static final class Lines {
    private final String text;
    private int from;

    Lines(String text) {
      this.text = text == null ? "" : text.replace("\r\n", "\n");
    }

    int next(String sql) {
      String s = sql.replace("\r\n", "\n").strip();
      String code = withoutComments(s);
      int skip = 0;
      while (skip < code.length() && Character.isWhitespace(code.charAt(skip))) skip++;
      s = s.substring(skip);
      if (s.isEmpty()) return 0;
      int eol = s.indexOf('\n');
      int at = text.indexOf(s, from);
      int length = s.length();
      if (at < 0) {
        String first = eol < 0 ? s : s.substring(0, eol);
        at = text.indexOf(first, from);
        length = first.length();
      }
      if (at < 0) return 0;
      from = at + length;
      return 1 + (int) text.substring(0, at).chars().filter(c -> c == '\n').count();
    }
  }
}
