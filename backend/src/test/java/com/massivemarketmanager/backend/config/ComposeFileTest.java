package com.massivemarketmanager.backend.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.Reader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;
import org.yaml.snakeyaml.error.MarkedYAMLException;

/**
 * Safeguards that exist only in compose.yaml and the settings files: closed sign-up in production, no
 * port reachable from outside the host, no default for a credential (#96).
 *
 * <p>Failures name the place, never the value: it could be a real secret, and CI logs are public.
 */
class ComposeFileTest {

  /** By name, so that a secret added later is covered as well. */
  private static final Pattern SECRET_NAME = Pattern.compile(
      "PASS|SECRET|TOKEN|KEY|CREDENTIAL|AUTH|SEED|MNEMONIC|PRIVATE|PEPPER|SALT", Pattern.CASE_INSENSITIVE);

  /** password=... or scheme://user:password@ inside a longer text, once the required variables are cut out. */
  private static final Pattern LITERAL_CREDENTIAL = Pattern.compile(
      "(password|passwd|pwd|secret|token)=[^&\\s]|://[^/\\s@]*:[^/\\s@]+@", Pattern.CASE_INSENSITIVE);

  /** The start of $NAME or ${NAME, with the operator after the name; "$$" is an escaped dollar sign. */
  private static final Pattern REFERENCE =
      Pattern.compile("\\$\\$|\\$\\{(\\w+)(:?[-?+])?|\\$([A-Za-z_]\\w*)");

  /** ${NAME:?message}: Compose stops while NAME is unset or empty. */
  private static final Pattern REQUIRED = Pattern.compile("\\$\\{\\w+:\\?[^${}]*}");

  /** Settings that outrank the environment variables of the service or load further files. */
  private static final Pattern OVERRIDES_SETTINGS =
      Pattern.compile("SPRINGCONFIG.*|SPRINGAPPLICATIONJSON|JAVATOOLOPTIONS|(JDK)?JAVAOPTIONS");

  /** The only places that may mention public sign-up. */
  private static final Set<Entry> SIGN_UP = Set.of(
      new Entry("services.app.environment", "APP_AUTH_PUBLIC_SIGN_UP", "closed"),
      new Entry("services.app-dev.environment", "APP_AUTH_PUBLIC_SIGN_UP", "${DEV_PUBLIC_SIGN_UP:-closed}"));

  /** Names that only look like secrets, or are empty on purpose. Each is limited to one place and value. */
  private static final Set<Entry> NOT_SECRET = Set.of(
      // Mailpit accepts any login; empty, so that the real credentials in .env never reach the dev backend.
      new Entry("services.app-dev.environment", "SPRING_MAIL_PASSWORD", ""),
      new Entry("services.app-dev.environment", "SPRING_MAIL_PROPERTIES_MAIL_SMTP_AUTH", "false"),
      new Entry("services.mailpit.environment", "MP_SMTP_AUTH_ACCEPT_ANY", "true"),
      new Entry("services.mailpit.environment", "MP_SMTP_AUTH_ALLOW_INSECURE", "true"),
      // The hash algorithm of PostgreSQL, not a password.
      new Entry("services.postgres.command[]", "password_encryption", "scram-sha-256"));

  /** Settings about passwords and authentication, not secrets. */
  private static final Set<String> NOT_SECRET_PROPERTIES = Set.of(
      "app.auth.password-hashing.max-parallel", "app.auth.password-hashing.max-waiting",
      "app.auth.password-hashing.max-wait", "app.auth.pwned-passwords-url", "app.auth.public-sign-up",
      "app.auth.sign-up-min-duration");

  /** Switches authentication on. With its value, because it has a default. */
  private static final String SMTP_AUTH =
      "spring.mail.properties.mail.smtp.auth=${SPRING_MAIL_PROPERTIES_MAIL_SMTP_AUTH:true}";

  /** One value of the file: the path of its map or list ("[]" at the end), its name and the text. */
  private record Entry(String path, String name, String value) {
    String text() {
      return name + "=" + value;
    }

    /** For a list item without its name: that is the text before the first "=", whatever it is. */
    @Override
    public String toString() {
      return path.endsWith("[]") ? path : path + "." + name;
    }
  }

  private record Reference(Entry entry, String variable, String operator) {
    @Override
    public String toString() {
      return entry.toString();
    }
  }

  private final Map<String, Object> compose = load();

