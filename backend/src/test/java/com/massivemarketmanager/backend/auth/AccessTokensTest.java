package com.massivemarketmanager.backend.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.massivemarketmanager.backend.auth.AccessTokens.Subject;
import com.massivemarketmanager.backend.config.InvalidSecretException;
import com.massivemarketmanager.backend.limits.MutableClock;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import javax.crypto.Mac;
import javax.crypto.SecretKey;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.web.MockHttpServletRequest;

class AccessTokensTest {

  /** What {@link #base} holds. */
  private static final Subject SUBJECT = new Subject(7, 70);

  private static AccessTokens withSecret(String secret) {
    return new AccessTokens(secret, "mmm", 900, Clock.systemUTC());
  }

  private static TokenService.AccessToken create(AccessTokens tokens, long userId) {
    return tokens.create(userId, 420, Instant.now().plusSeconds(3600));
  }

  private static String randomBase64Url(int bytes) {
    byte[] b = new byte[bytes];
    new SecureRandom().nextBytes(b);
    return Base64.getUrlEncoder().withoutPadding().encodeToString(b);
  }

  private static SecretKey keyOf(String secret) {
    return Keys.hmacShaKeyFor(Base64.getUrlDecoder().decode(secret));
  }

  @Test
  void aShortSecretIsRefused() {
    String secret = randomBase64Url(16);

    assertThatThrownBy(() -> withSecret(secret))
        .isInstanceOf(InvalidSecretException.class)
        .hasMessage("JWT_SECRET must decode to at least 32 bytes, but has 16");
  }

  @Test
  void aMissingOrMalformedSecretIsRefused() {
    assertThatThrownBy(() -> withSecret("")).isInstanceOf(InvalidSecretException.class);
    assertThatThrownBy(() -> withSecret("root")).isInstanceOf(InvalidSecretException.class);
    assertThatThrownBy(() -> withSecret("%%%%")).isInstanceOf(InvalidSecretException.class);
  }

  @Test
  void tokensSignedWithAValidSecretVerify() {
    var tokens = withSecret(randomBase64Url(48));

    String token = create(tokens, 42).token();

    assertThat(tokens.subject(token)).contains(new Subject(42, 420));

    // The payload is readable by anyone holding the token: no e-mail address, no role.
    String payload = new String(Base64.getUrlDecoder().decode(token.split("\\.")[1]), StandardCharsets.UTF_8);
    assertThat(payload).doesNotContain("@", "\"email\"", "\"role\"");
  }

  @Test
  void onlyHs256AccessTokensOfThisApiAreAccepted() {
    String secret = randomBase64Url(64); // long enough for HS256, HS384 and HS512
    var tokens = withSecret(secret);
    SecretKey key = keyOf(secret);
    Date inAMinute = Date.from(Instant.now().plusSeconds(60));

    assertThat(tokens.subject(base(key).compact())).contains(SUBJECT);

    var rejected = Map.of(
        "HS384", base(key).signWith(key, Jwts.SIG.HS384).compact(),
        "HS512", base(key).signWith(key, Jwts.SIG.HS512).compact(),
        "other issuer", base(key).issuer("someone-else").compact(),
        "no issuer", base(key).issuer(null).compact(),
        "other audience", base(key).audience().single("another-service").compact(),
        "no expiry", base(key).expiration(null).compact(),
        "expired", base(key).expiration(Date.from(Instant.now().minusSeconds(1))).compact(),
        "unsigned", Jwts.builder().subject("7").claim("sid", "70").issuer("mmm").audience().add("mmm-api").and()
            .expiration(inAMinute).compact(),
        "non-numeric subject", base(key).subject("admin").compact(),
        "garbage", "not.a.jwt");
    rejected.forEach((label, token) -> assertThat(tokens.subject(token)).as(label).isEmpty());
    assertThat(tokens.subject(Jwts.builder().subject("7").claim("sid", "70").issuer("mmm").expiration(inAMinute)
        .signWith(key, Jwts.SIG.HS256).compact())).as("no audience").isEmpty();
  }

