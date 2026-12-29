package dev.thenapply.pgpreview.report;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The JSON this project needs and nothing more, so the library adds no parser to the project that
 * uses it. Numbers keep their text, because a preview must not round what it shows.
 */
public final class Json {
  private static final int MAX_DEPTH = 200;

  /** A number exactly as it was written. */
  public record Num(String text) {
    @Override
    public String toString() {
      return text;
    }
  }

  private final String s;
  private int i;
  private int depth;

  private Json(String s) {
    this.s = s;
  }

  /** Returns Map, List, String, {@link Num}, Boolean or null. */
  public static Object parse(String text) {
    Json p = new Json(text);
    p.space();
    Object v = p.value();
    p.space();
    if (p.i != text.length()) throw p.error("unexpected text after the value");
    return v;
  }

  private Object value() {
    if (i >= s.length()) throw error("unexpected end");
    if (++depth > MAX_DEPTH) throw error("nested too deeply");
    try {
      char c = s.charAt(i);
      if (c == '{') return object();
      if (c == '[') return array();
      if (c == '"') return string();
      if (s.startsWith("true", i)) return word(4, Boolean.TRUE);
      if (s.startsWith("false", i)) return word(5, Boolean.FALSE);
      if (s.startsWith("null", i)) return word(4, null);
      int from = i;
      while (i < s.length() && "+-.0123456789eE".indexOf(s.charAt(i)) >= 0) i++;
      String n = s.substring(from, i);
      if (!n.matches("-?(0|[1-9]\\d*+)(\\.\\d++)?([eE][+-]?\\d++)?")) throw error("not a value");
      return new Num(n);
    } finally {
      depth--;
    }
  }

  private Object word(int length, Object v) {
    i += length;
    return v;
  }

  private Map<String, Object> object() {
    Map<String, Object> m = new LinkedHashMap<>();
    i++;
    space();
    if (take('}')) return m;
    do {
      space();
      String k = string();
      space();
      need(':');
      space();
      m.put(k, value());
      space();
    } while (take(','));
    need('}');
    return m;
  }

  private List<Object> array() {
    List<Object> l = new ArrayList<>();
    i++;
    space();
    if (take(']')) return l;
    do {
      space();
      l.add(value());
      space();
    } while (take(','));
    need(']');
    return l;
  }

  private String string() {
    need('"');
    StringBuilder b = new StringBuilder();
    while (true) {
      if (i >= s.length()) throw error("string without an end");
      char c = s.charAt(i++);
      if (c == '"') return b.toString();
      if (c < 0x20) throw error("control character in a string");
      if (c != '\\') {
        b.append(c);
        continue;
      }
      if (i >= s.length()) throw error("string without an end");
      char e = s.charAt(i++);
      switch (e) {
        case '"', '\\', '/' -> b.append(e);
        case 'b' -> b.append('\b');
        case 'f' -> b.append('\f');
        case 'n' -> b.append('\n');
        case 'r' -> b.append('\r');
        case 't' -> b.append('\t');
        case 'u' -> {
          if (i + 4 > s.length() || !s.substring(i, i + 4).matches("[0-9a-fA-F]{4}")) throw error("bad escape");
          b.append((char) Integer.parseInt(s.substring(i, i + 4), 16));
          i += 4;
        }
        default -> throw error("bad escape");
      }
    }
  }

  private void space() {
    while (i < s.length() && " \t\r\n".indexOf(s.charAt(i)) >= 0) i++;
  }

  private boolean take(char c) {
    if (i < s.length() && s.charAt(i) == c) {
      i++;
      return true;
    }
    return false;
  }

  private void need(char c) {
    if (!take(c)) throw error("expected " + c);
  }

  private IllegalArgumentException error(String what) {
    return new IllegalArgumentException("Not valid JSON at character " + i + ": " + what);
  }

  // ---- writing ---------------------------------------------------------------------------------

  /** Writes records, maps, lists, enums and plain values. */
  public static String write(Object v) {
    StringBuilder b = new StringBuilder();
    write(b, v);
    return b.toString();
  }