  private static Map<String, Object> load() {
    var options = new LoaderOptions();
    options.setAllowDuplicateKeys(false); // otherwise the last one wins and hides the others
    try (Reader file = Files.newBufferedReader(Path.of("compose.yaml"))) {
      return new Yaml(new SafeConstructor(options)).load(file);
    } catch (MarkedYAMLException e) {
      // The cause is dropped on purpose: its message quotes the file.
      throw new IllegalStateException("compose.yaml is not valid, line " + (e.getProblemMark().getLine() + 1));
    } catch (IOException e) {
      throw new IllegalStateException("compose.yaml cannot be read", e);
    }
  }

  @SuppressWarnings("unchecked")
  private Map<String, Map<String, Object>> services() {
    var services = (Map<String, Map<String, Object>>) compose.get("services");
    assertThat(services).as("services").isNotEmpty();
    return services;
  }

  /** The names of a service's settings. Never assert on the service itself: a failure would print its values. */
  private Set<String> settingsOf(String service) {
    assertThat(services().keySet()).contains(service);
    return services().get(service).keySet();
  }

  private List<Entry> entries() {
    var entries = new ArrayList<Entry>();
    collect("", compose, entries);
    assertThat(entries).as("entries").isNotEmpty();
    return entries;
  }

  private static void collect(String path, Object node, List<Entry> entries) {
    if (node instanceof Map<?, ?> map) {
      map.forEach((key, value) -> {
        if (value instanceof Map || value instanceof List) {
          collect(path.isEmpty() ? key.toString() : path + "." + key, value, entries);
        } else {
          entries.add(new Entry(path, key.toString(), value == null ? null : value.toString()));
        }
      });
    } else if (node instanceof List<?> list) {
      // In environment and args a list item is NAME=value, or NAME alone: a value from the shell.
      boolean variables = path.endsWith(".environment") || path.endsWith(".args");
      list.forEach(item -> {
        if (item instanceof Map || item instanceof List) {
          collect(path, item, entries);
        } else {
          String[] parts = String.valueOf(item).split("=", 2);
          if (parts.length == 2) {
            entries.add(new Entry(path + "[]", parts[0], parts[1]));
          } else {
            entries.add(variables ? new Entry(path + "[]", parts[0], null) : new Entry(path + "[]", "", parts[0]));
          }
        }
      });
    }
  }

  /** Every use of a variable, also inside a longer text or inside the default of another variable. */
  private List<Reference> references() {
    var references = new ArrayList<Reference>();
    for (Entry entry : entries()) {
      // With the name: a list item such as ${NAME:-a=b} is split inside the reference.
      var matcher = REFERENCE.matcher(entry.text());
      while (matcher.find()) {
        String variable = matcher.group(1) != null ? matcher.group(1) : matcher.group(3);
        if (variable != null) {
          references.add(new Reference(entry, variable, matcher.group(2)));
        }
      }
    }
    assertThat(references).as("variables").isNotEmpty();
    return references;
  }

  /** Spring reads APP_AUTH_PUBLICSIGNUP, app.auth.public-sign-up and others as the same setting. */
  private static String withoutSpelling(String text) {
    return text.replaceAll("[^A-Za-z0-9]", "").toUpperCase(Locale.ROOT);
  }

  @Test
  void publicSignUpIsClosedInProductionWhateverTheEnvFileSays() {
    assertThat(settingsOf("app")).contains("profiles");
    assertThat(services().get("app").get("profiles")).isEqualTo(List.of("prod"));

    // Any other mention, in whatever spelling, could win over "closed".
    assertThat(entries()).filteredOn(e -> withoutSpelling(e.text()).contains("APPAUTHPUBLICSIGNUP"))
        .containsExactlyInAnyOrderElementsOf(SIGN_UP);
  }

  /** Arguments, JVM options and JSON outrank environment variables: they could open sign-up. */
  @Test
  void nothingInProductionOverridesTheEnvironment() {
    assertThat(settingsOf("app")).doesNotContain("command", "entrypoint");

    assertThat(entries()).filteredOn(e -> e.path().startsWith("services.app.environment"))
        .isNotEmpty()
        .filteredOn(e -> OVERRIDES_SETTINGS.matcher(withoutSpelling(e.name())).matches()).isEmpty();
  }

  /** With the number of uses: a service that replaces its own by a literal value is noticed. */
  @ParameterizedTest
  @CsvSource({"POSTGRES_USER, 1", "POSTGRES_PASSWORD, 1", "POSTGRES_DB, 5", "DB_OWNER_USER, 2", "DB_OWNER_PASSWORD, 2",
      "DB_APP_USER, 5", "DB_APP_PASSWORD, 4", "JWT_SECRET, 2", "SPRING_MAIL_USERNAME, 1", "SPRING_MAIL_PASSWORD, 1"})
  void composeRefusesToStartWithoutTheVariable(String variable, int uses) {
    assertThat(references()).filteredOn(r -> r.variable().equals(variable))
        .hasSize(uses)
        .filteredOn(r -> !":?".equals(r.operator())).as("not required").isEmpty();
  }

