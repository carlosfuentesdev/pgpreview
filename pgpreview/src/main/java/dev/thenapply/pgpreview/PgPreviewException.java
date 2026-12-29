package dev.thenapply.pgpreview;

/** The preview itself could not run. A migration that fails is not an exception: it is a report. */
public final class PgPreviewException extends RuntimeException {
  private static final long serialVersionUID = 1L;

  public PgPreviewException(String message) {
    super(message);
  }

  public PgPreviewException(String message, Throwable cause) {
    super(message, cause);
  }
}
