package dev.draftwatch.exec;

/**
 * An executor could not do what was asked. From {@code submit}, the job becomes FAILED: with
 * SUBMISSION_UNAVAILABLE, which is retried, if the refusal is {@linkplain #isTemporary()
 * temporary}, and with SUBMISSION_FAILED otherwise. From {@code status} or {@code cancel}, the
 * job is unchanged and the caller reports the error.
 */
public final class ExecutorException extends RuntimeException {
  private static final long serialVersionUID = 1L;

  private final boolean temporary;

  public ExecutorException(String message) {
    this(message, null, false);
  }

  public ExecutorException(String message, Throwable cause) {
    this(message, cause, false);
  }

  private ExecutorException(String message, Throwable cause, boolean temporary) {
    super(message, cause);
    this.temporary = temporary;
  }

  /**
   * A refusal that the same request can get past later, such as a scheduler that was briefly
   * unable to take a job. A job refused this way is submitted again on a later attempt.
   */
  public static ExecutorException temporary(String message) {
    return new ExecutorException(message, null, true);
  }

  /** True if the same request may succeed later; see {@link #temporary}. */
  public boolean isTemporary() {
    return temporary;
  }
}
