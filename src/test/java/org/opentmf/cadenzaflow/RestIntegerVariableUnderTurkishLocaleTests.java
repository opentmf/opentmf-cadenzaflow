package org.opentmf.cadenzaflow;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;

import java.io.File;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.StringJoiner;
import java.util.concurrent.TimeUnit;
import java.util.jar.Attributes;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;
import org.assertj.core.api.SoftAssertions;
import org.cadenzaflow.bpm.engine.rest.dto.VariableValueDto;
import org.cadenzaflow.bpm.engine.variable.type.ValueType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The Integer type's name and its REST mapping do not depend on the JVM's language. A JVM that
 * starts under a Turkish default lower-cases a capital I to a dotless i and upper-cases an i to a
 * dotted capital I; an engine that changes case in the default locale then names the type
 * "ınteger", and its REST layer maps "Integer" to "ınteger" and "integer" to "İnteger", so its
 * rows and messages are not read by a JVM in another language.
 *
 * <p>The names are fixed when the classes load, so the cell starts a separate JVM with a Turkish
 * default and reads what it prints. A second surefire fork with Turkish settings would do the same
 * but needs a build-file change; the child JVM leaves the build file as it is. The child prints
 * plain ASCII (anything else escaped as {@code \}uXXXX), so no console or charset setting matters.
 * It takes its class path from a manifest-only jar, whose entries are file URLs: no letter in a
 * path and no command-line or environment length limit can break the start.
 */
class RestIntegerVariableUnderTurkishLocaleTests {

  private static final long CHILD_TIMEOUT_SECONDS = 60;

  @Test
  void aJvmStartedInTurkish_namesTheIntegerTypeAndItsRestMappingAsAnyOtherJvm(@TempDir Path dir)
      throws Exception {
    String sourceProperty =
        System.getProperty("surefire.test.class.path") != null
            ? "surefire.test.class.path"
            : "java.class.path";
    String classPath = System.getProperty(sourceProperty);
    Path classPathJar = manifestOnlyJar(dir.resolve("child-class-path.jar"), classPath);
    Path out = dir.resolve("child.out");

    Path java = Path.of(System.getProperty("java.home"), "bin", "java");
    List<String> command =
        List.of(
            java.toString(),
            "-Duser.language=tr",
            "-Duser.country=TR",
            "-cp",
            classPathJar.toString(),
            TurkishChild.class.getName());
    String shown =
        String.join(" ", command)
            + " (the jar's manifest lists the class path from "
            + sourceProperty
            + ")";

    Process child;
    try {
      child =
          new ProcessBuilder(command)
              .redirectErrorStream(true)
              .redirectOutput(out.toFile())
              .start();
    } catch (IOException e) {
      fail("the child JVM could not start: " + shown + ": " + e.getMessage());
      return;
    }
    if (!child.waitFor(CHILD_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
      child.destroyForcibly().waitFor(10, TimeUnit.SECONDS);
      fail("the child JVM did not finish in " + CHILD_TIMEOUT_SECONDS + " s: " + shown
          + "\n--- child output so far ---\n" + read(out));
    }
    int exit = child.exitValue();
    String output = read(out);
    Map<String, String> printed = parse(output);
    String context =
        "\n" + shown + "\nexit code " + exit + "\n--- child output ---\n" + output;

    // The guard: the child really changes case in Turkish; otherwise the engine is not judged.
    assertThat(exit).as("the child JVM's exit code" + context).isZero();
    assertThat(printed)
        .as("the child's case changes: \"INTEGER\".toLowerCase() gives a dotless i and"
            + " \"integer\".toUpperCase() a dotted capital I under a Turkish default"
            + context)
        .containsEntry("lowerI", "\\u0131nteger")
        .containsEntry("upperI", "\\u0130NTEGER");

    SoftAssertions softly = new SoftAssertions();
    softly.assertThat(printed.get("engineIntegerName"))
        .as("the engine's Integer type name" + context)
        .isEqualTo("integer");
    softly.assertThat(printed.get("restTypeIn"))
        .as("the REST mapping of the API type \"Integer\"" + context)
        .isEqualTo("integer");
    softly.assertThat(printed.get("restTypeOut"))
        .as("the REST mapping of the engine type \"integer\"" + context)
        .isEqualTo("Integer");
    softly.assertAll();
  }

  /** A jar with no classes whose manifest's Class-Path names every entry as a file URL. */
  private static Path manifestOnlyJar(Path jar, String classPath) throws IOException {
    StringJoiner urls = new StringJoiner(" ");
    for (String entry : classPath.split(File.pathSeparator)) {
      if (entry.isBlank()) {
        continue;
      }
      Path path = Path.of(entry).toAbsolutePath();
      String url = path.toUri().toString();
      if (Files.isDirectory(path) && !url.endsWith("/")) {
        url += "/";
      }
      urls.add(url);
    }
    Manifest manifest = new Manifest();
    Attributes attributes = manifest.getMainAttributes();
    attributes.put(Attributes.Name.MANIFEST_VERSION, "1.0");
    attributes.put(Attributes.Name.CLASS_PATH, urls.toString());
    try (JarOutputStream jarOut = new JarOutputStream(Files.newOutputStream(jar), manifest)) {
      jarOut.finish();
    }
    return jar;
  }

  private static String read(Path file) throws IOException {
    return Files.exists(file) ? escape(Files.readString(file, StandardCharsets.ISO_8859_1)) : "";
  }

  private static Map<String, String> parse(String output) {
    Map<String, String> values = new LinkedHashMap<>();
    for (String line : output.split("\\R")) {
      int eq = line.indexOf('=');
      if (eq > 0) {
        values.put(line.substring(0, eq), line.substring(eq + 1));
      }
    }
    return values;
  }

  /** Plain ASCII stays; every other char becomes {@code \}uXXXX. */
  static String escape(String text) {
    StringBuilder escaped = new StringBuilder(text.length());
    for (char c : text.toCharArray()) {
      if ((c >= 0x20 && c <= 0x7E) || c == '\n' || c == '\r' || c == '\t') {
        escaped.append(c);
      } else {
        escaped.append(String.format("\\u%04x", (int) c));
      }
    }
    return escaped.toString();
  }

  /** Runs in the child JVM, started with a Turkish default; prints escaped key=value lines. */
  static final class TurkishChild {

    private TurkishChild() {}

    /** A Java 25 launcher entry point without arguments; the child takes none. */
    static void main() {
      PrintStream out = new PrintStream(System.out, true, StandardCharsets.US_ASCII);
      print(out, "defaultLocale", Locale.getDefault().toLanguageTag());
      print(out, "formatLocale", Locale.getDefault(Locale.Category.FORMAT).toLanguageTag());
      print(out, "lowerI", "INTEGER".toLowerCase());
      print(out, "upperI", "integer".toUpperCase());
      print(out, "engineIntegerName", ValueType.INTEGER.getName());
      print(out, "restTypeIn", VariableValueDto.fromRestApiTypeName("Integer"));
      print(out, "restTypeOut", VariableValueDto.toRestApiTypeName("integer"));
    }

    private static void print(PrintStream out, String key, String value) {
      out.println(key + "=" + escape(value));
    }
  }
}
