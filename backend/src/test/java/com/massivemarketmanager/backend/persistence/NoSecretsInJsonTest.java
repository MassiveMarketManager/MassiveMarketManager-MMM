package com.massivemarketmanager.backend.persistence;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.massivemarketmanager.backend.auth.AuthMail;
import com.massivemarketmanager.backend.auth.EmailVerificationToken;
import com.massivemarketmanager.backend.auth.RefreshToken;
import com.massivemarketmanager.backend.balance.Balance;
import com.massivemarketmanager.backend.user.User;
import jakarta.persistence.Embeddable;
import jakarta.persistence.Entity;
import jakarta.persistence.MappedSuperclass;
import java.math.BigDecimal;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.AnnotatedBeanDefinition;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.jackson.autoconfigure.JacksonAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider;
import org.springframework.core.type.filter.AnnotationTypeFilter;
import org.springframework.util.ClassUtils;
import tools.jackson.databind.json.JsonMapper;

/** Secrets of an entity never get into JSON, whatever code serializes it (#221). */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE, classes = JacksonAutoConfiguration.class)
class NoSecretsInJsonTest {

  private static final User USER = User.builder().id(1L).email("alice@example.com")
      .passwordHash("the-password-hash").encPrivateWallet("the-private-wallet").build();

  @Autowired JsonMapper json;

  @Test
  void aUser() {
    assertThat(json.writeValueAsString(USER)).contains("alice@example.com")
        .doesNotContain("the-password-hash").doesNotContain("the-private-wallet");
  }

  @Test
  void aUserInsideABalance() {
    var balance = Balance.builder().tokenName("ETH").tokenBalance(BigDecimal.ONE).user(USER).build();

    assertThat(json.writeValueAsString(balance)).contains("alice@example.com")
        .doesNotContain("the-password-hash").doesNotContain("the-private-wallet");
  }

  @Test
  void aRefreshToken() {
    var token = RefreshToken.builder().id(7L).tokenHash("the-token-hash").build();

    assertThat(json.writeValueAsString(token)).contains("\"id\":7").doesNotContain("the-token-hash");
  }

  @Test
  void aVerificationTokenInsideAMail() {
    var token = EmailVerificationToken.builder().id(7L).tokenHash("the-token-hash").build();
    var mail = AuthMail.builder().token(token).build();

    assertThat(json.writeValueAsString(mail)).contains("\"id\":7").doesNotContain("the-token-hash");
  }

  /** For fields added later. Only the name is checked: a secret with another name is not noticed. */
  @Test
  void entityFieldsNamedLikeASecretAreExcluded() {
    var scanner = new ClassPathScanningCandidateComponentProvider(false) {
      @Override
      protected boolean isCandidateComponent(AnnotatedBeanDefinition definition) {
        return true; // the default skips abstract entities
      }
    };
    List.of(Entity.class, Embeddable.class, MappedSuperclass.class)
        .forEach(type -> scanner.addIncludeFilter(new AnnotationTypeFilter(type)));

    var secrets = scanner.findCandidateComponents("com.massivemarketmanager.backend").stream()
        .flatMap(entity -> Stream.of(ClassUtils.resolveClassName(entity.getBeanClassName(), null).getDeclaredFields()))
        .filter(field -> field.getName() // txHash is public
            .matches("(?i).*(secret|private|mnemonic|seed|apikey|credential).*|.*password|.*(?<!tx)hash"))
        .toList();

    assertThat(secrets).extracting(field -> field.getDeclaringClass().getSimpleName() + "." + field.getName())
        .contains("User.passwordHash", "User.encPrivateWallet", "RefreshToken.tokenHash", "EmailVerificationToken.tokenHash");
    assertThat(secrets).allMatch(field -> field.isAnnotationPresent(JsonIgnore.class), "has @JsonIgnore");
  }
}