  private static void write(StringBuilder b, Object v) {
    switch (v) {
      case null -> b.append("null");
      case Num n -> b.append(n.text());
      case Number n -> b.append(n);
      case Boolean x -> b.append(x);
      case Enum<?> e -> quote(b, e.name());
      case Map<?, ?> m -> {
        b.append('{');
        boolean first = true;
        for (var e : m.entrySet()) {
          if (!first) b.append(',');
          first = false;
          quote(b, String.valueOf(e.getKey()));
          b.append(':');
          write(b, e.getValue());
        }
        b.append('}');
      }
      case Iterable<?> l -> {
        b.append('[');
        boolean first = true;
        for (Object x : l) {
          if (!first) b.append(',');
          first = false;
          write(b, x);
        }
        b.append(']');
      }
      case Record r -> {
        Map<String, Object> m = new LinkedHashMap<>();
        for (var c : r.getClass().getRecordComponents()) {
          try {
            m.put(c.getName(), c.getAccessor().invoke(r));
          } catch (IllegalAccessException | InvocationTargetException e) {
            throw new IllegalStateException(e);
          }
        }
        write(b, m);
      }
      default -> quote(b, v.toString());
    }
  }

  private static void quote(StringBuilder b, String s) {
    b.append('"');
    for (int i = 0; i < s.length(); i++) {
      char c = s.charAt(i);
      switch (c) {
        case '"' -> b.append("\\\"");
        case '\\' -> b.append("\\\\");
        case '\n' -> b.append("\\n");
        case '\r' -> b.append("\\r");
        case '\t' -> b.append("\\t");
        default -> {
          if (c < 0x20 || Character.isSurrogate(c) || c == '\u2028' || c == '\u2029') b.append("\\u%04x".formatted((int) c));
          else b.append(c);
        }
      }
    }
    b.append('"');
  }

  // ---- reading into records --------------------------------------------------------------------

  /** Strict: a missing, extra or mistyped field is an error, since the file may come from a fork. */
  public static <T extends Record> T read(String text, Class<T> type) {
    return type.cast(convert(parse(text), type, "$"));
  }

  private static Object convert(Object v, Type type, String at) {
    if (type instanceof ParameterizedType p) {
      if (v == null) return null;
      if (p.getRawType() == List.class) {
        if (!(v instanceof List<?> l)) throw wrong(at);
        List<Object> out = new ArrayList<>(l.size());
        for (int i = 0; i < l.size(); i++) out.add(convert(l.get(i), p.getActualTypeArguments()[0], at + "[" + i + "]"));
        return out;
      }
      if (!(v instanceof Map<?, ?> m)) throw wrong(at);
      Map<String, Object> out = new LinkedHashMap<>();
      m.forEach((k, x) -> out.put((String) k, convert(x, p.getActualTypeArguments()[1], at + "." + k)));
      return out;
    }
    Class<?> c = (Class<?>) type;
    if (v == null) {
      if (c.isPrimitive()) throw wrong(at);
      return null;
    }
    if (c == String.class && v instanceof String) return v;
    if (c == boolean.class && v instanceof Boolean) return v;
    try {
      if ((c == int.class || c == Integer.class) && v instanceof Num n) return Integer.parseInt(n.text());
      if (c == long.class && v instanceof Num n) return Long.parseLong(n.text());
    } catch (NumberFormatException e) {
      throw wrong(at);
    }
    if (c.isEnum() && v instanceof String s) {
      for (Object e : c.getEnumConstants()) if (((Enum<?>) e).name().equals(s)) return e;
      throw wrong(at);
    }
    if (c.isRecord() && v instanceof Map<?, ?> m) {
      var parts = c.getRecordComponents();
      if (m.size() != parts.length) throw wrong(at);
      Object[] args = new Object[parts.length];
      Class<?>[] types = new Class<?>[parts.length];
      for (int i = 0; i < parts.length; i++) {
        if (!m.containsKey(parts[i].getName())) throw wrong(at + "." + parts[i].getName());
        args[i] = convert(m.get(parts[i].getName()), parts[i].getGenericType(), at + "." + parts[i].getName());
        types[i] = parts[i].getType();
      }
      try {
        return c.getDeclaredConstructor(types).newInstance(args);
      } catch (ReflectiveOperationException e) {
        throw new IllegalArgumentException("Not a pgpreview report at " + at, e);
      }
    }
    throw wrong(at);
  }

  private static IllegalArgumentException wrong(String at) {
    return new IllegalArgumentException("Not a pgpreview report: unexpected value at " + (at.length() > 120 ? at.substring(0, 120) : at));
  }
}
