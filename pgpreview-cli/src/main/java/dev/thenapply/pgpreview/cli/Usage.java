package dev.thenapply.pgpreview.cli;

/** Something the person who runs the program has to fix. */
final class Usage extends RuntimeException {
  private static final long serialVersionUID = 1L;

  Usage(String message) {
    super(message);
  }
}
