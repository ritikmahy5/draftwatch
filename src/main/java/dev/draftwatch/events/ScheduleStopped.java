package dev.draftwatch.events;

import java.nio.file.Path;
import java.time.Instant;
import java.util.Objects;

/**
 * The scheduled watch has stopped: its script could not resubmit itself, even after retrying,
 * so no further pass runs until someone runs {@code draftwatch schedule} again.
 */
public final class ScheduleStopped implements Event {
  private final Instant at;
  private final String stoppedAt;
  private final Path log;

  /**
   * @param stoppedAt when the script recorded the stop, as written in {@code schedule/stopped}
   * @param log the schedule's log, which holds sbatch's messages
   */
  public ScheduleStopped(Instant at, String stoppedAt, Path log) {
    this.at = Objects.requireNonNull(at, "at");
    this.stoppedAt = Objects.requireNonNull(stoppedAt, "stoppedAt");
    this.log = Objects.requireNonNull(log, "log");
  }

  @Override
  public Instant at() {
    return at;
  }

  public String stoppedAt() {
    return stoppedAt;
  }

  public Path log() {
    return log;
  }

  @Override
  public String toString() {
    return "ScheduleStopped{at " + stoppedAt + "}";
  }
}