  private static AccessTokens.Checked check(AccessTokens tokens, String token) {
    var request = new MockHttpServletRequest();
    request.addHeader("Authorization", "Bearer " + token);
    return tokens.check(request);
  }

  /** Expired means that it was ours: for the log of security events, a forged one must not look harmless. */
  @Test
  void onlyAGenuineTokenIsCalledExpired() {
    String secret = randomBase64Url(48);
    var tokens = withSecret(secret);
    Date past = Date.from(Instant.now().minusSeconds(1));

    assertThat(check(tokens, base(keyOf(secret)).compact())).isEqualTo(SUBJECT);
    assertThat(check(tokens, base(keyOf(secret)).expiration(past).compact())).isEqualTo(AccessTokens.Refused.EXPIRED);
    assertThat(check(tokens, base(keyOf(randomBase64Url(48))).expiration(past).compact()))
        .isEqualTo(AccessTokens.Refused.INVALID);
    assertThat(check(tokens, Jwts.builder().subject("7").claim("sid", "70").issuer("mmm").audience().add("mmm-api").and()
        .expiration(past).compact())).as("unsigned").isEqualTo(AccessTokens.Refused.INVALID);
    assertThat(check(tokens, "a".repeat(AccessTokens.MAX_LENGTH + 1))).isEqualTo(AccessTokens.Refused.INVALID);
    assertThat(tokens.check(new MockHttpServletRequest())).isEqualTo(AccessTokens.Refused.NONE_SENT);
  }

  /** E.g. one from before there were sessions: nothing could end it. */
  @Test
  void aTokenWithoutASessionIsRefused() {
    String secret = randomBase64Url(48);
    var tokens = withSecret(secret);
    SecretKey key = keyOf(secret);

    assertThat(tokens.subject(base(key).compact())).as("control").contains(SUBJECT);
    assertThat(tokens.subject(base(key).claim("sid", null).compact())).as("none").isEmpty();
    assertThat(tokens.subject(base(key).claim("sid", "").compact())).as("empty").isEmpty();
    assertThat(tokens.subject(base(key).claim("sid", "x").compact())).as("not a number").isEmpty();
  }

  /** We issue no compressed tokens, so none is unpacked: a small one could grow to a very large one. */
  @Test
  void compressedTokensAreRefused() {
    String secret = randomBase64Url(48);
    var tokens = withSecret(secret);
    SecretKey key = keyOf(secret);

    assertThat(tokens.subject(base(key).compact())).as("not compressed").contains(SUBJECT);
    assertThat(tokens.subject(base(key).compressWith(Jwts.ZIP.DEF).compact())).as("DEF").isEmpty();
    assertThat(tokens.subject(base(key).compressWith(Jwts.ZIP.GZIP).compact())).as("GZIP").isEmpty();
  }

  /** Both tokens are genuine, so only the length can make the difference. */
  @Test
  void overlongTokensAreRefused() {
    String secret = randomBase64Url(48);
    var tokens = withSecret(secret);
    String longest = base(keyOf(secret)).claim("x", "a".repeat(600)).compact();
    String tooLong = base(keyOf(secret)).claim("x", "a".repeat(800)).compact();

    assertThat(longest.length()).isBetween(900, AccessTokens.MAX_LENGTH);
    assertThat(tokens.subject(longest)).contains(SUBJECT);
    assertThat(tooLong.length()).isGreaterThan(AccessTokens.MAX_LENGTH);
    assertThat(tokens.subject(tooLong)).isEmpty();
  }

  /** Our own tokens stay far below the limit, also with the largest possible id. */
  @Test
  void ourTokensAreMuchShorterThanTheLimit() {
    String token = withSecret(randomBase64Url(48))
        .create(Long.MAX_VALUE, Long.MAX_VALUE, Instant.now().plusSeconds(3600)).token();

    assertThat(token.length()).isLessThan(AccessTokens.MAX_LENGTH / 2);
  }

