package com.massivemarketmanager.backend.limits;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.support.ResourcePropertySource;

class LimitPropsTest {

  /** The values production really uses: a typing error in the file must not lift a limit unnoticed. */
  @Test
  void theProductionValuesAreTheOnesDecidedOn() throws IOException {
    var environment = new StandardEnvironment();
    environment.getPropertySources().addLast(
        new ResourcePropertySource(new FileSystemResource("src/main/resources/application.properties")));

    assertThat(Binder.get(environment).bindOrCreate("app.limits", LimitProps.class)).isEqualTo(LimitProps.defaults());
    assertThat(LimitProps.defaults().allSignUps()).isEqualTo(new Rate(20, 20, Duration.ofDays(1)));
    assertThat(LimitProps.defaults().accountRequests()).isEqualTo(new Rate(300, 1200, Duration.ofMinutes(1)));
    assertThat(LimitProps.defaults().sessionRefresh()).isEqualTo(new Rate(20, 20, Duration.ofMinutes(1)));
    assertThat(LimitProps.defaults().accountRefresh()).isEqualTo(new Rate(120, 120, Duration.ofMinutes(1)));
    assertThat(LimitProps.defaults().deviceSignIn()).isEqualTo(new Rate(10, 5, Duration.ofMinutes(1)));
    assertThat(LimitProps.defaults().accountSignIn()).isEqualTo(new Rate(40, 20, Duration.ofMinutes(1)));
    assertThat(LimitProps.defaults().deviceAttempts()).isEqualTo(20);
  }

  @Test
  void valuesThatMakeNoSenseStopTheStart() {
    assertThatThrownBy(() -> new Rate(0, 1, Duration.ofMinutes(1))).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> new LimitProps(null, null, null, null, null, null, null, null, null, null, null, null, null,
        5, List.of(Duration.ofHours(72)), null, null)).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> new LimitProps(null, null, null, null, null, null, null, null, null, null, null, null, null,
        null, null, null, 0)).isInstanceOf(IllegalArgumentException.class);
  }
}
