package com.massivemarketmanager.backend.auth;

import com.massivemarketmanager.backend.BackendApplication;
import com.massivemarketmanager.backend.config.TimeConfig;
import java.util.function.Function;
import java.util.stream.Stream;
import org.springframework.boot.Banner;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.data.jpa.autoconfigure.DataJpaRepositoriesAutoConfiguration;
import org.springframework.boot.hibernate.autoconfigure.HibernateJpaAutoConfiguration;
import org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration;
import org.springframework.boot.persistence.autoconfigure.EntityScan;
import org.springframework.boot.transaction.autoconfigure.TransactionAutoConfiguration;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Import;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;

/**
 * The Spring context of the invitation command: the database and what {@link InvitationService} needs,
 * listed one by one. No web server, no scheduled jobs, no mail, and none of their secrets.
 *
 * <p>Not a {@code @Configuration}: the component scan of the web application would find it.
 */
@ImportAutoConfiguration({DataSourceAutoConfiguration.class, HibernateJpaAutoConfiguration.class,
    DataJpaRepositoriesAutoConfiguration.class, TransactionAutoConfiguration.class})
@EntityScan(basePackageClasses = BackendApplication.class)
@EnableJpaRepositories(basePackageClasses = BackendApplication.class)
@Import({TimeConfig.class, AuthMailOutbox.class, InvitationService.class})
class InvitationContext {

  /**
   * Runs the work and closes the context. Fails if the database cannot be reached or its schema does
   * not fit.
   *
   * @param settings e.g. {@code --name=value}; for tests, the command itself passes none
   */
  static InvitationService.Outcome run(Function<InvitationService, InvitationService.Outcome> work,
      String... settings) {
    try (var context = start(settings)) {
      return work.apply(context.getBean(InvitationService.class));
    }
  }

  static ConfigurableApplicationContext start(String... settings) {
    var app = new SpringApplication(InvitationContext.class);
    app.setWebApplicationType(WebApplicationType.NONE);
    app.setBannerMode(Banner.Mode.OFF);
    // invitations.properties instead of application.properties, which needs Vault and every secret.
    return app.run(Stream.concat(Stream.of("--spring.config.name=invitations"), Stream.of(settings))
        .toArray(String[]::new));
  }
}
