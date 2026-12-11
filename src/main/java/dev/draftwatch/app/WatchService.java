package dev.draftwatch.app;

import dev.draftwatch.config.CompletionSpec;
import dev.draftwatch.config.DraftwatchConfig;
import dev.draftwatch.config.TargetConfig;
import dev.draftwatch.discovery.CheckpointInspector;
import dev.draftwatch.discovery.CheckpointRejectedException;
import dev.draftwatch.discovery.CheckpointSource;
import dev.draftwatch.discovery.CompletionPolicy;
import dev.draftwatch.discovery.Discovery;
import dev.draftwatch.domain.Baseline;
import dev.draftwatch.domain.Checkpoint;
import dev.draftwatch.domain.Probe;
import dev.draftwatch.domain.ResolvedProbe;
import dev.draftwatch.exec.ExecutorException;
import dev.draftwatch.exec.Job;
import dev.draftwatch.exec.JobState;
import dev.draftwatch.fingerprint.FingerprintException;
import dev.draftwatch.harness.ProbeResolver;
import dev.draftwatch.harness.PromptSetException;
import dev.draftwatch.store.BaselineRepository;
import dev.draftwatch.store.JobRepository;
import dev.draftwatch.trigger.History;
import dev.draftwatch.trigger.TriggerChain;
import java.time.Clock;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Function;

/**
 * One {@code watch} pass (ARCHITECTURE.md, "Concurrency"), run under the state
 * lock by the caller:
 *
 * <ol>
 *   <li>A baseline checkpoint without a result or job for a probe is measured (SPEC.md F5),
 *       bypassing trigger rules but never duplicating a job.
 *   <li>Each target's checkpoint source is polled; every complete checkpoint, in step order, goes
 *       through the target's trigger chain once per probe, and accepted ones are submitted.
 *   <li>Every unfinished job is advanced once: polled, its result stored and detected, or
 *       retried. A job the executor cannot be asked about is reported and left as it was.
 * </ol>
 *
 * <p>A submission the executor was only briefly unable to take (SUBMISSION_UNAVAILABLE) is
 * reported as an error and submitted again on the next pass, not moments later in this one, so
 * a short outage of the scheduler does not use up the job's retries at once.
 */
public final class WatchService {
  private final DraftwatchConfig config;
  private final Function<TargetConfig, CheckpointSource> sources;
  private final Function<TargetConfig, TriggerChain> chains;
  private final ProbeResolver resolver;
  private final MeasurementRunner runner;
  private final History history;
  private final BaselineRepository baselines;
  private final CheckpointInspector inspector;
  private final Function<CompletionSpec, CompletionPolicy> completion;
  private final JobRepository jobs;
  private final Clock clock;

  public WatchService(
      DraftwatchConfig config,
      Function<TargetConfig, CheckpointSource> sources,
      Function<TargetConfig, TriggerChain> chains,
      ProbeResolver resolver,
      MeasurementRunner runner,
      History history,
      BaselineRepository baselines,
      CheckpointInspector inspector,
      Function<CompletionSpec, CompletionPolicy> completion,
      JobRepository jobs,
      Clock clock) {
    this.config = Objects.requireNonNull(config, "config");
    this.sources = Objects.requireNonNull(sources, "sources");
    this.chains = Objects.requireNonNull(chains, "chains");
    this.resolver = Objects.requireNonNull(resolver, "resolver");
    this.runner = Objects.requireNonNull(runner, "runner");
    this.history = Objects.requireNonNull(history, "history");
    this.baselines = Objects.requireNonNull(baselines, "baselines");
    this.inspector = Objects.requireNonNull(inspector, "inspector");
    this.completion = Objects.requireNonNull(completion, "completion");
    this.jobs = Objects.requireNonNull(jobs, "jobs");
    this.clock = Objects.requireNonNull(clock, "clock");
  }

