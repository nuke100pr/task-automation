package com.tap.actions.handlers;

import com.tap.actions.ActionException;
import com.tap.actions.ActionHandler;
import com.tap.config.AppProperties;
import jakarta.mail.MessagingException;
import jakarta.mail.internet.AddressException;
import jakarta.mail.internet.InternetAddress;
import jakarta.mail.internet.MimeMessage;
import org.springframework.mail.MailAuthenticationException;
import org.springframework.mail.MailException;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.mail.javamail.MimeMessageHelper;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Sends a plain-text email over SMTP. SMTP has no idempotency mechanism, so a crash after the
 * server accepted the message but before the result was recorded can send it twice. The
 * Message-ID is derived from the action execution id so receiving systems can spot duplicates.
 */
@Component
public class EmailActionHandler implements ActionHandler {

    private static final int MAX_RECIPIENTS = 10;
    private static final int MAX_BODY = 100_000;

    private final JavaMailSender mail;
    private final String from;

    public EmailActionHandler(JavaMailSender mail, AppProperties props) {
        this.mail = mail;
        this.from = props.mail().from();
    }

    @Override
    public String type() {
        return "EMAIL";
    }

    @Override
    public List<String> validate(Map<String, Object> config) {
        List<String> errors = new ArrayList<>();
        if (isBlank(ActionHandler.string(config, "to"))) {
            errors.add("'to' is required");
        }
        if (isBlank(ActionHandler.string(config, "subject"))) {
            errors.add("'subject' is required");
        }
        if (ActionHandler.string(config, "body") == null) {
            errors.add("'body' is required");
        }
        return errors;
    }

    @Override
    public Map<String, Object> execute(Invocation inv) {
        InternetAddress[] to = parseRecipients(inv.config().get("to"));
        String subject = oneLine(ActionHandler.string(inv.config(), "subject"));
        String body = ActionHandler.string(inv.config(), "body");
        if (body != null && body.length() > MAX_BODY) {
            throw ActionException.permanent("Email body is larger than " + MAX_BODY + " characters");
        }
        String messageId = "<" + inv.actionExecutionId() + "@tap.automation>";
        try {
            MimeMessage message = mail.createMimeMessage();
            MimeMessageHelper helper = new MimeMessageHelper(message, StandardCharsets.UTF_8.name());
            helper.setFrom(from);
            helper.setTo(to);
            helper.setSubject(subject);
            helper.setText(body == null ? "" : body, false);
            // JavaMailSenderImpl keeps a Message-ID that is already set when it saves the message.
            message.setHeader("Message-ID", messageId);
            mail.send(message);
        } catch (MailAuthenticationException e) {
            throw ActionException.permanent("SMTP authentication failed; check the mail server settings");
        } catch (MailException e) {
            throw new ActionException(ActionException.Category.RETRYABLE, "Mail server error: " + e.getMessage(), e);
        } catch (MessagingException e) {
            throw ActionException.permanent("Could not build the email: " + e.getMessage());
        }
        return Map.of("messageId", messageId, "recipients", to.length);
    }

    private static InternetAddress[] parseRecipients(Object raw) {
        List<String> parts = new ArrayList<>();
        if (raw instanceof List<?> list) {
            list.forEach(o -> parts.add(String.valueOf(o)));
        } else if (raw != null) {
            for (String p : String.valueOf(raw).split("[,;]")) {
                parts.add(p);
            }
        }
        List<InternetAddress> out = new ArrayList<>();
        for (String p : parts) {
            if (p.isBlank()) {
                continue;
            }
            try {
                InternetAddress a = new InternetAddress(p.trim(), true);
                out.add(a);
            } catch (AddressException e) {
                throw ActionException.permanent("Invalid recipient address: " + p.trim());
            }
        }
        if (out.isEmpty()) {
            throw ActionException.permanent("No recipient address (did the trigger payload contain it?)");
        }
        if (out.size() > MAX_RECIPIENTS) {
            throw ActionException.permanent("At most " + MAX_RECIPIENTS + " recipients are allowed");
        }
        return out.toArray(InternetAddress[]::new);
    }

    private static String oneLine(String s) {
        return s == null ? "" : s.replaceAll("[\\r\\n]+", " ").trim();
    }

    private static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }
}
