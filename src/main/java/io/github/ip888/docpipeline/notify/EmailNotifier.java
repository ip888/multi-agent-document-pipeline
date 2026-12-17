package io.github.ip888.docpipeline.notify;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.mail.MailException;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.stereotype.Service;

@Service
public class EmailNotifier {

    private static final Logger log = LoggerFactory.getLogger(EmailNotifier.class);

    private final JavaMailSender mailSender;
    private final String from;
    private final String to;

    public EmailNotifier(JavaMailSender mailSender,
            @Value("${pipeline.notification.from}") String from,
            @Value("${pipeline.notification.to}") String to) {
        this.mailSender = mailSender;
        this.from = from;
        this.to = to;
    }

    public boolean send(String draft) {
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
