package dev.thenapply.pgpreview.report;

/** Turns any text into Markdown that shows it and does nothing else. */
final class Escape {
  private Escape() {}

  /**
   * Inline code. HTML code tags are used instead of backticks, so no run of backticks can close
   * it; every character with a meaning in Markdown, HTML or GitHub becomes an entity.
   */
  static String code(String s) {
    return "<code>" + text(s) + "</code>";
  }

  static String text(String s) {
    StringBuilder b = new StringBuilder(s.length() + 16);
    s.codePoints().forEach(c -> {
      if (c == '\n') b.append("⏎");
      else if (c == '\t') b.append(' ');
      else if (invisible(c)) b.append("⟨U+%04X⟩".formatted(c));
      else if (Character.isLetterOrDigit(c) || c > 0x7F || " .,;%+=?".indexOf(c) >= 0) b.appendCodePoint(c);
      else b.append("&#").append(c).append(';');
    });
    // Stops automatic links, which need no special character: www.example.com
    return b.toString().replaceAll("(?i)\\bwww\\.", "www&#46;");
  }

  /** Control, direction and zero-width characters can make a text look like another one. */
  private static boolean invisible(int c) {
    int type = Character.getType(c);
    return type == Character.CONTROL || type == Character.FORMAT || type == Character.LINE_SEPARATOR || type == Character.PARAGRAPH_SEPARATOR
        || type == Character.SURROGATE || type == Character.PRIVATE_USE || type == Character.UNASSIGNED || c == 0x115F || c == 0x1160 || c == 0x3164 || c == 0xFFA0;
  }
}
