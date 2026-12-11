package dev.draftwatch.bench;

import dev.draftwatch.fingerprint.CachingFingerprinter;
import dev.draftwatch.fingerprint.FingerprintCache;
import dev.draftwatch.fingerprint.FingerprintException;
import dev.draftwatch.fingerprint.FingerprintMethod;
import dev.draftwatch.fingerprint.Fingerprinter;
import dev.draftwatch.fingerprint.FullFileFingerprinter;
import dev.draftwatch.fingerprint.SampledBlockFingerprinter;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.io.UncheckedIOException;
import java.nio.file.FileVisitOption;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.SplittableRandom;
import java.util.function.LongSupplier;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Times the fingerprinting of checkpoint directories (README, "Feature Status": performance of
 * fingerprinting large checkpoints). Every directory is fingerprinted {@code --repeat} times with
 * each method, and each run is one output row:
 *
 * <ul>
 *   <li>{@code sampled}: {@link SampledBlockFingerprinter}, the default, which reads at most
 *       {@code BLOCK_COUNT × BLOCK_BYTES} bytes of each weight file;
 *   <li>{@code full}: {@link FullFileFingerprinter}, which reads every byte;
 *   <li>{@code sampled+cache}: the sampled method behind {@link CachingFingerprinter}, as
 *       {@code watch} uses it; after its first run it only lists the files and reads their size
 *       and modification time.
 * </ul>
 *
 * <p>The first run of a method may read from disk; later runs may be served from the operating
 * system's page cache. {@code --synthetic} first writes a checkpoint of weight files of
 * pseudo-random bytes, so a size can be measured without a real checkpoint.
 */
public final class FingerprintBenchmark {
  static final String USAGE =
      "usage: benchFingerprint [--repeat <n>] [--methods sampled,full,sampled+cache] <dir>...\n"
          + "       benchFingerprint --synthetic <dir> --size <bytes>[K|M|G] [--files <n>]"
          + " [--repeat <n>]\n"
          + "                        [--methods ...]";

  static final List<String> METHODS = List.of("sampled", "full", "sampled+cache");

  private static final int WRITE_CHUNK = 4 << 20;

  private final PrintStream out;
  private final LongSupplier nanoTime;

  FingerprintBenchmark(PrintStream out, LongSupplier nanoTime) {
    this.out = out;
    this.nanoTime = nanoTime;
  }

  public static void main(String[] args) {
    int code = run(Arrays.asList(args), System.out, System.err, System::nanoTime);
    System.out.flush();
    System.exit(code);
  }

  /** Runs the benchmark; returns 0 on success, 1 on failure, and 2 on misuse. */
  static int run(List<String> args, PrintStream out, PrintStream err, LongSupplier nanoTime) {
    int repeat = 3;
    List<String> methods = METHODS;
    Optional<Path> synthetic = Optional.empty();
    long size = -1;
    int files = 4;
    List<Path> dirs = new ArrayList<>();
    try {
      for (int i = 0; i < args.size(); i++) {
        String arg = args.get(i);
        switch (arg) {
          case "--repeat":
            repeat = positive(value(args, ++i, arg), arg);
            break;
          case "--methods":
            methods = methods(value(args, ++i, arg));
            break;
          case "--synthetic":
            synthetic = Optional.of(Paths.get(value(args, ++i, arg)));
            break;
          case "--size":
            size = bytes(value(args, ++i, arg));
            break;
          case "--files":
            files = positive(value(args, ++i, arg), arg);
            break;
          default:
            if (arg.startsWith("--")) {
              throw new IllegalArgumentException("unknown option " + arg);
            }
            dirs.add(Paths.get(arg));
        }
      }
      if (synthetic.isPresent() == (size < 0)) {
        throw new IllegalArgumentException("--synthetic and --size go together");
      }
      if (synthetic.isPresent()) {
        dirs.add(0, synthetic.get());
      }
      if (dirs.isEmpty()) {
        throw new IllegalArgumentException("no checkpoint directory");
      }
    } catch (IllegalArgumentException e) {
      err.println("benchFingerprint: " + e.getMessage());
      err.println(USAGE);
      return 2;
    }
    FingerprintBenchmark bench = new FingerprintBenchmark(out, nanoTime);
    try {
      if (synthetic.isPresent()) {
        bench.writeSynthetic(synthetic.get(), size, files);
      }
      bench.header();
      for (Path dir : dirs) {
        bench.measure(dir, methods, repeat);
      }
      return 0;
    } catch (FingerprintException | IOException | UncheckedIOException e) {
      err.println("benchFingerprint: " + e.getMessage());
      return 1;
    }
  }

  private static String value(List<String> args, int i, String option) {
    if (i >= args.size()) {
      throw new IllegalArgumentException(option + " needs a value");
    }
    return args.get(i);
  }

  private static int positive(String text, String option) {
    try {
      int n = Integer.parseInt(text);
      if (n > 0) {
        return n;
      }
    } catch (NumberFormatException e) {
      // reported below
    }
    throw new IllegalArgumentException(option + " must be a positive integer, was " + text);
  }

  private static List<String> methods(String text) {
    List<String> chosen = Arrays.asList(text.split(","));
    for (String m : chosen) {
      if (!METHODS.contains(m)) {
        throw new IllegalArgumentException("unknown method " + m + "; known: " + METHODS);
      }
    }
    return List.copyOf(chosen);
  }

