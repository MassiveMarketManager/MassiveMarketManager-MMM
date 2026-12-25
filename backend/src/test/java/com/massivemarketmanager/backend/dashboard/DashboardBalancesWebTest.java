package com.massivemarketmanager.backend.dashboard;

import static org.assertj.core.api.Assertions.assertThat;

import com.massivemarketmanager.backend.BackendApplication;
import com.massivemarketmanager.backend.balance.Balance;
import com.massivemarketmanager.backend.exception.GlobalExceptionHandler;
import com.massivemarketmanager.backend.user.CurrentUserService;
import com.massivemarketmanager.backend.user.User;
import com.massivemarketmanager.backend.user.UserRepository;
import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.autoconfigure.context.PropertyPlaceholderAutoConfiguration;
import org.springframework.boot.data.jpa.autoconfigure.DataJpaRepositoriesAutoConfiguration;
import org.springframework.boot.hibernate.autoconfigure.HibernateJpaAutoConfiguration;
import org.springframework.boot.http.converter.autoconfigure.HttpMessageConvertersAutoConfiguration;
import org.springframework.boot.jackson.autoconfigure.JacksonAutoConfiguration;
import org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration;
import org.springframework.boot.persistence.autoconfigure.EntityScan;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.tomcat.autoconfigure.servlet.TomcatServletWebServerAutoConfiguration;
import org.springframework.boot.transaction.autoconfigure.TransactionAutoConfiguration;
import org.springframework.boot.webmvc.autoconfigure.DispatcherServletAutoConfiguration;
import org.springframework.boot.webmvc.autoconfigure.WebMvcAutoConfiguration;
import org.springframework.boot.webmvc.autoconfigure.error.ErrorMvcAutoConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.test.context.TestPropertySource;

/**
 * What a client receives from /api/dashboard/balances (#221). A real Tomcat, database session and
 * application.properties: writing the answer fails (#35), but what was written before is sent.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, classes = DashboardBalancesWebTest.App.class)
@TestPropertySource(
    locations = "file:src/main/resources/application.properties",
    properties = {"spring.datasource.url=jdbc:h2:mem:${random.uuid};IGNORE_UNKNOWN_SETTINGS=TRUE",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "spring.jpa.properties.hibernate.dialect=org.hibernate.dialect.H2Dialect"})
class DashboardBalancesWebTest {

  @Configuration
  @ImportAutoConfiguration({PropertyPlaceholderAutoConfiguration.class, JacksonAutoConfiguration.class,
      HttpMessageConvertersAutoConfiguration.class, TomcatServletWebServerAutoConfiguration.class,
      DispatcherServletAutoConfiguration.class, WebMvcAutoConfiguration.class, ErrorMvcAutoConfiguration.class,
      DataSourceAutoConfiguration.class, HibernateJpaAutoConfiguration.class,
      DataJpaRepositoriesAutoConfiguration.class, TransactionAutoConfiguration.class})
  @EntityScan(basePackageClasses = BackendApplication.class)
  @EnableJpaRepositories(basePackageClasses = BackendApplication.class)
  @Import({DashboardController.class, DashboardService.class, GlobalExceptionHandler.class})
  static class App {
    /** Signed in as the only user there is. */
    @Bean
    CurrentUserService currentUserService(UserRepository users) {
      return new CurrentUserService(users, null) {
        @Override
        public Long getCurrentUserId() {
          return users.findAll().getFirst().getId();
        }
      };
    }
  }

  @LocalServerPort int port;
  @Autowired UserRepository users;

  @Test
  void theAnswerContainsNoPasswordHash() throws Exception {
    var user = User.builder().email("alice@example.com").passwordHash("the-password-hash").build();
    user.getBalances().add(Balance.builder().tokenName("ETH").tokenBalance(BigDecimal.ONE).user(user).build());
    users.save(user);

    try (var client = HttpClient.newHttpClient()) {
      var balances = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/dashboard/balances"))
          .timeout(Duration.ofSeconds(9)).build();
      var answer = client.send(balances, HttpResponse.BodyHandlers.ofString());
      assertThat(answer.body()).contains("ETH", "alice@example.com").doesNotContain("the-password-hash");
    }
  }
}