  /** Checked before every limit: an exception here would be an unlimited error 500 with a log entry. */
  @ParameterizedTest
  @ValueSource(strings = {"", " ", ".", "..", "...", "a.b.c", "é.ü.ß", "e30.e30.", "e30.e30.e30", "bnVsbA.bnVsbA.e30",
      "eyJhbGciOiJIUzI1NiJ9..", "eyJhbGciOiJub25lIn0.e30.", "eyJhbGciOiJIUzI1NiIsInppcCI6IkRFRiJ9.e30.e30",
      "eyJhbGciOiJkaXIiLCJlbmMiOiJBMjU2R0NNIn0..e30.e30.e30"})
  void nonsenseIsRefusedWithoutAnException(String token) {
    var tokens = withSecret(randomBase64Url(48));

    assertThat(tokens.subject(token)).isEmpty();
    String nested = Base64.getUrlEncoder().withoutPadding().encodeToString("[".repeat(700).getBytes(StandardCharsets.UTF_8));
    assertThat(tokens.subject(nested + "." + token)).isEmpty();
  }

  /** Valid JSON, but not what the parser expects there. It reads the header before it knows the signature. */
  @ParameterizedTest
  @ValueSource(strings = {"[]", "1", "{\"alg\":5}", "{\"alg\":\"HS256\",\"crit\":[1]}",
      "{\"alg\":\"HS256\",\"crit\":[null]}", "{\"alg\":\"x\",\"crit\":[null]}", // ClassCastException in jjwt 0.13.0
      "{\"alg\":\"HS256\",\"x5c\":[\"AA\"]}",
      "{\"alg\":\"HS256\",\"jwk\":{\"kty\":\"EC\",\"crv\":\"P-256\",\"x\":\"AA\",\"y\":\"AA\"}}"})
  void strangeHeadersAreRefusedWithoutAnException(String header) {
    String encoded = Base64.getUrlEncoder().withoutPadding().encodeToString(header.getBytes(StandardCharsets.UTF_8));

    assertThat(withSecret(randomBase64Url(48)).subject(encoded + ".e30.e30")).isEmpty();
  }

  /** Headers nobody thought of. The seed is fixed, so a failure can be repeated. */
  @Test
  void randomHeadersAreRefusedWithoutAnException() {
    var names = List.of("alg", "crit", "zip", "enc", "typ", "cty", "kid", "jku", "jwk", "x5u", "x5c", "x5t", "x5t#S256",
        "epk", "apu", "apv", "iv", "tag", "p2s", "p2c", "b64", "other");
    var values = List.of("null", "1", "-1.5", "true", "\"\"", "\"AA\"", "\"DEF\"", "[]", "[null]", "[1,null]",
        "[\"AA\",null]", "{}", "{\"a\":null}", "{\"kty\":\"EC\"}", "{\"kty\":\"oct\",\"k\":\"AA\"}");
    var random = new Random(103);
    var tokens = withSecret(randomBase64Url(48));

    for (int i = 0; i < 10_000; i++) {
      String fields = random.ints(random.nextInt(4), 0, names.size()).distinct()
          .mapToObj(name -> ",\"" + names.get(name) + "\":" + values.get(random.nextInt(values.size())))
          .collect(Collectors.joining());
      String header = "{\"alg\":\"HS256\"" + fields + "}";
      String encoded = Base64.getUrlEncoder().withoutPadding().encodeToString(header.getBytes(StandardCharsets.UTF_8));
      assertThatCode(() -> assertThat(tokens.subject(encoded + ".e30.e30")).isEmpty()).as(header)
          .doesNotThrowAnyException();
    }
  }

