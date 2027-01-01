package com.massivemarketmanager.backend.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.atIndex;
import static org.assertj.core.api.InstanceOfAssertFactories.INTEGER;

import java.io.IOException;
import java.io.Reader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Properties;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.security.web.util.matcher.IpAddressMatcher;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;
import org.yaml.snakeyaml.error.MarkedYAMLException;

/**
 * Safeguards that exist only in compose.yaml, the Dockerfile and the settings files: closed sign-up in
 * production, no port reachable from outside the host, no default for a credential (#96), containers
 * with only the rights they need (#260), in only the networks they need (#265).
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

  /** What both backends may set about mail: where it goes and with which account. */
  private static final Pattern MAIL_ACCOUNT =
      Pattern.compile("services\\.app(-dev)?\\.environment\\.SPRING_MAIL_(HOST|PORT|USERNAME|PASSWORD)");

  /** Mailpit has no TLS and needs no account. */
  private static final Set<Entry> MAIL_WITHOUT_TLS = Set.of(
      new Entry("services.app-dev.environment", "SPRING_MAIL_PROPERTIES_MAIL_SMTP_AUTH", "false"),
      new Entry("services.app-dev.environment", "SPRING_MAIL_PROPERTIES_MAIL_SMTP_STARTTLS_ENABLE", "false"),
      new Entry("services.app-dev.environment", "SPRING_MAIL_PROPERTIES_MAIL_SMTP_STARTTLS_REQUIRED", "false"));

  private static final Entry AUTHENTICATION_TIMEOUT =
      new Entry("services.postgres.command[]", "authentication_timeout", "10s");

  /** Names that only look like secrets, or are empty on purpose. Each is limited to one place and value. */
  private static final Set<Entry> NOT_SECRET = Set.of(
      // Mailpit accepts any login; empty, so that the real credentials in .env never reach the dev backend.
      new Entry("services.app-dev.environment", "SPRING_MAIL_PASSWORD", ""),
      new Entry("services.app-dev.environment", "SPRING_MAIL_PROPERTIES_MAIL_SMTP_AUTH", "false"),
      new Entry("services.mailpit.environment", "MP_SMTP_AUTH_ACCEPT_ANY", "true"),
      new Entry("services.mailpit.environment", "MP_SMTP_AUTH_ALLOW_INSECURE", "true"),
      // The hash algorithm of PostgreSQL, not a password.
      new Entry("services.postgres.command[]", "password_encryption", "scram-sha-256"),
      AUTHENTICATION_TIMEOUT);

  /** Settings about passwords and authentication, not secrets. */
  private static final Set<String> NOT_SECRET_PROPERTIES = Set.of(
      "app.auth.password-hashing.max-parallel", "app.auth.password-hashing.max-waiting",
      "app.auth.password-hashing.max-wait", "app.auth.pwned-passwords-url", "app.auth.public-sign-up",
      "app.auth.sign-up-min-duration");

  /** Switches authentication on. With its value, because it has a default. */
  private static final String SMTP_AUTH =
      "spring.mail.properties.mail.smtp.auth=${SPRING_MAIL_PROPERTIES_MAIL_SMTP_AUTH:true}";

  /** Everything a service may set. Other settings can give a container more rights, e.g. privileged or devices. */
  private static final Set<String> KNOWN_SETTINGS = Set.of(
      "build", "cap_drop", "command", "container_name", "depends_on", "entrypoint", "environment", "healthcheck",
      "image", "init", "logging", "mem_limit", "memswap_limit", "networks", "pids_limit", "ports", "profiles",
      "pull_policy", "read_only", "restart", "security_opt", "tmpfs", "ulimits", "user", "volumes");

  /** Where the image itself would start as root. */
  private static final Map<String, String> USERS = Map.of("postgres", "postgres", "mailpit", "65534:65534");

  /** Our own images: the Dockerfile sets the user (STAGE_USERS). Any other service has to name one. */
  private static final Set<String> USER_FROM_IMAGE = Set.of("migrate", "migrate-dev", "app-dev", "app", "invitations");

  /** Every stage of the Dockerfile that runs, with its user. */
  private static final Map<String, String> STAGE_USERS = Map.of("migrate", "65534:65534", "runtime", "app");

  /** Connects the services with these stages: another one, or another image, could run as root. */
  private static final Map<String, Object> BUILDS = Map.of(
      "migrate-dev", Map.of("context", ".", "target", "migrate"),
      "app-dev", Map.of("context", ".", "target", "runtime"));

  /** Production builds nothing. The name is fixed and .env gives only the digest: no tag and no other repository. */
  private static final Map<String, String> PUBLISHED_IMAGES = Map.of(
      "migrate", "ghcr.io/massivemarketmanager/massivemarketmanager-migrate"
          + "@${MIGRATE_IMAGE_DIGEST:-MIGRATE_IMAGE_DIGEST-is-missing-in-.env}",
      "app", "ghcr.io/massivemarketmanager/massivemarketmanager-backend"
          + "@${APP_IMAGE_DIGEST:-APP_IMAGE_DIGEST-is-missing-in-.env}");

  /** The image of the running application, passed by ops/invitations.sh; the default does not exist. */
  private static final String INVITATIONS_IMAGE = "${INVITATIONS_IMAGE:-localhost/use-ops-invitations-sh}";

  private static final Pattern PINNED_IMAGE = Pattern.compile("[\\w./:-]+@sha256:[0-9a-f]{64}");

  /** Without a size a tmpfs may take half of the host's memory; 0 means the same as none. */
  private static final Pattern TMP = Pattern.compile("/tmp:size=([1-9]|[1-5]\\d|6[0-4])m,noexec,nosuid,nodev");

  private static final List<String> POSTGRES_TMPFS = List.of("/tmp:size=16m,noexec,nosuid,nodev",
      "/run/postgresql:size=1m,noexec,nosuid,nodev,uid=70,gid=70,mode=2775");

  /** The only directories and files of the host, or volumes, inside a container. */
  private static final Map<String, Object> VOLUMES = Map.of("postgres", List.of(
      "mmm_pgdata:/var/lib/postgresql/data",
      "./ops/db/init:/docker-entrypoint-initdb.d:ro",
      "./ops/db/pg_hba.conf:/etc/postgresql/pg_hba.conf:ro"));

  /** Dev only, and no secret in its environment: no limit for memory, no rule for core dumps. */
  private static final Set<String> WITHOUT_MEMORY_LIMIT = Set.of("mailpit");

  private static final int MAX_MEMORY_MB = 1024;

  /** Per service: a common maximum would let the smaller ones grow unnoticed. */
  private static final Map<String, Integer> PIDS_LIMITS = Map.of(
      "postgres", 300, "migrate", 256, "migrate-dev", 256, "mailpit", 128, "app-dev", 256, "app", 256, "invitations", 256);

  /** migrate (it has the owner's password) and invitations need only the database: no route to the internet. */
  private static final Map<String, Set<String>> SERVICE_NETWORKS = Map.of(
      "postgres", Set.of("backend_mmm_net", "db_migrate"),
      "migrate", Set.of("db_migrate"), "migrate-dev", Set.of("db_migrate"), "invitations", Set.of("db_migrate"),
      "mailpit", Set.of("backend_mmm_net"), "app-dev", Set.of("backend_mmm_net"), "app", Set.of("backend_mmm_net"));

  /** Whose X-Forwarded-For counts, also under the names Spring itself reads (application.properties). */
  private static final Pattern TRUSTED_PROXY =
      Pattern.compile("APPTRUSTEDPROXY|SERVERTOMCATREMOTEIP|SERVERFORWARDHEADERSSTRATEGY");

  /** IPv4 only: /32 is a single address there, but a huge range with IPv6. */
  private static final String IPV4 =
      "(25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)(\\.(25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)){3}";

  /** One value of the file: the path of its map or list ("[]" at the end), its name and the text. */
  private record Entry(String path, String name, String value) {
    String text() {
      return name + "=" + value;
    }

    /** For a list item without its name: that is the text before the first "=", whatever it is. */
    @Override
    public String toString() {
      // { NAME=value } and { NAME:value } are keys as a whole: cut, with dots, so that they never look like NAME.
      boolean variable = path.endsWith(".environment") || path.endsWith(".args");
      return path.endsWith("[]") ? path
          : path + "." + name.replaceFirst(variable ? "(?s)\\W.*" : "(?s)[^\\w.-].*", "...");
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
    try {
      return new Yaml(new SafeConstructor(options)).load(plainText("compose.yaml"));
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

  /** Arguments, JVM options and JSON outrank environment variables: they could open sign-up or trust another proxy. */
  @ParameterizedTest
  @ValueSource(strings = {"app", "app-dev"})
  void nothingOverridesTheEnvironment(String service) {
    assertThat(settingsOf(service)).doesNotContain("command", "entrypoint");

    assertThat(entries()).filteredOn(e -> e.path().startsWith("services." + service + ".environment"))
        .isNotEmpty()
        .filteredOn(e -> OVERRIDES_SETTINGS.matcher(withoutSpelling(e.name())).matches()).isEmpty();
  }

  /** A variable from .env reaches a container only if it is listed here, so .env cannot switch TLS off for app. */
  @Test
  void onlyAppDevSendsMailWithoutTls() {
    // In any service and whatever spelling: any other mail setting could weaken TLS or the check of the certificate.
    assertThat(entries()).filteredOn(e -> withoutSpelling(e.text()).contains("SPRINGMAIL"))
        .filteredOn(e -> !MAIL_ACCOUNT.matcher(e.toString()).matches())
        .containsExactlyInAnyOrderElementsOf(MAIL_WITHOUT_TLS);
  }

  /**
   * With the number of uses: a service that replaces its own by a literal value is noticed. Those of x-migrate count
   * three times, there and in the two services.
   */
  @ParameterizedTest
  @CsvSource({"POSTGRES_USER, 1", "POSTGRES_PASSWORD, 1", "POSTGRES_DB, 7", "DB_OWNER_USER, 4", "DB_OWNER_PASSWORD, 4",
      "DB_APP_USER, 7", "DB_APP_PASSWORD, 4", "JWT_SECRET, 2", "SPRING_MAIL_USERNAME, 1", "SPRING_MAIL_PASSWORD, 1"})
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
    // "$${NAME}" alone is no literal value: the shell in the container reads it from the environment.
    assertThat(entries())
        .filteredOn(e -> LITERAL_CREDENTIAL.matcher(REQUIRED.matcher(e.text()).replaceAll("")
            .replaceAll("\"\\$\\$\\{\\w+}\"", "")).find())
        .as("credential inside a value").isEmpty();
  }

  /** What another file adds would be invisible to the checks above. */
  @Test
  void noServiceTakesSettingsFromAnotherFile() throws IOException {
    assertThat(compose.keySet()).doesNotContain("include");
    for (String service : services().keySet()) {
      assertThat(settingsOf(service)).as(service).doesNotContain("env_file", "extends");
    }

    // Compose loads some of these names without being asked, e.g. compose.override.yaml.
    try (Stream<Path> files = Files.list(Path.of(""))) {
      assertThat(files.map(f -> f.getFileName().toString()).filter(f -> f.matches("(?i)(docker-)?compose.*\\.ya?ml")))
          .as("Compose files in backend").containsExactly("compose.yaml");
    }
  }

  @Test
  void everyServiceRunsOnlyWithTheRightsItNeeds() {
    var wrong = new ArrayList<String>();
    services().forEach((name, service) -> {
      check(wrong, name + ".cap_drop", List.of("ALL").equals(service.get("cap_drop")));
      check(wrong, name + ".security_opt", List.of("no-new-privileges:true").equals(service.get("security_opt")));
      check(wrong, name + ".read_only", Boolean.TRUE.equals(service.get("read_only")));
      check(wrong, name + ".user", USER_FROM_IMAGE.contains(name) ? !service.containsKey("user")
          : USERS.containsKey(name) && USERS.get(name).equals(service.get("user")));
      check(wrong, name + ".tmpfs", name.equals("postgres") ? POSTGRES_TMPFS.equals(service.get("tmpfs"))
          : service.get("tmpfs") instanceof List<?> list && list.size() == 1
              && TMP.matcher(String.valueOf(list.getFirst())).matches());
      check(wrong, name + ".volumes", Objects.equals(VOLUMES.get(name), service.get("volumes")));
    });
    // A volume with options of its own can be any directory of the host.
    check(wrong, "volumes", Collections.singletonMap("mmm_pgdata", null).equals(compose.get("volumes")));

    assertThat(wrong).as("missing or weaker than this test expects").isEmpty();
  }

  @Test
  void everyServiceRunsTheExpectedImage() {
    var wrong = new ArrayList<String>();
    services().forEach((name, service) -> {
      check(wrong, name + ".build", Objects.equals(BUILDS.get(name), service.get("build")));
      if (BUILDS.containsKey(name)) {
        check(wrong, name + ".image", !service.containsKey("image"));
        check(wrong, name + ".pull_policy", !service.containsKey("pull_policy"));
      } else if (PUBLISHED_IMAGES.containsKey(name)) {
        check(wrong, name + ".image", PUBLISHED_IMAGES.get(name).equals(service.get("image")));
        check(wrong, name + ".pull_policy", !service.containsKey("pull_policy"));
      } else if (name.equals("invitations")) {
        check(wrong, name + ".image", INVITATIONS_IMAGE.equals(service.get("image")));
        check(wrong, name + ".pull_policy", "never".equals(service.get("pull_policy")));
      } else {
        check(wrong, name + ".image", PINNED_IMAGE.matcher(String.valueOf(service.get("image"))).matches());
      }
    });

    assertThat(wrong).as("not the expected build or image, or an image without a digest").isEmpty();
  }

  @Test
  void everyServiceHasLimits() {
    var wrong = new ArrayList<String>();
    services().forEach((name, service) -> {
      check(wrong, name + ".pids_limit",
          PIDS_LIMITS.containsKey(name) && PIDS_LIMITS.get(name).equals(service.get("pids_limit")));
      if (WITHOUT_MEMORY_LIMIT.contains(name)) {
        return;
      }
      int memory = megabytes(service.get("mem_limit"));
      check(wrong, name + ".mem_limit", memory > 0 && memory <= MAX_MEMORY_MB);
      // Equal: no swap. Docker would otherwise allow as much swap as memory.
      check(wrong, name + ".memswap_limit", megabytes(service.get("memswap_limit")) == memory);
      check(wrong, name + ".ulimits", Map.of("core", 0).equals(service.get("ulimits")));
    });

    assertThat(wrong).as("no limit, or one this test does not accept. pids_limit: enter a new service in "
        + "PIDS_LIMITS with its own value, measured under load").isEmpty();
  }

  /** Java as process 1 leaves what a timed-out healthcheck started as zombies, until pids_limit is reached. */
  @Test
  void orphansOfTheHealthcheckAreCollected() {
    var wrong = new ArrayList<String>();
    services().forEach((name, service) -> check(wrong, name + ".init", !USER_FROM_IMAGE.contains(name)
        || !service.containsKey("healthcheck") || Boolean.TRUE.equals(service.get("init"))));

    assertThat(wrong).as("our JVM with a healthcheck, but without init: true").isEmpty();
  }

  /** If HangWatchdog cannot cure a hang, it ends the process. That helps only if Docker starts it again. */
  @Test
  void theApplicationIsStartedAgainAfterAHang() {
    assertThat(services().get("app").get("restart")).as("app.restart").isEqualTo("unless-stopped");
    assertThat(services().get("app-dev").get("restart")).as("app-dev.restart").isEqualTo("on-failure:5");
  }

  /** Otherwise connections that never log in occupy the processes of the database for a minute. */
  @Test
  void theDatabaseSoonClosesConnectionsWithoutLogin() {
    // Once and in this spelling: PostgreSQL takes the last one.
    assertThat(entries()).filteredOn(e -> withoutSpelling(e.text()).contains("AUTHENTICATIONTIMEOUT"))
        .as("exactly once " + AUTHENTICATION_TIMEOUT.text()).containsExactly(AUTHENTICATION_TIMEOUT);
    var command = (List<?>) services().get("postgres").get("command");
    assertThat(Collections.indexOfSubList(command, List.of("-c", AUTHENTICATION_TIMEOUT.text()))).as("-c before it")
        .isNotNegative();
  }

  /** Everything a network may set: external would hand it to someone else, driver_opts can open it. */
  @Test
  void theNetworksHaveOnlyTheExpectedSettings() {
    var networks = (Map<?, ?>) compose.get("networks");
    assertThat(networks == null ? Set.of() : networks.keySet())
        .as("networks: a new one needs a check of its settings here")
        .isEqualTo(Set.of("backend_mmm_net", "db_migrate"));

    var wrong = new ArrayList<String>();
    check(wrong, "networks.backend_mmm_net", addressRange().keySet().equals(Set.of("subnet", "gateway"))
        && Map.of("name", "backend_mmm_net", "driver", "bridge", "ipam", Map.of("config", List.of(addressRange())))
            .equals(networks.get("backend_mmm_net")));
    check(wrong, "networks.db_migrate", Map.of("name", "mmm_db_migrate", "driver", "bridge", "internal", true)
        .equals(networks.get("db_migrate")));

    assertThat(wrong).as("not exactly the settings this test expects. A new one belongs here only if it opens the "
        + "network to nobody; db_migrate stays internal").isEmpty();
  }

  /** Any other address could choose the client address itself, and with it get around all limits per client. */
  @Test
  void theBackendTrustsOnlyTheGatewayOfItsNetwork() {
    String subnet = String.valueOf(addressRange().get("subnet"));
    String gateway = String.valueOf(addressRange().get("gateway"));
    assertThat(gateway.matches(IPV4) && subnet.matches(IPV4 + "/([12]?\\d|3[0-2])")
        && new IpAddressMatcher(subnet).matches(gateway))
        .as("networks.backend_mmm_net: one IPv4 subnet, and the gateway lies in it").isTrue();

    // In the whole file, in whatever spelling: another mention could win over this address.
    assertThat(entries()).filteredOn(e -> TRUSTED_PROXY.matcher(withoutSpelling(e.text())).find())
        .as("the trusted address: only APP_TRUSTED_PROXY, once in app and once in app-dev, each the gateway of "
            + "backend_mmm_net with /32. Change all three together")
        .containsExactlyInAnyOrder(
            new Entry("services.app.environment", "APP_TRUSTED_PROXY", gateway + "/32"),
            new Entry("services.app-dev.environment", "APP_TRUSTED_PROXY", gateway + "/32"));
  }

  /** @return empty unless backend_mmm_net has exactly one */
  private Map<?, ?> addressRange() {
    return compose.get("networks") instanceof Map<?, ?> networks
        && networks.get("backend_mmm_net") instanceof Map<?, ?> network && network.get("ipam") instanceof Map<?, ?> ipam
        && ipam.get("config") instanceof List<?> ranges && ranges.size() == 1
        && ranges.getFirst() instanceof Map<?, ?> range ? range : Map.of();
  }

  /** Without networks Docker would use the default network, with internet access. */
  @Test
  void everyServiceIsOnlyInTheNetworksItNeeds() {
    var wrong = new ArrayList<String>();
    services().forEach((name, service) -> check(wrong, name + ".networks",
        service.get("networks") instanceof List<?> list && new HashSet<>(list).equals(SERVICE_NETWORKS.get(name))));

    assertThat(wrong).as("not exactly the networks in SERVICE_NETWORKS, as a plain list of names. Enter a new service "
        + "there with only the networks it needs").isEmpty();
  }

  private static void check(List<String> wrong, String place, boolean right) {
    if (!right) {
      wrong.add(place);
    }
  }

  /** @return 0 for anything but a number with m or g */
  private static int megabytes(Object limit) {
    var matcher = Pattern.compile("(\\d{1,5})([mg])").matcher(String.valueOf(limit));
    return matcher.matches() ? Integer.parseInt(matcher.group(1)) * (matcher.group(2).equals("g") ? 1024 : 1) : 0;
  }

  private static final Map<String, Object> LIMITED_LOGS =
      Map.of("driver", "json-file", "options", Map.of("max-size", "50m", "max-file", "5"));

  /** When a service starts: with which profiles, again after its end, and after which others. */
  private record Start(List<String> profiles, String restart, Map<String, Object> dependsOn) {}

  private static final Map<String, String> HEALTHY = Map.of("condition", "service_healthy");
  private static final Map<String, String> SUCCEEDED = Map.of("condition", "service_completed_successfully");

  private static final Map<String, Start> STARTS = Map.of(
      "postgres", new Start(List.of(), "unless-stopped", Map.of()),
      "migrate", new Start(List.of("prod"), "no", Map.of("postgres", HEALTHY)),
      "migrate-dev", new Start(List.of("dev"), "no", Map.of("postgres", HEALTHY)),
      "mailpit", new Start(List.of("dev"), "no", Map.of()),
      "app-dev", new Start(List.of("dev"), "on-failure:5",
          Map.of("postgres", HEALTHY, "migrate-dev", SUCCEEDED, "mailpit", HEALTHY)),
      "app", new Start(List.of("prod"), "unless-stopped", Map.of("postgres", HEALTHY, "migrate", SUCCEEDED)),
      // Nothing to wait for: it must not start the database or apply migrations.
      "invitations", new Start(List.of("invitations"), "no", Map.of()));

  /** Complete: PostgreSQL takes the last of two equal settings, in several spellings. */
  private static final Map<String, List<String>> COMMANDS = Map.of("migrate", List.of("migrate"),
      "migrate-dev", List.of("migrate"), "postgres", List.of(
      "postgres", "-c", "hba_file=/etc/postgresql/pg_hba.conf", "-c", "password_encryption=scram-sha-256",
      "-c", "log_connections=on", "-c", "log_disconnections=on",
      "-c", "log_line_prefix=%m [%p] user=%u db=%d client=%r ", "-c", "log_error_verbosity=terse",
      "-c", AUTHENTICATION_TIMEOUT.text()));

  /** Without its last word the web application would start. */
  private static final Map<String, List<String>> ENTRYPOINTS =
      Map.of("invitations", List.of("java", "-jar", "/opt/app/app.jar", "invitations"));

  /** They run once and end. */
  private static final Set<String> WITHOUT_HEALTHCHECK = Set.of("migrate", "migrate-dev", "invitations");

  private static final List<String> APP_HEALTHCHECK = List.of("CMD", "bash", "-c",
      "exec 3<>/dev/tcp/127.0.0.1/9001 && printf 'GET /actuator/health HTTP/1.0\\r\\n\\r\\n' >&3 "
          + "&& grep -q '\"status\":\"UP\"' <&3");

  /** For postgres only the form is checked, not the command. */
  private static final Map<String, List<String>> HEALTHCHECKS = Map.of("app", APP_HEALTHCHECK,
      "app-dev", APP_HEALTHCHECK, "mailpit", List.of("CMD", "/mailpit", "readyz"));

  /** Images that are not ours. Tag and digest change with every update. */
  private static final Map<String, String> REPOSITORIES = Map.of("postgres", "postgres", "mailpit", "axllent/mailpit");

  private static final Map<String, List<String>> PORTS = Map.of(
      "mailpit", List.of("127.0.0.1:8025:8025"),
      "app-dev", List.of("127.0.0.1:${APP_PORT:-9000}:9000"), "app", List.of("127.0.0.1:${APP_PORT:-9000}:9000"));

  private static final String MIGRATE_VARIABLES = """
      FLYWAY_URL=jdbc:postgresql://postgres:5432/${POSTGRES_DB:?set POSTGRES_DB in .env}
      FLYWAY_USER=${DB_OWNER_USER:?set DB_OWNER_USER in .env}
      FLYWAY_PASSWORD=${DB_OWNER_PASSWORD:?set DB_OWNER_PASSWORD in .env}
      FLYWAY_LOCATIONS=filesystem:/flyway/sql
      FLYWAY_PLACEHOLDERS_APP_ROLE=${DB_APP_USER:?set DB_APP_USER in .env}
      FLYWAY_CLEAN_DISABLED=true
      FLYWAY_VALIDATE_MIGRATION_NAMING=true
      FLYWAY_REPORT_ENABLED=false
      REDGATE_DISABLE_TELEMETRY=true
      TZ=${TZ:-UTC}""";

  /**
   * NAME=value for each service. Any other variable or value could change a setting that the application or the image
   * has made safe, e.g. show the API documentation in production or allow Flyway to delete the schema.
   */
  private static final Map<String, String> VARIABLES = Map.of(
      "postgres", """
          POSTGRES_USER=${POSTGRES_USER:?set POSTGRES_USER in .env}
          POSTGRES_PASSWORD=${POSTGRES_PASSWORD:?set POSTGRES_PASSWORD in .env}
          POSTGRES_DB=${POSTGRES_DB:?set POSTGRES_DB in .env}
          DB_OWNER_USER=${DB_OWNER_USER:?set DB_OWNER_USER in .env}
          DB_OWNER_PASSWORD=${DB_OWNER_PASSWORD:?set DB_OWNER_PASSWORD in .env}
          DB_APP_USER=${DB_APP_USER:?set DB_APP_USER in .env}
          DB_APP_PASSWORD=${DB_APP_PASSWORD:?set DB_APP_PASSWORD in .env}
          TZ=${TZ:-UTC}
          PGDATA=/var/lib/postgresql/data/pgdata""",
      "migrate", MIGRATE_VARIABLES, "migrate-dev", MIGRATE_VARIABLES,
      "mailpit", """
          MP_SMTP_AUTH_ACCEPT_ANY=true
          MP_SMTP_AUTH_ALLOW_INSECURE=true
          MP_SMTP_DISABLE_RDNS=true
          MP_DISABLE_VERSION_CHECK=true""",
      "app-dev", """
          SPRING_APPLICATION_NAME=MassiveMarketManager
          SPRING_PROFILES_ACTIVE=${SPRING_PROFILES_ACTIVE:-docker}
          SPRING_DATASOURCE_URL=jdbc:postgresql://postgres:5432/${POSTGRES_DB:?set POSTGRES_DB in .env}
          SPRING_DATASOURCE_USERNAME=${DB_APP_USER:?set DB_APP_USER in .env}
          SPRING_DATASOURCE_PASSWORD=${DB_APP_PASSWORD:?set DB_APP_PASSWORD in .env}
          SERVER_PORT=9000
          APP_TRUSTED_PROXY=10.231.7.1/32
          APP_LIMITS_ALL_SIGN_UPS_BURST=1000
          APP_LIMITS_ALL_SIGN_UPS_REFILL=1000
          APP_LIMITS_ALL_SIGN_UPS_PER=1d
          APP_AUTH_PUBLIC_SIGN_UP=${DEV_PUBLIC_SIGN_UP:-closed}
          TZ=${TZ:-UTC}
          JWT_SECRET=${JWT_SECRET:?set JWT_SECRET in .env}
          SPRING_MAIL_HOST=mailpit
          SPRING_MAIL_PORT=1025
          SPRING_MAIL_USERNAME=
          SPRING_MAIL_PASSWORD=
          SPRING_MAIL_PROPERTIES_MAIL_SMTP_AUTH=false
          SPRING_MAIL_PROPERTIES_MAIL_SMTP_STARTTLS_ENABLE=false
          SPRING_MAIL_PROPERTIES_MAIL_SMTP_STARTTLS_REQUIRED=false
          SPRINGDOC_API_DOCS_ENABLED=true
          SPRINGDOC_SWAGGER_UI_ENABLED=true
          APP_MAIL_FROM=${APP_MAIL_FROM:-no-reply@massivemarketmanager.de}
          APP_FRONTEND_BASE_URL=${APP_FRONTEND_BASE_URL:-https://massivemarketmanager.de}""",
      "app", """
          SPRING_APPLICATION_NAME=MassiveMarketManager
          SPRING_PROFILES_ACTIVE=${SPRING_PROFILES_ACTIVE:-docker}
          SPRING_DATASOURCE_URL=jdbc:postgresql://postgres:5432/${POSTGRES_DB:?set POSTGRES_DB in .env}
          SPRING_DATASOURCE_USERNAME=${DB_APP_USER:?set DB_APP_USER in .env}
          SPRING_DATASOURCE_PASSWORD=${DB_APP_PASSWORD:?set DB_APP_PASSWORD in .env}
          SERVER_PORT=9000
          APP_TRUSTED_PROXY=10.231.7.1/32
          APP_AUTH_PUBLIC_SIGN_UP=closed
          TZ=${TZ:-UTC}
          JWT_SECRET=${JWT_SECRET:?set JWT_SECRET in .env}
          SPRING_MAIL_HOST=${SPRING_MAIL_HOST:-smtp.eu.mailgun.org}
          SPRING_MAIL_PORT=${SPRING_MAIL_PORT:-587}
          SPRING_MAIL_USERNAME=${SPRING_MAIL_USERNAME:?set SPRING_MAIL_USERNAME in .env}
          SPRING_MAIL_PASSWORD=${SPRING_MAIL_PASSWORD:?set SPRING_MAIL_PASSWORD in .env}
          APP_MAIL_FROM=${APP_MAIL_FROM:-no-reply@massivemarketmanager.de}
          APP_FRONTEND_BASE_URL=${APP_FRONTEND_BASE_URL:-https://massivemarketmanager.de}""",
      "invitations", """
          SPRING_DATASOURCE_URL=jdbc:postgresql://postgres:5432/${POSTGRES_DB:?set POSTGRES_DB in .env}
          SPRING_DATASOURCE_USERNAME=${DB_APP_USER:?set DB_APP_USER in .env}
          SPRING_DATASOURCE_PASSWORD=${DB_APP_PASSWORD:?set DB_APP_PASSWORD in .env}
          TZ=${TZ:-UTC}""");

  /** The first rule that matches a connection counts. */
  private static final List<String> HBA_RULES = List.of("local all all scram-sha-256",
      "host all +mmm_network_login samenet scram-sha-256", "host all all all reject");

  /** Every instruction; only what withoutFreeParts replaces by a word in angle brackets may change. */
  private static final String DOCKERFILE = """
      FROM maven:<tag>@<digest> AS build
      WORKDIR /app
      COPY pom.xml .
      RUN --mount=type=cache,target=/root/.m2 mvn -B -q -DskipTests dependency:go-offline
      COPY src ./src
      RUN --mount=type=cache,target=/root/.m2 mvn -B -DskipTests clean package
      RUN cp target/*.jar app.jar && java -Djarmode=tools -jar app.jar extract --destination extracted
      FROM flyway/flyway:<tag>@<digest> AS migrate
      COPY src/main/resources/db/migration /flyway/sql
      ENV JAVA_TOOL_OPTIONS="-XX:-CreateCoredumpOnCrash"
      RUN grep '^P:' /lib/apk/db/installed | sort > /tmp/before && apk upgrade --no-cache \
          && grep '^P:' /lib/apk/db/installed | sort | diff /tmp/before - && rm /tmp/before
      RUN rm -r /flyway/drivers/gcp
      USER 65534:65534
      FROM eclipse-temurin:<tag>@<digest> AS runtime
      LABEL <texts>
      RUN apt-get update --error-on=any && DEBIAN_FRONTEND=noninteractive apt-get upgrade --yes \
          && apt-get clean && rm -rf /var/lib/apt/lists/*
      RUN rm /usr/bin/pebble
      RUN addgroup --system app && adduser --system --ingroup app app
      WORKDIR /opt/app
      USER app
      COPY --from=build /app/extracted/lib/ /opt/app/lib/
      COPY --from=build /app/extracted/app.jar /opt/app/app.jar
      ENV MALLOC_ARENA_MAX=<number>
      ENV JAVA_TOOL_OPTIONS="-XX:-CreateCoredumpOnCrash -XX:+ExitOnOutOfMemoryError -XX:+UseG1GC \
      -XX:MaxRAMPercentage=<number> -XX:InitialRAMPercentage=<number> \
      -Djdk.virtualThreadScheduler.maxPoolSize=<number> -Dfile.encoding=UTF-8 -Duser.timezone=UTC"
      LABEL com.massivemarketmanager.invitations="1"
      EXPOSE 9000
      ENTRYPOINT ["java","-jar","/opt/app/app.jar"]
      FROM scratch AS frontend
      FROM node:<tag>@<digest> AS page
      WORKDIR /page
      COPY --from=frontend package.json package-lock.json .nvmrc ./
      RUN test "$(node -p 'process.versions.node.split(".")[0]')" = "$(tr -d 'v\\r\\n' < .nvmrc)"
      RUN npm ci --ignore-scripts --no-audit --no-fund
      COPY --from=frontend index.html vite.config.js jsconfig.json ./
      COPY --from=frontend public ./public
      COPY --from=frontend src ./src
      RUN npm run build
      FROM build AS app-with-page
      COPY --from=page /page/dist /app/page/static
      RUN jar --update --file extracted/app.jar -C page static
      FROM runtime AS release
      COPY --from=app-with-page /app/extracted/app.jar /opt/app/app.jar""";

  /** One instruction of the Dockerfile and the line where it starts. */
  private record Instruction(int line, String text) {}

  /** The dialogue of invitations contains the e-mail address: Docker must not record it. */
  @Test
  void noServiceCanFillTheDiskWithItsLog() {
    var wrong = new ArrayList<String>();
    services().forEach((name, service) -> check(wrong, name + ".logging",
        (name.equals("invitations") ? Map.of("driver", "none") : LIMITED_LOGS).equals(service.get("logging"))));

    assertThat(wrong).as("every service, also a new one, needs logging: *logging with the limits in LIMITED_LOGS; "
        + "only invitations has the driver none").isEmpty();
  }

  @Test
  void everyServiceStartsOnlyWhenItShould() {
    var wrong = new ArrayList<String>();
    // Here for all tests: the others only look at the services that exist.
    STARTS.keySet().forEach(name -> check(wrong, name + " is missing", services().containsKey(name)));
    services().forEach((name, service) -> {
      var start = STARTS.get(name);
      if (start == null) {
        wrong.add(name + " is unknown");
        return;
      }
      check(wrong, name + ".profiles", start.profiles().equals(service.getOrDefault("profiles", List.of())));
      Object restart = service.getOrDefault("restart", "no");
      // Without quotes YAML reads no as false.
      check(wrong, name + ".restart", start.restart().equals(Boolean.FALSE.equals(restart) ? "no" : restart));
      check(wrong, name + ".depends_on", start.dependsOn().equals(service.getOrDefault("depends_on", Map.of())));
    });

    assertThat(wrong).as("not exactly as in STARTS. Enter a new service there; one for development needs the "
        + "profile dev, and app waits until migrate has succeeded. If a service is no longer needed, remove it from "
        + "all tables of this test").isEmpty();
  }

  @Test
  void everyServiceRunsOnlyTheExpectedCommand() {
    var wrong = new ArrayList<String>();
    services().forEach((name, service) -> {
      check(wrong, name + ".command", Objects.equals(COMMANDS.get(name), service.get("command")));
      check(wrong, name + ".entrypoint", Objects.equals(ENTRYPOINTS.get(name), service.get("entrypoint")));
    });

    assertThat(wrong).as("not exactly as in COMMANDS and ENTRYPOINTS. Undo the change, or enter it there if it weakens "
        + "nothing: for postgres the command decides who may log in and what is logged").isEmpty();
  }

  @Test
  void theImagesOfOthersComeFromTheExpectedRepository() {
    var wrong = new ArrayList<String>();
    services().forEach((name, service) -> check(wrong, name + ".image", USER_FROM_IMAGE.contains(name)
        || REPOSITORIES.containsKey(name) && String.valueOf(service.get("image"))
            .matches(Pattern.quote(REPOSITORIES.get(name)) + ":[\\w.-]+@sha256:[0-9a-f]{64}")));

    assertThat(wrong).as("needs the image from REPOSITORIES, as repository:tag@sha256:digest. Enter a new service "
        + "there only with a repository you trust").isEmpty();
  }

  /** Others wait for it, and without one nobody sees that a service hangs. */
  @Test
  void everyServiceThatKeepsRunningHasAHealthcheck() {
    var wrong = new ArrayList<String>();
    services().forEach((name, service) -> {
      Object healthcheck = service.get("healthcheck");
      if (WITHOUT_HEALTHCHECK.contains(name)) {
        check(wrong, name + ".healthcheck", !service.containsKey("healthcheck"));
        return;
      }
      check(wrong, name + ".healthcheck", isActiveHealthcheck(healthcheck));
      check(wrong, name + ".healthcheck.test", name.equals("postgres")
          || healthcheck instanceof Map<?, ?> map && Objects.equals(HEALTHCHECKS.get(name), map.get("test")));
    });

    assertThat(wrong).as("needs a healthcheck with a test as a list (CMD or CMD-SHELL), interval up to 30s, timeout up "
        + "to 10s, up to 10 retries, start_period up to 120s, all in seconds, and nothing else. The test has to be the "
        + "one in HEALTHCHECKS: enter a new one there only if it fails when the service does not work. Only services "
        + "that run once have none (WITHOUT_HEALTHCHECK)").isEmpty();
  }

  private static boolean isActiveHealthcheck(Object healthcheck) {
    return healthcheck instanceof Map<?, ?> map
        && Set.of("test", "interval", "timeout", "retries", "start_period").containsAll(map.keySet())
        && map.get("test") instanceof List<?> test && test.size() > 1
        && Set.of("CMD", "CMD-SHELL").contains(test.getFirst())
        && String.valueOf(map.get("interval")).matches("([1-9]|[12]\\d|30)s")
        && String.valueOf(map.get("timeout")).matches("([1-9]|10)s")
        && String.valueOf(map.get("retries")).matches("[1-9]|10")
        && (!map.containsKey("start_period")
            || String.valueOf(map.get("start_period")).matches("([1-9]\\d?|1[01]\\d|120)s"));
  }

  @Test
  void everyServicePublishesOnlyTheExpectedPorts() {
    var wrong = new ArrayList<String>();
    services().forEach((name, service) ->
        check(wrong, name + ".ports", Objects.equals(PORTS.get(name), service.get("ports"))));

    assertThat(wrong).as("not exactly the ports in PORTS. Enter one there only if the host itself has to reach it")
        .isEmpty();
  }

  @Test
  void everyServiceGetsOnlyTheExpectedVariables() {
    var wrong = new ArrayList<String>();
    services().forEach((name, service) -> {
      // As a list the names could not be told from the values.
      if (!VARIABLES.containsKey(name)
          || !(service.getOrDefault("environment", Map.of()) instanceof Map<?, ?> actual)) {
        wrong.add(name + ".environment is not in VARIABLES or not written as NAME: value");
        return;
      }
      var expected = new HashMap<String, String>();
      VARIABLES.get(name).lines().map(l -> l.split("=", 2)).forEach(v -> expected.put(v[0], v[1]));
      expected.forEach((variable, value) -> {
        String place = name + ".environment." + variable;
        Object given = actual.get(variable);
        check(wrong, place + " is missing", actual.containsKey(variable));
        // Without quotes yes, on and true are the same here, but not for Compose.
        check(wrong, place + " has another value, or one that needs quotes", !actual.containsKey(variable)
            || (given instanceof String || given instanceof Integer) && value.equals(given.toString()));
      });
      // Cut: { NAME=value } and { NAME:value } are names as a whole.
      actual.keySet().stream().filter(v -> !expected.containsKey(v)).forEach(v -> wrong.add(
          name + ".environment." + String.valueOf(v).replaceFirst("(?s)\\W.*", "") + " is unknown"));
    });

    assertThat(wrong).as("not exactly the variables in VARIABLES. Undo the change, or enter it there if it weakens "
        + "nothing in production").isEmpty();
  }

  /** A profile, an imported file or another spelling could switch it on again. */
  @Test
  void theSettingsFilesKeepTheApiDocumentationOff() throws IOException {
    var root = Path.of("src/main/resources");
    List<Path> files;
    try (Stream<Path> all = Files.walk(root)) {
      files = all.toList();
    }
    assertThat(files)
        .filteredOn(f -> f.getFileName().toString().matches("(?i)(application|invitations).*\\.(properties|xml|ya?ml)"))
        .as("settings files: Spring reads such names by itself, e.g. for a profile. Put the settings into one of the "
            + "two files, or give a file that has no settings another name")
        .containsExactlyInAnyOrder(root.resolve("application.properties"), root.resolve("invitations.properties"));

    var settings = new ArrayList<Entry>();
    // All of them: the code can load a file with any name.
    for (Path file : files.stream().filter(f -> f.toString().endsWith(".properties")).toList()) {
      try (Reader reader = Files.newBufferedReader(file)) {
        // Every setting, not only the last one with a name: Spring can read one file as several.
        new Properties() {
          @Override
          public synchronized Object put(Object name, Object value) {
            settings.add(new ComposeFileTest.Entry(file.getFileName().toString(), name.toString(), value.toString()));
            return null;
          }
        }.load(reader);
      }
    }
    assertThat(settings).filteredOn(e -> withoutSpelling(e.name()).matches("SPRING(DOC|PROFILES|CONFIG).*"))
        .as("application.properties sets springdoc.api-docs.enabled and springdoc.swagger-ui.enabled to false, each "
            + "once. Remove every other springdoc, spring.profiles or spring.config setting")
        .containsExactlyInAnyOrder(new Entry("application.properties", "springdoc.api-docs.enabled", "false"),
            new Entry("application.properties", "springdoc.swagger-ui.enabled", "false"));
  }

  @Test
  void onlyTheTwoRolesMayLogInToTheDatabaseOverTheNetwork() throws IOException {
    // A comment that ends with a backslash stays: it would swallow the rule in the next line.
    var rules = plainText("ops/db/pg_hba.conf").lines()
        .map(l -> l.replaceFirst("#.*(?<!\\\\)$", "").strip().replaceAll("\\s+", " "))
        .filter(l -> !l.isEmpty()).toList();

    assertThat(rules.equals(HBA_RULES)).as("ops/db/pg_hba.conf has not exactly the rules in HBA_RULES, in this order. "
        + "Undo the change, or enter it there: only the two roles may log in over the network, only with SCRAM")
        .isTrue();
  }

  /** Files, arguments and -D options in an image can outrank compose.yaml: they could open sign-up, for example. */
  @Test
  void theDockerfileHasOnlyTheExpectedInstructions() throws IOException {
    var actual = instructions();
    var expected = DOCKERFILE.lines().toList();
    int same = 0;
    while (same < Math.min(actual.size(), expected.size())
        && withoutFreeParts(actual.get(same).text()).equals(expected.get(same))) {
      same++;
    }

    assertThat(same == actual.size() && same == expected.size())
        .as("Dockerfile, " + (same < actual.size() ? "line " + actual.get(same).line() : "at the end") + ": the first "
            + "difference from DOCKERFILE. Undo the change, or enter it there if it adds no setting, file or right. "
            + "Settings of the application belong in application.properties or compose.yaml").isTrue();
  }

  /** From a cache the step with the security updates would bring the packages of an earlier day into a release. */
  @Test
  void theSecurityUpdatesNeverComeFromACache() throws IOException {
    var builds = Files.readAllLines(Path.of("ops/release/build-images.sh")).stream()
        .filter(l -> l.matches("\\s*docker (build|buildx|image build)\\b.*")).toList();
    assertThat(builds).as("build-images.sh").singleElement().asString()
        .startsWith("  docker build --no-cache-filter migrate,runtime ").doesNotContain("--cache-from");
    for (String workflow : List.of("image.yml", "release-image.yml")) {
      assertThat(Files.readString(Path.of("../.github/workflows", workflow)))
          .as(workflow + " builds only with build-images.sh")
          .contains("bash ops/release/build-images.sh").doesNotContainPattern("docker (build|image build)|build-push");
    }
  }

  /**
   * The scripts are tested in ops/tests, but not whether the workflows use them. Without bash as the named shell a
   * refused scan would be green: only then a failure on the left of "| tee" counts.
   */
  @Test
  void theReleaseWorkflowsBuildScanAndOnlyThenPublish() throws IOException {
    String build = "bash ops/release/build-images.sh ../frontend ci";
    String scan = "bash ops/scan/scan.sh localhost/mmm-app:ci localhost/mmm-migrate:ci | tee -a \"$GITHUB_STEP_SUMMARY\"";
    assertThat(steps("release-image.yml", "release")).containsExactly(
        CHECKOUT, "bash ops/release/check-tag.sh \"$GITHUB_REF_NAME\"", build, scan,
        "TOKEN bash ops/release/publish-images.sh ci \"$GITHUB_REF_NAME\" | tee -a \"$GITHUB_STEP_SUMMARY\"");
    assertThat(steps("image.yml", "check")).containsExactly(CHECKOUT, "IF " + CHECKOUT, build.replace("../frontend", "\"$FRONTEND\""), scan);
    assertThat(steps("image.yml", "released")).hasSize(3).startsWith(CHECKOUT)
        .satisfies(s -> assertThat(s).startsWith("TOKEN images=\"$(bash ops/scan/download-released.sh)\"\n"), atIndex(1))
        .satisfies(s -> assertThat(s).startsWith("IF read ").endsWith(
            "bash ops/scan/scan.sh \"${images[@]}\" | tee -a \"$GITHUB_STEP_SUMMARY\""), atIndex(2));
    assertThat(steps("backend-ci.yml", "build_test_coverage")).contains("python3 -m unittest discover -s ops/tests");
  }

  private static final String CHECKOUT = "uses actions/checkout";

  /** What each job of the two workflows may do. */
  private static final Map<String, Object> PERMISSIONS = Map.of(
      "changes", Map.of("contents", "read", "pull-requests", "read"),
      "check", Map.of("contents", "read"),
      "released", Map.of("contents", "read", "packages", "read"),
      "release", Map.of("contents", "read", "packages", "write"));

  /** The steps of a job in their order, with IF and TOKEN in front of those with a condition or a secret. */
  private static List<String> steps(String workflow, String job) throws IOException {
    Map<?, ?> root;
    try (Reader reader = Files.newBufferedReader(Path.of("../.github/workflows", workflow))) {
      root = new Yaml(new SafeConstructor(new LoaderOptions())).load(reader);
    }
    var content = (Map<?, ?>) ((Map<?, ?>) root.get("jobs")).get(job);
    if (!workflow.equals("backend-ci.yml")) {
      assertThat(root.get("defaults")).as(workflow).isEqualTo(
          Map.of("run", Map.of("shell", "bash", "working-directory", "backend")));
      assertThat(content.containsKey("defaults") || content.containsKey("env") || root.containsKey("env")
          || content.containsKey("container") || content.containsKey("services")).as(workflow).isFalse();
      assertThat(root.get("permissions")).as(workflow).isEqualTo(Map.of());
      ((Map<?, ?>) root.get("jobs")).forEach((name, other) -> assertThat(((Map<?, ?>) other).get("permissions"))
          .as(workflow + ", " + name).isNotNull().isEqualTo(PERMISSIONS.get(name)));
    }
    assertThat(content.containsKey("continue-on-error")).as(workflow).isFalse();
    var commands = new ArrayList<String>();
    for (Object item : (List<?>) content.get("steps")) {
      var step = (Map<?, ?>) item;
      assertThat(step.containsKey("continue-on-error") || step.containsKey("shell")).as(workflow).isFalse();
      String secret = step.toString().toLowerCase(Locale.ROOT);
      commands.add((step.containsKey("if") ? "IF " : "")
          + (secret.contains("github.token") || secret.contains("secrets") ? "TOKEN " : "")
          + (step.get("run") instanceof String command ? command.strip()
              : "uses " + String.valueOf(step.get("uses")).replaceFirst("@.*", "")));
    }
    return commands;
  }

  /** What is left out here reaches neither the image nor the logs of its build: .env, a local build of the page. */
  @Test
  void onlyTheSourcesReachTheImageBuild() throws IOException {
    assertThat(plainText(".dockerignore").lines().filter(l -> !l.isEmpty() && !l.startsWith("#")).toList())
        .as(".dockerignore: the order counts, the last match wins")
        .containsExactly("*", "!pom.xml", "!src/main", "src/main/resources/static", "**/.env*");
    // Docker would read this file instead.
    assertThat(Path.of("Dockerfile.dockerignore")).doesNotExist();
  }

  /**
   * Java, Docker, Compose and PostgreSQL do not agree on which other characters are white space or end a line: a
   * command or rule could look like a comment here and count there.
   */
  private static String plainText(String file) throws IOException {
    String text = Files.readString(Path.of(file));
    var other = Pattern.compile("[^\\x20-\\x7E\\r\\n]|\\r(?!\\n)").matcher(text);
    if (other.find()) {
      long line = 1 + text.substring(0, other.start()).chars().filter(c -> c == '\n').count();
      throw new IllegalStateException(file + ", line " + line + ": only printable ASCII, spaces and normal line "
          + "ends are allowed. Remove the other character, e.g. a tab");
    }
    return text;
  }

  /** Read as Docker does, as far as this file needs it: plainText refuses characters that Docker takes differently. */
  private static List<Instruction> instructions() throws IOException {
    var instructions = new ArrayList<Instruction>();
    var text = new StringBuilder();
    int start = 0;
    String[] lines = plainText("Dockerfile").replace("\r\n", "\n").split("\n");
    for (int i = 0; i < lines.length; i++) {
      // Such a comment can choose another program to read the file, or another character than the backslash.
      boolean directive = lines[i].matches("(?is)\\s*#\\s*(syntax|escape|check)\\s*=.*");
      // Docker leaves these out between the lines of one instruction, too.
      if (lines[i].isBlank() || lines[i].strip().startsWith("#") && !directive) {
        continue;
      }
      if (text.isEmpty()) {
        start = i + 1;
      }
      // After exactly one backslash the next line follows without a space; two do not continue the line.
      boolean goesOn = lines[i].matches("(?s)(.*[^\\\\])?\\\\[ \\t]*");
      text.append(goesOn ? lines[i].substring(0, lines[i].lastIndexOf('\\')) : lines[i]);
      if (!goesOn) {
        instructions.add(new Instruction(start, text.toString().strip()));
        text.setLength(0);
      }
    }
    if (!text.isEmpty()) {
      instructions.add(new Instruction(start, text.toString().strip()));
    }
    return instructions;
  }

  /** Dependabot changes tags and digests; the numbers are for tuning. */
  private static String withoutFreeParts(String instruction) {
    return instruction
        .replaceFirst("^FROM (maven|flyway/flyway|eclipse-temurin|node):[\\w.-]+@sha256:[0-9a-f]{64}(?= AS )",
            "FROM $1:<tag>@<digest>")
        .replaceFirst("^LABEL( +org\\.opencontainers\\.image\\.\\w+=\"[^\"\\\\$]*\")+$", "LABEL <texts>")
        .replaceAll("(MALLOC_ARENA_MAX|RAMPercentage|maxPoolSize)=\\d+(\\.\\d+)?(?=[ \"]|$)", "$1=<number>");
  }

  @Test
  void noServiceUsesASettingNobodyChecked() {
    var unknown = new ArrayList<String>();
    services().forEach((name, service) -> service.keySet().stream().filter(s -> !KNOWN_SETTINGS.contains(s))
        .forEach(s -> unknown.add(name + "." + s)));

    assertThat(unknown).as("Settings this test does not know. If one gives the container no further rights and "
        + "loosens no limit, add its name to KNOWN_SETTINGS. Otherwise it needs a rule of its own here, and a "
        + "reason in compose.yaml").isEmpty();
  }

  /** The instructions of each stage of the Dockerfile that runs, by its name. Comments do not count. */
  private static Map<String, List<String>> stagesThatRun() throws IOException {
    String dockerfile = Files.readString(Path.of("Dockerfile")).replaceAll("(?m)^\\s*#.*\\R?", "");
    var stages = new HashMap<String, List<String>>();
    // The first part is what stands before the first FROM.
    Stream.of(dockerfile.split("(?mi)^\\s*FROM ")).skip(1).map(s -> s.lines().toList())
        .forEach(lines -> stages.put(lines.getFirst().replaceFirst("(?i).* AS ", "").strip(), lines));
    // release is runtime with another app.jar and nothing else: theDockerfileHasOnlyTheExpectedInstructions.
    stages.keySet().removeAll(Set.of("build", "frontend", "page", "app-with-page", "release"));
    assertThat(stages.keySet()).as("stages that run").isEqualTo(STAGE_USERS.keySet());
    return stages;
  }

  @Test
  void ourImagesDoNotRunAsRoot() throws IOException {
    var users = new HashMap<String, String>();
    // The last one counts.
    stagesThatRun().forEach((name, lines) -> users.put(name, lines.stream().filter(l -> l.matches("(?i)\\s*USER\\s.*"))
        .map(l -> l.strip().substring(4).strip()).reduce("none", (_, user) -> user)));

    assertThat(users).as("last USER of each stage").isEqualTo(STAGE_USERS);
  }

  /** A core limit of 0 does not apply when the kernel pipes the dump to a program: the JVM must not start one. */
  @Test
  void theJvmWritesNoCoreDump() throws IOException {
    var wrong = new ArrayList<String>();
    stagesThatRun().forEach((name, lines) -> {
      var found = lines.stream().filter(l -> l.contains("JAVA_TOOL_OPTIONS") || l.contains("CoredumpOnCrash")).toList();
      String line = found.size() == 1 ? found.getFirst() : "";
      // Only once in the line, too: the JVM takes the last one.
      check(wrong, name, line.indexOf("CoredumpOnCrash") == line.lastIndexOf("CoredumpOnCrash")
          && line.matches("ENV JAVA_TOOL_OPTIONS=\"([^\"\\s]+ )*-XX:-CreateCoredumpOnCrash( [^\"\\s]+)*\""));
    });
    assertThat(wrong).as("stages of the Dockerfile that do not set JAVA_TOOL_OPTIONS exactly once, in one line with "
        + "-XX:-CreateCoredumpOnCrash").isEmpty();

    // Options set here would replace those of the image or win over them.
    assertThat(entries()).filteredOn(e -> e.text().contains("CoredumpOnCrash")
        || withoutSpelling(e.name()).matches("JAVATOOLOPTIONS|(JDK)?JAVAOPTIONS")).isEmpty();
  }

  /** More carrier threads all the time take the CPU from the password hashing: far fewer sign-ins succeed (#318). */
  @Test
  void onlyHangWatchdogAddsCarrierThreads() throws IOException {
    String runtime = String.join("\n", stagesThatRun().get("runtime"));

    assertThat(runtime.contains("virtualThreadScheduler.parallelism"))
        .as("Dockerfile, stage runtime: sets virtualThreadScheduler.parallelism").isFalse();
    // Exactly once: the JVM takes the last one.
    var maximum = Pattern.compile("virtualThreadScheduler\\.maxPoolSize=(\\d{1,5})(?=[ \"])").matcher(runtime).results()
        .map(m -> Integer.valueOf(m.group(1))).toList();
    // At least what HangWatchdog adds. At most half: the rest is for all other threads and the healthcheck.
    assertThat(maximum).as("maxPoolSize").singleElement().asInstanceOf(INTEGER)
        .isBetween(64, PIDS_LIMITS.get("app") / 2);
  }

  /** From the jar that Maven builds, with the libraries inside, a hang while loading classes is more likely (#318). */
  @Test
  void theImageContainsTheExtractedJar() throws IOException {
    var copies = stagesThatRun().get("runtime").stream().filter(l -> l.matches("(?i)\\s*(COPY|ADD)\\s.*")).toList();

    assertThat(copies.equals(List.of("COPY --from=build /app/extracted/lib/ /opt/app/lib/",
        "COPY --from=build /app/extracted/app.jar /opt/app/app.jar")))
        .as("Dockerfile, stage runtime: copies only lib and app.jar of the extracted jar, in this order").isTrue();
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
