package io.github.ip888.docpipeline.notify;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import org.junit.jupiter.api.Test;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSenderImpl;

class EmailNotifierTest {
    @Test
    void dryRunDoesNotTouchMailSender() {
        var sender = mock(JavaMailSenderImpl.class);
        var notifier = new EmailNotifier(sender, "demo@example.invalid", "sink@example.invalid", false);
        assertFalse(notifier.send("synthetic invoice"));
        verifyNoInteractions(sender);
    }

    @Test
    void enabledNonLocalSinkFailsBeforeSending() {
        var sender = mock(JavaMailSenderImpl.class);
        when(sender.getHost()).thenReturn("smtp.example.invalid");
        when(sender.getPort()).thenReturn(1025);
        var notifier = new EmailNotifier(sender, "demo@example.invalid", "sink@example.invalid", true);
        assertThrows(IllegalStateException.class, () -> notifier.send("synthetic invoice"));
        verify(sender, never()).send(any(SimpleMailMessage.class));
    }

    @Test
    void explicitLocalSinkUsesOnlyMockTransport() {
        var sender = mock(JavaMailSenderImpl.class);
        when(sender.getHost()).thenReturn("127.0.0.1");
        when(sender.getPort()).thenReturn(1025);
        var notifier = new EmailNotifier(sender, "demo@example.invalid", "sink@example.invalid", true);
        assertTrue(notifier.send("Subject: Test\n\nsynthetic invoice"));
        verify(sender).send(any(SimpleMailMessage.class));
    }
}
