package com.example;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;
import java.util.stream.Collectors;

import org.springframework.stereotype.Component;

import jakarta.mail.Address;
import jakarta.mail.BodyPart;
import jakarta.mail.Message;
import jakarta.mail.MessagingException;
import jakarta.mail.Multipart;
import jakarta.mail.Session;
import jakarta.mail.internet.MimeMessage;

@Component
public class EmailDocumentParser {

    private final ExcelDocumentParser excelDocumentParser;
    private final PdfDocumentParser pdfDocumentParser;

    public EmailDocumentParser(ExcelDocumentParser excelDocumentParser, PdfDocumentParser pdfDocumentParser) {
        this.excelDocumentParser = excelDocumentParser;
        this.pdfDocumentParser = pdfDocumentParser;
    }

    @SuppressWarnings("null")
    public List<DocumentRecord> parseEmailDocument(
            InputStream input,
            String sourceName) throws IOException, MessagingException {
        // Implementation goes here

        MimeMessage message = new MimeMessage(Session.getInstance(new Properties()), input);
        Address[] fromAddresses = message.getFrom();
        Address[] toAddresses = message.getRecipients(MimeMessage.RecipientType.TO);
        String subject = message.getSubject();
        Map<String, String> metadata = new HashMap<>();
        metadata.put("subject", subject == null ? "" : subject);
        metadata.put("from", fromAddresses == null ? ""
                : Arrays.stream(fromAddresses).map(Address::toString).collect(Collectors.joining(", ")));
        metadata.put("to", toAddresses == null ? ""
                : Arrays.stream(toAddresses).map(Address::toString).collect(Collectors.joining(", ")));

        List<Attachment> attachments = new ArrayList<>();
        String body = extractBody(message.getContent(), attachments);

        DocumentRecord record = new DocumentRecord(UUID.randomUUID().toString(),
                "EMAIL",
                sourceName,
                metadata.get("subject"),
                body,
                metadata);

        List<DocumentRecord> records = new ArrayList<>();
        records.add(record);
        for (Attachment attachment : attachments) {
            records.addAll(parseAttachment(attachment));
        }
        return records;
        // Optionally, you can also return attachments if needed
    }

    private List<DocumentRecord> parseAttachment(Attachment attachment) throws IOException {
        // Implementation for parsing an attachment into DocumentRecord(s) goes here
        if (attachment.fileName() == null) {
            return List.of(new DocumentRecord(
                    UUID.randomUUID().toString(),
                    "ATTACHMENT",
                    "attachment",
                    "attachment",
                    "",
                    Map.of("contentType", attachment.contentType())));
        }
        String lowerFileName = attachment.fileName().toLowerCase();
        if (lowerFileName.endsWith(".xlsx")) {
            try (InputStream contentInput = new ByteArrayInputStream(attachment.content())) {
                return excelDocumentParser.parseExcelDocumentToRecords(contentInput, attachment.fileName());
            }
        } else if (lowerFileName.endsWith(".pdf")) {
            try (InputStream contentInput = new ByteArrayInputStream(attachment.content())) {
                return pdfDocumentParser.parsePdfDocumentToRecords(contentInput, attachment.fileName());
            }
        } else {
            return List.of(new DocumentRecord(
                    UUID.randomUUID().toString(),
                    "ATTACHMENT",
                    attachment.fileName(),
                    attachment.fileName(),
                    "",
                    Map.of("contentType", attachment.contentType())));
        }
    }

    private String extractBody(Object content, List<Attachment> attachments) throws IOException, MessagingException {
        if (content instanceof String text) {
            return text;
        }
        if (content instanceof Multipart multipart) {
            if (multipart.getContentType() != null
                    && multipart.getContentType().toLowerCase().startsWith("multipart/alternative")) {
                return extractAlternativeBody(multipart, attachments);
            }

            StringBuilder bodyBuilder = new StringBuilder();
            for (int i = 0; i < multipart.getCount(); i++) {
                BodyPart bodyPart = multipart.getBodyPart(i);
                if (isAttachmentPart(bodyPart)) {
                    byte[] bytes;
                    try (InputStream is = bodyPart.getInputStream()) {
                        bytes = is.readAllBytes();
                    }
                    attachments.add(new Attachment(bodyPart.getFileName(), bodyPart.getContentType(),
                            bytes));
                } else {
                    String partBody = extractBody(bodyPart.getContent(), attachments);
                    if (!partBody.isBlank()) {
                        if (bodyBuilder.length() > 0) {
                            bodyBuilder.append("\n");
                        }
                        bodyBuilder.append(partBody);
                    }
                }
            }
            return bodyBuilder.toString();
        }
        return "";
    }

    private String extractAlternativeBody(Multipart multipart, List<Attachment> attachments)
            throws IOException, MessagingException {
        String fallback = "";
        for (int i = 0; i < multipart.getCount(); i++) {
            BodyPart part = multipart.getBodyPart(i);
            if (isAttachmentPart(part)) {
                continue;
            }
            if (part.isMimeType("text/plain")) {
                return extractBody(part.getContent(), attachments);
            }
            if (fallback.isBlank()) {
                fallback = extractBody(part.getContent(), attachments);
            }
        }
        return fallback;
    }

    private boolean isAttachmentPart(BodyPart part) throws MessagingException {
        return (part.getDisposition() != null && part.getDisposition().equalsIgnoreCase(Message.ATTACHMENT))
                || part.getFileName() != null;
    }

    private record Attachment(String fileName, String contentType, byte[] content) {
    }
}
