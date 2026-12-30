package io.github.ip888.docpipeline.notify;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.mail.MailException;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.mail.javamail.JavaMailSenderImpl;
import org.springframework.stereotype.Service;

@Service
public class EmailNotifier {

    private static final Logger log = LoggerFactory.getLogger(EmailNotifier.class);

    private final JavaMailSender mailSender;
    private final String from;
    private final String to;
    private final boolean testSinkEnabled;

    public EmailNotifier(JavaMailSender mailSender,
            @Value("${pipeline.notification.from}") String from,
            @Value("${pipeline.notification.to}") String to,
            @Value("${pipeline.notification.test-sink-enabled:false}") boolean testSinkEnabled) {
        this.mailSender = mailSender;
        this.from = from;
        this.to = to;
        this.testSinkEnabled = testSinkEnabled;
    }

    public boolean send(String draft) {
        // A completed analysis is not a delivery receipt. Default to no SMTP.
        if (!testSinkEnabled) {
            log.info("Notification withheld (dry run)");
            return false;
        }
        // Explicit demo opt-in is restricted to a local Mailpit-compatible endpoint.
        if (!(mailSender instanceof JavaMailSenderImpl local)
                || !("localhost".equalsIgnoreCase(local.getHost()) || "127.0.0.1".equals(local.getHost()))
                || local.getPort() != 1025) {
            throw new IllegalStateException("Only a local SMTP test sink on port 1025 is supported");
        }
        String subject = "Document pipeline report";
        String body = draft.strip();
        if (body.startsWith("Subject:")) {
            int newline = body.indexOf('\n');
            subject = (newline < 0 ? body : body.substring(0, newline)).substring("Subject:".length()).strip();
            body = newline < 0 ? "" : body.substring(newline + 1).strip();
        }

        SimpleMailMessage message = new SimpleMailMessage();
        message.setFrom(from);
        message.setTo(to);
        message.setSubject(subject);
        message.setText(body);
        try {
            mailSender.send(message);
            return true;
        } catch (MailException e) {
            log.warn("Email notification failed", e);
            return false;
        }
    }
}