  /** Five parts are an encrypted token (JWE). We issue none, and nothing may be computed for one. */
  @Test
  void randomEncryptedTokensAreRefusedWithoutAnException() {
    var algorithms = List.of("dir", "A256KW", "A256GCMKW", "PBES2-HS256+A128KW", "RSA-OAEP-256", "ECDH-ES", "HS256", "none", "x");
    var fields = List.of("", ",\"p2c\":2147483647,\"p2s\":\"AAAAAAAAAAAAAAAAAAAAAA\"", ",\"iv\":\"AAAAAAAAAAAAAAAA\",\"tag\":\"AA\"",
        ",\"epk\":{\"kty\":\"EC\",\"crv\":\"P-256\",\"x\":\"AA\",\"y\":\"AA\"}", ",\"zip\":\"DEF\"", ",\"crit\":[null]");
    var random = new Random(103);
    var tokens = withSecret(randomBase64Url(48));

    for (int i = 0; i < 10_000; i++) {
      String header = "{\"alg\":\"" + algorithms.get(random.nextInt(algorithms.size())) + "\",\"enc\":\""
          + (random.nextBoolean() ? "A256GCM" : "A128CBC-HS256") + "\"" + fields.get(random.nextInt(fields.size())) + "}";
      String token = base64Url(header) + random.ints(4, 0, 40)
          .mapToObj(length -> {
            byte[] part = new byte[length];
            random.nextBytes(part);
            return "." + Base64.getUrlEncoder().withoutPadding().encodeToString(part);
          }).collect(Collectors.joining());
      assertThatCode(() -> assertThat(tokens.subject(token)).isEmpty()).as(header).doesNotThrowAnyException();
    }
  }

  /** Signed with our key, so the parser reads the claims: each one in turn is nested deeply instead of a value. */
  @Test
  void deeplyNestedClaimsAreRefusedWithoutAnException() throws Exception {
    String secret = randomBase64Url(48);
    var tokens = withSecret(secret);
    var claims = Map.of("sub", "\"7\"", "sid", "\"70\"", "iss", "\"mmm\"", "aud", "[\"mmm-api\"]", "exp", "4102444800");
    var random = new Random(103);

    assertThat(tokens.subject(signed(claims, secret))).as("control").contains(SUBJECT);
    for (String claim : claims.keySet()) {
      for (int i = 0; i < 200; i++) {
        int depth = 1 + random.nextInt(i % 2 == 0 ? 280 : 60);
        boolean array = i % 2 == 0;
        var changed = new HashMap<>(claims);
        changed.put(claim, (array ? "[" : "{\"a\":").repeat(depth) + claims.get(claim) + (array ? "]" : "}").repeat(depth));
        String token = signed(changed, secret);
        assertThat(token.length()).isLessThanOrEqualTo(AccessTokens.MAX_LENGTH);
        assertThatCode(() -> assertThat(tokens.subject(token)).isEmpty()).as(claim + " " + depth).doesNotThrowAnyException();
      }
    }
  }

  /** Written by hand: a JWT library would refuse to create such claims. */
  private static String signed(Map<String, String> claims, String secret) throws Exception {
    String content = base64Url("{\"alg\":\"HS256\"}") + "." + base64Url(claims.entrySet().stream()
        .map(claim -> "\"" + claim.getKey() + "\":" + claim.getValue()).collect(Collectors.joining(",", "{", "}")));
    Mac mac = Mac.getInstance("HmacSHA256");
    mac.init(keyOf(secret));
    byte[] signature = mac.doFinal(content.getBytes(StandardCharsets.US_ASCII));
    return content + "." + Base64.getUrlEncoder().withoutPadding().encodeToString(signature);
  }

  private static String base64Url(String text) {
    return Base64.getUrlEncoder().withoutPadding().encodeToString(text.getBytes(StandardCharsets.UTF_8));
  }

  @Test
  void aGenuineTokenWithOneChangedCharacterIsRefused() {
    String secret = "dGhlIHNlY3JldCBvZiB0aGUgdGVzdHMsIDMyIGJ5dGVzIQ==";
    var tokens = withSecret(secret);
    String genuine = base(keyOf(secret)).expiration(Date.from(Instant.parse("2100-01-01T00:00:00Z"))).compact();
    String characters = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_.";
    var random = new Random(103);

    assertThat(tokens.subject(genuine)).contains(SUBJECT);
    for (int i = 0; i < 10_000; i++) {
      var changed = new StringBuilder(genuine);
      changed.setCharAt(random.nextInt(genuine.length()), characters.charAt(random.nextInt(characters.length())));
      // The last character of the signature has two unused bits, so another one can mean the same bytes.
      if (tokens.subject(changed.toString()).isPresent()) {
        assertThat(decoded(changed.toString())).as(changed.toString()).isEqualTo(decoded(genuine));
      }
    }
  }