  /** {@code 512}, {@code 64K}, {@code 16M}, or {@code 2G}, in binary units. */
  static long bytes(String text) {
    String t = text.trim().toUpperCase(Locale.ROOT);
    long unit = 1;
    if (t.endsWith("K") || t.endsWith("M") || t.endsWith("G")) {
      unit = 1L << (10 * ("KMG".indexOf(t.charAt(t.length() - 1)) + 1));
      t = t.substring(0, t.length() - 1);
    }
    try {
      long n = Long.parseLong(t);
      if (n > 0 && n <= Long.MAX_VALUE / unit) {
        return n * unit;
      }
    } catch (NumberFormatException e) {
      // reported below
    }
    throw new IllegalArgumentException("--size must be a positive size such as 16G, was " + text);
  }

  /**
   * Writes {@code files} weight files of pseudo-random bytes totalling {@code size} bytes under
   * {@code dir}, keeping a file that already has its size, so a second run reuses them.
   */
  void writeSynthetic(Path dir, long size, int files) throws IOException {
    Files.createDirectories(dir);
    SplittableRandom random = new SplittableRandom(20261208L);
    byte[] chunk = new byte[WRITE_CHUNK];
    for (int f = 0; f < files; f++) {
      long fileSize = size / files + (f < size % files ? 1 : 0);
      Path file = dir.resolve(String.format("model-%05d-of-%05d.safetensors", f + 1, files));
      if (Files.isRegularFile(file) && Files.size(file) == fileSize) {
        out.println("# reusing " + file);
        continue;
      }
      try (OutputStream stream = Files.newOutputStream(file)) {
        for (long written = 0; written < fileSize; written += chunk.length) {
          for (int i = 0; i < chunk.length; i += 8) {
            long r = random.nextLong();
            for (int b = 0; b < 8; b++) {
              chunk[i + b] = (byte) (r >>> (8 * b));
            }
          }
          stream.write(chunk, 0, (int) Math.min(chunk.length, fileSize - written));
        }
      }
      out.println("# wrote " + file + " (" + fileSize + " bytes)");
    }
  }

  private void header() {
    out.println(
        "# run 1 of a method may read from disk; later runs may come from the page cache");
    out.println("dir\tfiles\tbytes\tmethod\trun\tseconds\tbytes_read\tmib_per_s\tfingerprint");
  }

  /** One row per run of each method on {@code dir}. */
  void measure(Path dir, List<String> methods, int repeat) throws IOException {
    List<Long> sizes = weightFileSizes(dir);
    long total = sizes.stream().mapToLong(Long::longValue).sum();
    for (String method : methods) {
      Fingerprinter fingerprinter = fingerprinter(method);
      for (int run = 1; run <= repeat; run++) {
        long start = nanoTime.getAsLong();
        String fingerprint = fingerprinter.fingerprint(dir);
        double seconds = (nanoTime.getAsLong() - start) / 1e9;
        long read = bytesRead(method, run, sizes);
        String rate =
            seconds > 0 ? String.format(Locale.ROOT, "%.1f", read / seconds / (1 << 20)) : "-";
        out.println(
            String.join(
                "\t",
                dir.toString(),
                Integer.toString(sizes.size()),
                Long.toString(total),
                method,
                Integer.toString(run),
                String.format(Locale.ROOT, "%.4f", seconds),
                Long.toString(read),
                rate,
                fingerprint));
      }
    }
  }

  private static Fingerprinter fingerprinter(String method) {
    switch (method) {
      case "sampled":
        return new SampledBlockFingerprinter();
      case "full":
        return new FullFileFingerprinter();
      case "sampled+cache":
        return new CachingFingerprinter(
            new SampledBlockFingerprinter(), FingerprintMethod.SAMPLED, new MemoryCache());
      default:
        throw new IllegalArgumentException(method);
    }
  }

  /** The content bytes a run reads; a cached run after the first reads none. */
  static long bytesRead(String method, int run, List<Long> sizes) {
    long sample =
        (long) SampledBlockFingerprinter.BLOCK_BYTES * SampledBlockFingerprinter.BLOCK_COUNT;
    long read = 0;
    for (long size : sizes) {
      switch (method) {
        case "full":
          read += size;
          break;
        case "sampled+cache":
          read += run == 1 ? Math.min(size, sample) : 0;
          break;
        default:
          read += Math.min(size, sample);
      }
    }
    return read;
  }

  /** Sizes of the weight files under {@code dir}, by the rule of SPEC.md F1. */
  static List<Long> weightFileSizes(Path dir) throws IOException {
    try (Stream<Path> walk = Files.walk(dir, FileVisitOption.FOLLOW_LINKS)) {
      List<Path> files =
          walk.filter(
                  p -> {
                    String name = p.getFileName().toString();
                    return name.endsWith(".safetensors") || name.endsWith(".bin");
                  })
              .filter(Files::isRegularFile)
              .sorted()
              .collect(Collectors.toList());
      List<Long> sizes = new ArrayList<>();
      for (Path file : files) {
        sizes.add(Files.size(file));
      }
      return sizes;
    }
  }

  /** The fingerprint cache of one benchmark run, in memory. */
  private static final class MemoryCache implements FingerprintCache {
    private final Map<String, Entry> entries = new HashMap<>();

    @Override
    public Optional<Entry> get(String key) {
      return Optional.ofNullable(entries.get(key));
    }

    @Override
    public void put(String key, Entry entry) {
      entries.put(key, entry);
    }
  }
}