  @Test
  void portsArePublishedOnlyOnTheLoopbackAddress() {
    int published = 0;
    var open = new ArrayList<String>();
    for (var service : services().entrySet()) {
      // "host" would put every port of the container on the host, without any entry in ports.
      if (service.getValue().containsKey("network_mode")) {
        open.add(service.getKey() + ".network_mode");
      }
      if (service.getValue().get("ports") instanceof List<?> ports) {
        for (Object port : ports) {
          published++;
          if (!isLoopbackOnly(port)) {
            open.add(service.getKey() + ".ports");
          }
        }
      }
    }

    assertThat(published).as("published ports").isPositive();
    assertThat(open).as("reachable from outside the host").isEmpty();
  }

  /** Without an address Docker listens on all of them, and past the firewall of the host. */
  private static boolean isLoopbackOnly(Object port) {
    return port instanceof Map<?, ?> longForm ? "127.0.0.1".equals(longForm.get("host_ip"))
        : port.toString().startsWith("127.0.0.1:");
  }

  @Test
  void theDatabasePublishesNoPort() {
    assertThat(settingsOf("postgres")).doesNotContain("ports");
  }

  @Test
  void noSecretInComposeHasADefaultOrALiteralValue() {
    var secrets = entries().stream().filter(e -> SECRET_NAME.matcher(e.name()).find()
        && !NOT_SECRET.contains(e) && !SIGN_UP.contains(e)).toList();
    assertThat(secrets).as("secrets").isNotEmpty();
    assertThat(secrets).filteredOn(e -> e.value() == null || !REQUIRED.matcher(e.value()).matches())
        .as("not exactly ${NAME:?message}").isEmpty();

    // A secret can also be part of a longer text, e.g. of a URL, under a name that does not show it.
    assertThat(references()).filteredOn(r -> SECRET_NAME.matcher(r.variable()).find())
        .isNotEmpty()
        .filteredOn(r -> !":?".equals(r.operator())).as("secret that is not required").isEmpty();
    assertThat(entries())
        .filteredOn(e -> LITERAL_CREDENTIAL.matcher(REQUIRED.matcher(e.text()).replaceAll("")).find())
        .as("credential inside a value").isEmpty();
  }

  /** What another file adds would be invisible to the checks above. */
  @Test
  void noServiceTakesSettingsFromAnotherFile() {
    assertThat(compose.keySet()).doesNotContain("include");
    for (String service : services().keySet()) {
      assertThat(settingsOf(service)).as(service).doesNotContain("env_file", "extends");
    }
  }

  @Test
  void noSecretInTheSettingsFilesHasADefaultOrALiteralValue() throws IOException {
    List<Path> resources;
    try (Stream<Path> all = Files.walk(Path.of("src/main/resources"))) {
      resources = all.toList();
    }
    // Spring would read these as well, but this test does not.
    assertThat(resources).filteredOn(f -> f.getFileName().toString().matches("(application|invitations).*\\.ya?ml"))
        .isEmpty();
    var files = resources.stream().filter(f -> f.toString().endsWith(".properties")).toList();
    assertThat(files).extracting(f -> f.getFileName().toString())
        .contains("application.properties", "invitations.properties");

    var secrets = new ArrayList<String>();
    var wrong = new ArrayList<String>();
    for (Path file : files) {
      var settings = new Properties();
      try (Reader reader = Files.newBufferedReader(file)) {
        settings.load(reader);
      }
      assertThat(settings.keySet()).as(file.toString()).isNotEmpty();
      settings.forEach((key, value) -> {
        String name = key.toString();
        if (SMTP_AUTH.equals(name + "=" + value)) {
          return;
        }
        // The user name of the mail account is part of a credential, too.
        boolean secret = SECRET_NAME.matcher(name).find() && !NOT_SECRET_PROPERTIES.contains(name)
            || name.equals("spring.mail.username");
        if (secret) {
          secrets.add(name);
        }
        if (secret && !value.toString().matches("\\$\\{\\w+}") || hasSecretWithDefault(value.toString())) {
          wrong.add(file + ": " + name);
        }
      });
    }

    assertThat(secrets).contains("security.jwt.secret", "spring.mail.username", "spring.mail.password");
    assertThat(wrong).as("not exactly ${NAME}").isEmpty();
  }

  /** ${NAME:default} with the name of a secret, under whatever property. */
  private static boolean hasSecretWithDefault(String value) {
    return Pattern.compile("\\$\\{([^:${}]+):").matcher(value).results()
        .anyMatch(m -> SECRET_NAME.matcher(m.group(1)).find());
  }
}
