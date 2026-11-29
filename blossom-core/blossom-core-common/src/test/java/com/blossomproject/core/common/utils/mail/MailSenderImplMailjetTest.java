package com.blossomproject.core.common.utils.mail;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

import com.mailjet.client.MailjetClient;
import com.mailjet.client.errors.MailjetException;
import com.mailjet.client.transactional.Attachment;
import com.mailjet.client.transactional.SendEmailsRequest;
import com.mailjet.client.transactional.response.EmailResult;
import com.mailjet.client.transactional.response.MessageResult;
import com.mailjet.client.transactional.response.SendEmailError;
import com.mailjet.client.transactional.response.SendEmailsResponse;
import com.mailjet.client.transactional.response.SentMessageStatus;
import freemarker.cache.StringTemplateLoader;
import freemarker.template.Configuration;
import jakarta.mail.internet.InternetAddress;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileNotFoundException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.support.StaticMessageSource;
import org.springframework.mail.MailPreparationException;
import org.springframework.mail.MailSendException;
import org.springframework.mail.javamail.JavaMailSender;

/**
 * The sending through Mailjet: a message Mailjet refuses, or an attachment that cannot be read, is an error, logged and
 * thrown, never a silent success
 */
class MailSenderImplMailjetTest {

  /**
   * Answers what the test sets instead of calling Mailjet, and keeps the requests
   */
  private static class Answering extends MailSenderImpl {

    SendEmailsResponse response;
    MailjetException failure;
    final List<SendEmailsRequest> requests = new ArrayList<>();

    Answering(Configuration configuration, StaticMessageSource messages) throws Exception {
      super(mock(JavaMailSender.class), configuration, messages, "http://localhost", Locale.FRANCE,
        new MailFilterImpl(Set.of()), new AsyncMailSenderImpl(), new InternetAddress("cabinet@test.fr"), Set.of(),
        mock(MailjetClient.class), true);
    }

    @Override
    SendEmailsResponse post(SendEmailsRequest request) throws MailjetException {
      requests.add(request);
      if (failure != null) {
        throw failure;
      }
      return response;
    }
  }

  private Answering sender;

  @BeforeEach
  void setUp() throws Exception {
    Configuration configuration = new Configuration(Configuration.VERSION_2_3_32);
    StringTemplateLoader templates = new StringTemplateLoader();
    templates.putTemplate("mail/test.ftl", "<p>Bonjour ${name}</p>");
    configuration.setTemplateLoader(templates);
    StaticMessageSource messages = new StaticMessageSource();
    messages.addMessage("test.subject", Locale.FRANCE, "Vos documents");
    sender = new Answering(configuration, messages);
  }

  private static SendEmailsResponse response(SentMessageStatus status, SendEmailError... errors) {
    MessageResult message = new MessageResult();
    message.setStatus(status);
    message.setErrors(errors.length == 0 ? null : errors);
    EmailResult to = new EmailResult();
    to.setEmail("patient@test.fr");
    to.setMessageID(42L);
    message.setTo(List.of(to));
    SendEmailsResponse response = new SendEmailsResponse();
    response.setMessages(new MessageResult[]{message});
    return response;
  }

  private BlossomMailBuilder mail() throws Exception {
    return sender.builder().htmlTemplate("test").addContext("name", "Anna").mailSubject("test.subject")
      .addTo("patient@test.fr");
  }

  @Test
  void accepted() throws Exception {
    sender.response = response(SentMessageStatus.SUCCESS);

    mail().addAttachment("consentement.pdf", () -> new ByteArrayInputStream("%PDF".getBytes()), "application/pdf")
      .build().send();

    assertThat(sender.requests).hasSize(1);
  }

  @Test
  void refusedByMailjet() {
    SendEmailError error = new SendEmailError();
    error.setErrorCode("mj-0012");
    error.setErrorMessage("Empty string not allowed");
    error.setErrorRelatedTo(new String[]{"Attachments[0].Base64Content"});
    sender.response = response(SentMessageStatus.ERROR, error);

    assertThatThrownBy(() -> mail().build().send()).isInstanceOf(MailSendException.class)
      .hasMessageContaining("mj-0012").hasMessageContaining("Attachments[0].Base64Content");
  }

  @Test
  void mailjetUnreachable() {
    sender.failure = new MailjetException("Connection refused");

    assertThatThrownBy(() -> mail().build().send()).isInstanceOf(MailSendException.class)
      .hasMessageContaining("Connection refused");
  }

  @Test
  void unreadableOrEmptyAttachmentIsNeverSent() {
    sender.response = response(SentMessageStatus.SUCCESS);

    assertThatThrownBy(() -> mail().addAttachment("perdu.pdf", () -> {
      throw new FileNotFoundException("Permission denied");
    }, "application/pdf").build().send()).isInstanceOf(MailPreparationException.class).hasMessageContaining("perdu.pdf");
    assertThatThrownBy(() -> mail().addAttachment("vide.pdf", () -> new ByteArrayInputStream(new byte[0]),
      "application/pdf").build().send()).isInstanceOf(MailPreparationException.class).hasMessageContaining("vide.pdf");
    assertThat(sender.requests).isEmpty();
  }

  @Test
  void fileAttachmentCarriesTheFile() throws Exception {
    File pdf = Files.createTempFile("commande", ".pdf").toFile();
    pdf.deleteOnExit();
    Files.writeString(pdf.toPath(), "%PDF commande");

    Attachment attachment = sender.convertAttachment(new FileMailAttachment(pdf));

    assertThat(attachment.getFilename()).isEqualTo(pdf.getName());
    assertThat(attachment.getContentType()).isEqualTo("application/pdf");
    assertThat(new String(Base64.getDecoder().decode(attachment.getBase64Content()), StandardCharsets.UTF_8))
      .isEqualTo("%PDF commande");
  }

  @Test
  void errorsOfTheResponse() {
    assertThat(MailSenderImpl.errors(response(SentMessageStatus.SUCCESS))).isNull();
    assertThat(MailSenderImpl.errors(new SendEmailsResponse())).isEqualTo("réponse vide");
  }
}