  public PassReport pass() {
    List<String> errors = new ArrayList<>();
    Map<String, ResolvedProbe> probes = resolveProbes(errors);
    List<Job> baselineSubmitted = new ArrayList<>();
    List<Discovery.Skipped> skipped = new ArrayList<>();
    List<PassReport.Submitted> submitted = new ArrayList<>();
    List<Job> finished = new ArrayList<>();
    Map<String, Integer> notMeasured = new TreeMap<>();
    Set<String> refusedThisPass = new HashSet<>();
    for (TargetConfig target : config.targets()) {
      measureBaseline(target, probes, baselineSubmitted, finished, errors, refusedThisPass);
      Discovery discovery = sources.apply(target).poll();
      skipped.addAll(discovery.skipped());
      TriggerChain chain = chains.apply(target);
      for (Checkpoint checkpoint : discovery.checkpoints()) {
        for (String probeId : target.probeIds()) {
          ResolvedProbe probe = probes.get(probeId);
          if (probe == null) {
            continue; // reported once in errors
          }
          TriggerChain.Outcome outcome = chain.decide(checkpoint, probe, history);
          if (outcome.accepted()) {
            Job job = runner.submit(runner.create(checkpoint, probe));
            if (runner.isDone(job)) {
              finished.add(job); // refused by the executor: it never ran
            } else if (job.state() == JobState.FAILED) {
              refusedForNow(job, errors, refusedThisPass);
            } else {
              submitted.add(
                  new PassReport.Submitted(
                      job, outcome.rule().map(r -> r + ": ").orElse("") + outcome.reason()));
            }
          } else {
            notMeasured.merge(outcome.rule().orElse("?"), 1, Integer::sum);
          }
        }
      }
    }
    int active = 0;
    for (Job job : jobs.all()) {
      if (runner.isDone(job)) {
        continue;
      }
      if (refusedThisPass.contains(job.id())) {
        active++; // refused moments ago: the next pass submits it again
        continue;
      }
      Job next;
      try {
        next = runner.advance(job);
      } catch (ExecutorException e) {
        errors.add("job " + job.id() + " not polled: " + e.getMessage());
        active++;
        continue;
      }
      if (runner.isDone(next)) {
        finished.add(next);
      } else {
        if (next.state() == JobState.FAILED) {
          refusedForNow(next, errors, refusedThisPass); // its retry was refused for now, too
        }
        active++;
      }
    }
    return new PassReport(
        clock.instant(),
        errors,
        skipped,
        baselineSubmitted,
        submitted,
        notMeasured,
        finished,
        active);
  }

  /**
   * Reports a job whose submission the executor was briefly unable to take; it stays FAILED with
   * a retry left, and the next pass submits it again.
   */
  private static void refusedForNow(Job job, List<String> errors, Set<String> refusedThisPass) {
    refusedThisPass.add(job.id());
    errors.add(
        "job " + job.id() + " (target " + job.spec().checkpoint().targetName() + ", step "
            + job.spec().checkpoint().step() + ", probe " + job.spec().probe().probe().id()
            + ", attempt " + job.attempt() + ") was not submitted; the next pass submits it"
            + " again: " + job.lastChange().cause());
  }

  private Map<String, ResolvedProbe> resolveProbes(List<String> errors) {
    Map<String, ResolvedProbe> resolved = new LinkedHashMap<>();
    for (Probe probe : config.probes()) {
      try {
        resolved.put(probe.id(), resolver.resolve(probe));
      } catch (FingerprintException | PromptSetException e) {
        errors.add("probe " + probe.id() + " cannot be resolved: " + e.getMessage());
      }
    }
    return resolved;
  }

  private void measureBaseline(
      TargetConfig target,
      Map<String, ResolvedProbe> probes,
      List<Job> submitted,
      List<Job> finished,
      List<String> errors,
      Set<String> refusedThisPass) {
    Baseline baseline = baselines.get(target.name()).orElse(null);
    if (baseline == null) {
      return; // the first measured checkpoint becomes the baseline
    }
    Checkpoint checkpoint = null;
    for (String probeId : target.probeIds()) {
      ResolvedProbe probe = probes.get(probeId);
      if (probe == null
          || history.hasResult(baseline.fingerprint(), probe.hash())
          || !history.jobs(baseline.fingerprint(), probe.hash()).isEmpty()) {
        continue;
      }
      if (checkpoint == null) {
        try {
          CompletionPolicy policy = completion.apply(target.completion());
          checkpoint = inspector.inspect(target.target(), baseline.path(), policy);
        } catch (CheckpointRejectedException e) {
          errors.add(
              "baseline of target " + target.name() + " cannot be measured: " + e.getMessage());
          return;
        }
        if (!checkpoint.fingerprint().equals(baseline.fingerprint())) {
          errors.add(
              "baseline of target " + target.name() + " at " + baseline.path()
                  + " has changed (fingerprint " + checkpoint.fingerprint() + ", baseline "
                  + baseline.fingerprint() + "); set it again with 'draftwatch baseline "
                  + target.name() + " <checkpoint>'");
          return;
        }
      }
      Job job = runner.submit(runner.create(checkpoint, probe));
      if (runner.isDone(job)) {
        finished.add(job);
      } else if (job.state() == JobState.FAILED) {
        refusedForNow(job, errors, refusedThisPass);
      } else {
        submitted.add(job);
      }
    }
  }
}
