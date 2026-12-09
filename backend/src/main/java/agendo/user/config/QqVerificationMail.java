package agendo.user.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSenderImpl;
import org.springframework.stereotype.Component;

@Component
class QqVerificationMail {
    private final String address;
    private final JavaMailSenderImpl sender;

    QqVerificationMail(@Value("${AGENDO_QQ_SMTP_ADDRESS:}") String address,
                       @Value("${AGENDO_QQ_SMTP_AUTH_CODE:}") String authorizationCode) {
        this.address = address.strip();
        if (this.address.isBlank() || authorizationCode.isBlank()) {
            this.sender = null;
            return;
        }
        this.sender = new JavaMailSenderImpl();
        sender.setHost("smtp.qq.com");
        sender.setPort(465);
        sender.setUsername(this.address);
        sender.setPassword(authorizationCode.strip());
        sender.setDefaultEncoding("UTF-8");
        var options = sender.getJavaMailProperties();
        options.setProperty("mail.smtp.auth", "true");
        options.setProperty("mail.smtp.ssl.enable", "true");
        options.setProperty("mail.smtp.ssl.checkserveridentity", "true");
        options.setProperty("mail.smtp.connectiontimeout", "5000");
        options.setProperty("mail.smtp.timeout", "8000");
        options.setProperty("mail.smtp.writetimeout", "8000");
    }

    boolean available() {
        return sender != null;
    }

    void send(String contact, String purpose, String code) {
        String action = switch (purpose) {
            case "REGISTER" -> "注册账号";
            case "RESET" -> "重置密码";
            case "BIND" -> "绑定邮箱";
            default -> throw new IllegalArgumentException("Unsupported verification purpose");
        };
        var message = new SimpleMailMessage();
        message.setFrom(address);
        message.setTo(contact);
        message.setSubject("AgenDo " + action + "验证码");
        message.setText("你的" + action + "验证码是 " + code + "，10 分钟内有效。请勿将验证码告诉他人。");
        sender.send(message);
    }
}
