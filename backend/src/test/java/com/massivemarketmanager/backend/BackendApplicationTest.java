package com.massivemarketmanager.backend;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.boot.autoconfigure.AutoConfigurationImportSelector;
import org.springframework.boot.security.autoconfigure.SecurityAutoConfiguration;
import org.springframework.boot.security.autoconfigure.UserDetailsServiceAutoConfiguration;
import org.springframework.core.io.DefaultResourceLoader;
import org.springframework.core.type.AnnotationMetadata;
import org.springframework.mock.env.MockEnvironment;

/**
 * Asks Spring Boot which auto-configurations it would apply to {@link BackendApplication}, without
 * starting it: a start needs the database and Vault.
 */
class BackendApplicationTest {

  /** Otherwise every start creates a user "user" and writes its generated password to the log. */
  @Test
  void springBootAddsNoDefaultUser() {
    var selector = new AutoConfigurationImportSelector();
    selector.setBeanClassLoader(getClass().getClassLoader());
    selector.setBeanFactory(new DefaultListableBeanFactory());
    selector.setEnvironment(new MockEnvironment());
    selector.setResourceLoader(new DefaultResourceLoader());

    String[] applied = selector.selectImports(AnnotationMetadata.introspect(BackendApplication.class));

    assertThat(applied)
        .contains(SecurityAutoConfiguration.class.getName()) // the selection did run
        .doesNotContain(UserDetailsServiceAutoConfiguration.class.getName());
  }
}