  /** Header, payload and signature, as text with one character per byte. */
  private static List<String> decoded(String token) {
    return Stream.of(token.split("\\."))
        .map(part -> new String(Base64.getUrlDecoder().decode(part), StandardCharsets.ISO_8859_1)).toList();
  }

  /** The lifetime limits what a stolen token is good for. Another one than the default, so it must be the setting. */
  @Test
  void aTokenIsValidForTheConfiguredTime() {
    String secret = randomBase64Url(48);
    var tokens = new AccessTokens(secret, "mmm", 600, Clock.systemUTC());
    Instant before = Instant.now();

    var token = create(tokens, 42);

    Instant after = Instant.now();
    assertThat(token.expiresAt()).isBetween(before.plusSeconds(600), after.plusSeconds(600));
    Instant signed = Jwts.parser().verifyWith(keyOf(secret)).build().parseSignedClaims(token.token()).getPayload()
        .getExpiration().toInstant();
    assertThat(signed).isEqualTo(token.expiresAt().truncatedTo(ChronoUnit.SECONDS)); // a JWT has whole seconds
  }

  /** Issued and checked with the clock of the application, or nothing about the end of a session could be tested. */
  @Test
  void aTokenEndsWithItsSessionAtTheLatest() {
    var clock = new MutableClock();
    var tokens = new AccessTokens(randomBase64Url(48), "mmm", 900, clock);
    Instant sessionEnd = clock.instant().plusSeconds(300);

    var token = tokens.create(42, 420, sessionEnd);

    assertThat(token.expiresAt()).isEqualTo(sessionEnd);
    clock.advance(Duration.ofSeconds(299));
    assertThat(tokens.subject(token.token())).isPresent();
    clock.advance(Duration.ofSeconds(2));
    assertThat(tokens.subject(token.token())).isEmpty();
  }

  @Test
  void onlyABearerHeaderIsRead() {
    var tokens = withSecret(randomBase64Url(48));
    String token = create(tokens, 42).token();

    assertThat(tokens.userIdOf(withHeaders("Bearer " + token))).contains(42L);
    assertThat(tokens.userIdOf(withHeaders())).isEmpty();
    assertThat(tokens.userIdOf(withHeaders("x"))).as("shorter than the prefix").isEmpty();
    assertThat(tokens.userIdOf(withHeaders("Basic " + token))).isEmpty();
    assertThat(tokens.userIdOf(withHeaders("Digest " + token))).as("as long as the prefix").isEmpty();
    assertThat(tokens.userIdOf(withHeaders(token))).isEmpty();
    assertThat(tokens.userIdOf(withHeaders("Bearer "))).isEmpty();
  }

  private static MockHttpServletRequest withHeaders(String... authorization) {
    var request = new MockHttpServletRequest();
    for (String value : authorization) {
      request.addHeader("Authorization", value);
    }
    return request;
  }

  /** A valid access token for {@code key}; tests change one property at a time. */
  private static io.jsonwebtoken.JwtBuilder base(SecretKey key) {
    return Jwts.builder().subject("7").claim("sid", "70").issuer("mmm").audience().add("mmm-api").and()
        .expiration(Date.from(Instant.now().plusSeconds(60)))
        .signWith(key, Jwts.SIG.HS256);
  }

  @Test
  void tokensSignedWithAnotherSecretAreRejected() {
    String token = create(withSecret(randomBase64Url(48)), 1).token();

    assertThat(withSecret(randomBase64Url(48)).subject(token)).isEmpty();
  }
}
