package dev.thenapply.pgpreview.cli;

import dev.thenapply.pgpreview.Redaction;
import dev.thenapply.pgpreview.Rules;
import dev.thenapply.pgpreview.Rules.Rule;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import org.snakeyaml.engine.v2.api.Load;
import org.snakeyaml.engine.v2.api.LoadSettings;
import org.snakeyaml.engine.v2.exceptions.YamlEngineException;

/** The file .pgpreview.yml. An unknown or mistyped option is an error, never ignored. */
final class Config {
  static final String FILE = ".pgpreview.yml";
  private static final Set<String> OPTIONS = Set.of("image", "migrations", "seed", "bootstrap", "roles", "schemas", "placeholders", "placeholder-replacement", "history-table",
      "out-of-order", "mixed", "superuser", "isolated", "synthetic", "undo", "timeout-seconds", "language", "show", "hide", "rules");

  private final Map<String, Object> values;

  private Config(Map<String, Object> values) {
    this.values = values;
  }

  static Config read(Path file) {
    if (file == null) return new Config(Map.of());
    try {
      return parse(Files.readString(file));
    } catch (IOException e) {
      throw new Usage("Could not read " + file + ": " + e.getMessage());
    }
  }

  static Config parse(String text) {
    Object v;
    try {
      v = new Load(LoadSettings.builder().setLabel(FILE).setAllowDuplicateKeys(false).setMaxAliasesForCollections(10).setCodePointLimit(200_000).build()).loadFromString(text);
    } catch (YamlEngineException e) {
      throw new Usage(FILE + " is not valid YAML: " + e.getMessage());
    }
    if (v == null) return new Config(Map.of());
    if (!(v instanceof Map<?, ?> m)) throw new Usage(FILE + " must be a list of options");
    Map<String, Object> out = new LinkedHashMap<>();
    m.forEach((k, x) -> out.put(String.valueOf(k), x));
    known(out.keySet(), OPTIONS, "option");
    return new Config(out);
  }

  private static void known(Set<String> given, Set<String> valid, String what) {
    Set<String> odd = new HashSet<>(given);
    odd.removeAll(valid);
    if (!odd.isEmpty()) throw new Usage("Unknown " + what + " in " + FILE + ": " + String.join(", ", odd) + ". Valid ones: " + String.join(", ", new TreeSet<>(valid)));
  }

  String text(String option, String otherwise) {
    Object v = values.get(option);
    if (v == null) return otherwise;
    if (v instanceof Map || v instanceof List) throw new Usage(option + " must be a text");
    return v.toString();
  }

  /** Null when it is not written, so that each default lives in one place. */
  Boolean flag(String option) {
    Object v = values.get(option);
    if (v == null || v instanceof Boolean) return (Boolean) v;
    throw new Usage(option + " must be true or false");
  }

  List<String> list(String option) {
    return strings(values.get(option), option);
  }

  private static List<String> strings(Object v, String option) {
    if (v == null) return List.of();
    if (v instanceof String s) return List.of(s);
    if (!(v instanceof List<?> l)) throw new Usage(option + " must be a list");
    List<String> out = new ArrayList<>();
    for (Object x : l) {
      if (x == null || x instanceof Map || x instanceof List) throw new Usage(option + " must be a list of texts");
      out.add(x.toString());
    }
    return out;
  }

  Map<String, String> placeholders() {
    Map<String, String> out = new LinkedHashMap<>();
    if (values.get("placeholders") == null) return out;
    if (!(values.get("placeholders") instanceof Map<?, ?> m)) throw new Usage("placeholders must be name: value pairs");
    m.forEach((k, v) -> out.put(String.valueOf(k), String.valueOf(v)));
    return out;
  }

  int seconds() {
    return (int) number(values.get("timeout-seconds"), "timeout-seconds", 300);
  }

  private static long number(Object v, String option, long otherwise) {
    if (v == null) return otherwise;
    if (v instanceof Integer || v instanceof Long) {
      long n = ((Number) v).longValue();
      if (n > 0 && n <= 1_000_000_000) return n;
    }
    throw new Usage(option + " must be a positive whole number");
  }

  Redaction redaction() {
    for (String o : List.of("show", "hide")) for (String c : list(o)) if (!c.contains(".")) throw new Usage(o + " takes table.column names, not " + c);
    return new Redaction(Set.copyOf(list("show")), Set.copyOf(list("hide")));
  }

  Rules rules() {
    Rules r = Rules.none();
    if (values.get("rules") == null) return r;
    if (!(values.get("rules") instanceof Map<?, ?> m)) throw new Usage("rules must be name: value pairs");
    Map<String, Rule> names = new LinkedHashMap<>();
    for (Rule x : Rule.values()) names.put(x.text(), x);
    Set<String> valid = new HashSet<>(names.keySet());
    valid.addAll(Set.of("max-rows", "undo"));
    Set<String> given = new HashSet<>();
    m.keySet().forEach(k -> given.add(String.valueOf(k)));
    known(given, valid, "rule");
    m.forEach((k, v) -> {
      String name = String.valueOf(k);
      if (name.equals("max-rows")) {
        r.maxRows(number(v, "rules.max-rows", 1));
      } else if (name.equals("undo")) {
        if (!(v instanceof Boolean b)) throw new Usage("rules.undo must be true or false");
        if (b) r.requireUndo();
      } else if (v instanceof Boolean b) {
        if (b) r.forbid(names.get(name), "*");
      } else {
        r.forbid(names.get(name), strings(v, "rules." + name).toArray(String[]::new));
      }
    });
    return r;
  }
}
