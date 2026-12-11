package dev.draftwatch.bench;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import dev.draftwatch.fingerprint.FullFileFingerprinter;
import dev.draftwatch.fingerprint.SampledBlockFingerprinter;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.LongSupplier;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/** The benchmark's rows, with a clock that advances one second per reading. */
public class FingerprintBenchmarkTest {
  @Rule public TemporaryFolder tmp = new TemporaryFolder();

  private static final long SAMPLE =
      (long) SampledBlockFingerprinter.BLOCK_BYTES * SampledBlockFingerprinter.BLOCK_COUNT;

  private final ByteArrayOutputStream outBytes = new ByteArrayOutputStream();
  private final ByteArrayOutputStream errBytes = new ByteArrayOutputStream();

  private int run(String... args) {
    long[] now = {0};
    LongSupplier clock = () -> now[0] += 1_000_000_000L;
    return FingerprintBenchmark.run(
        Arrays.asList(args),
        new PrintStream(outBytes, true, StandardCharsets.UTF_8),
        new PrintStream(errBytes, true, StandardCharsets.UTF_8),
        clock);
  }

  private List<String[]> rows() {
    List<String[]> rows = new ArrayList<>();
    for (String line : outBytes.toString(StandardCharsets.UTF_8).split("\\R")) {
      if (!line.isEmpty() && !line.startsWith("#") && !line.startsWith("dir\t")) {
        rows.add(line.split("\t"));
      }
    }
    return rows;
  }

  @Test
  public void aSyntheticCheckpointIsWrittenThenMeasuredWithEveryMethod() throws IOException {
    Path dir = tmp.getRoot().toPath().resolve("ckpt");
    long size = 3 * SAMPLE + 5; // larger than one file's sample, so sampling reads less
    int code =
        run(
            "--synthetic", dir.toString(), "--size", Long.toString(size), "--files", "2",
            "--repeat", "2");
    assertEquals(errBytes.toString(), 0, code);
    List<Path> files;
    try (Stream<Path> listing = Files.list(dir)) {
      files = listing.sorted().collect(Collectors.toList());
    }
    assertEquals(2, files.size());
    assertEquals("model-00001-of-00002.safetensors", files.get(0).getFileName().toString());
    assertEquals(size, Files.size(files.get(0)) + Files.size(files.get(1)));

    List<String[]> rows = rows();
    assertEquals("3 methods x 2 runs", 6, rows.size());
    String sampled = new SampledBlockFingerprinter().fingerprint(dir);
    String full = new FullFileFingerprinter().fingerprint(dir);
    for (String[] row : rows) {
      assertEquals(dir.toString(), row[0]);
      assertEquals("2", row[1]);
      assertEquals(Long.toString(size), row[2]);
      assertEquals("1.0000", row[5]); // one tick of the test clock
      String method = row[3];
      long read = Long.parseLong(row[6]);
      if (method.equals("full")) {
        assertEquals(size, read);
        assertEquals(full, row[8]);
      } else {
        boolean cachedRun = method.equals("sampled+cache") && row[4].equals("2");
        assertEquals(method + " run " + row[4], cachedRun ? 0 : 2 * SAMPLE, read);
        assertEquals(sampled, row[8]);
      }
    }
  }

  @Test
  public void aSecondSyntheticRunReusesFilesOfTheRightSize() throws IOException {
    Path dir = tmp.getRoot().toPath().resolve("ckpt");
    run("--synthetic", dir.toString(), "--size", "64K", "--methods", "sampled", "--repeat", "1");
    outBytes.reset();
    run("--synthetic", dir.toString(), "--size", "64K", "--methods", "sampled", "--repeat", "1");
    String out = outBytes.toString(StandardCharsets.UTF_8);
    assertEquals(4, out.lines().filter(l -> l.startsWith("# reusing ")).count());
    assertEquals(1, rows().size());
  }

  @Test
  public void sizesTakeBinaryUnits() {
    assertEquals(512, FingerprintBenchmark.bytes("512"));
    assertEquals(64L << 10, FingerprintBenchmark.bytes("64K"));
    assertEquals(16L << 20, FingerprintBenchmark.bytes("16m"));
    assertEquals(2L << 30, FingerprintBenchmark.bytes("2G"));
  }

  @Test
  public void misuseExitsTwoWithTheUsage() {
    String[][] bad = {
      {},
      {"--repeat", "0", "dir"},
      {"--methods", "sampled,crc32", "dir"},
      {"--synthetic", "dir"},
      {"--size", "1G", "dir"},
      {"--size", "-4K", "--synthetic", "dir"},
      {"--frobnicate", "dir"},
      {"--repeat"}
    };
    for (String[] args : bad) {
      errBytes.reset();
      assertEquals(String.join(" ", args), 2, run(args));
      assertTrue(errBytes.toString(), errBytes.toString().contains("usage: benchFingerprint"));
    }
  }

  @Test
  public void aDirectoryWithoutWeightFilesFails() throws IOException {
    Path empty = tmp.newFolder("empty").toPath();
    assertEquals(1, run("--methods", "sampled", empty.toString()));
    assertTrue(errBytes.toString(), errBytes.toString().contains("no weight files"));
  }
}
