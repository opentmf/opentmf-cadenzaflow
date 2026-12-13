package org.opentmf.cadenzaflow;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Holds the JVM language pin in both images' start commands. The engine library lower-cases
 * table names and variable type names in the JVM's default locale, so under a Turkish default
 * an existing schema reads as missing and a variable typed {@code Integer} is named
 * {@code ınteger}. Each image fixes the language in its {@code ENTRYPOINT}, ahead of the
 * variables; this test fails when a recipe drops it.
 *
 * @author Cezmi Aslan
 */
class ImageLanguagePinTests {

  /** The pin, as the start command carries it right after {@code exec java}. */
  static final String PIN = "exec java -Duser.language=en -Duser.country=US ";

  @ParameterizedTest
  @ValueSource(strings = {"Dockerfile", "Dockerfile_release"})
  void bothImagesStartTheJvmWithTheEnglishLanguagePinned(String recipe) throws IOException {
    assertThat(startCommandPinsTheLanguage(Path.of(recipe)))
        .as("%s starts the JVM with %s", recipe, PIN.trim())
        .isTrue();
  }

  @Test
  void aStartCommandWithoutThePinIsRefused() throws IOException {
    Path unpinned = Path.of("src/test/resources/recipes/recipe-without-language-pin.txt");

    assertThat(startCommandPinsTheLanguage(unpinned)).isFalse();
  }

  /**
   * True when the recipe has exactly one {@code ENTRYPOINT} and it contains the pin, which
   * places the language right after {@code exec java}, ahead of the variables.
   */
  static boolean startCommandPinsTheLanguage(Path recipe) throws IOException {
    List<String> entrypoints = Files.readAllLines(recipe, StandardCharsets.UTF_8).stream()
        .filter(line -> line.startsWith("ENTRYPOINT"))
        .toList();
    return entrypoints.size() == 1 && entrypoints.get(0).contains(PIN);
  }
}
