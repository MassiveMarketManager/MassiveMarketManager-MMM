package com.massivemarketmanager.backend.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.massivemarketmanager.backend.config.AppProps;
import jakarta.mail.Session;
import jakarta.mail.internet.MimeMessage;
import java.util.Properties;
import org.junit.jupiter.api.Test;
import org.springframework.mail.javamail.JavaMailSender;

class InvitationMailTest {

  /** The token is in the fragment, which browsers never send to a server; the time is the real one. */
  @Test
  void theInvitationHasTheLinkAndSaysHowLongItIsValid() throws Exception {
    var sender = mock(JavaMailSender.class);
    var message = new MimeMessage(Session.getInstance(new Properties()));
    when(sender.createMimeMessage()).thenReturn(message);
    var mail = new MailService(sender, new AppProps("https://mmm.example", new AppProps.Mail("no-reply@mmm.example")));

    mail.sendInvitation("alice@example.com", "the-token");

    verify(sender).send(message);
    assertThat(message.getAllRecipients()).extracting(Object::toString).containsExactly("alice@example.com");
    assertThat(message.getContent().toString()).contains("https://mmm.example/auth/verify#token=the-token")
        .contains("valid for " + VerificationService.lifetime(TokenPurpose.INVITATION).toHours() + " hours");
  }
}
