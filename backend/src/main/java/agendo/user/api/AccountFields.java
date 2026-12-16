package agendo.user.api;

import java.util.Locale;
import java.util.regex.Pattern;

public final class AccountFields {
    private static final Pattern EMAIL = Pattern.compile(
            "[A-Za-z0-9!#$%&'*+/=?^_`{|}~-]+(?:\\.[A-Za-z0-9!#$%&'*+/=?^_`{|}~-]+)*"
            + "@[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?"
            + "(?:\\.[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?)+");

    private AccountFields() {}

    public static String username(String value) {
        if (value == null) return null;
        String name = value.replaceAll("^ +| +$", "");
        return !length(name, 1, 80) || name.chars().anyMatch(c -> c < 32 || c == 127) ? null : name;
    }

    public static String email(String value) {
        if (value == null) return null;
        String email = value.strip().toLowerCase(Locale.ROOT);
        return email.length() <= 254 && email.indexOf('@') <= 64 && EMAIL.matcher(email).matches() ? email : null;
    }

    public static String phone(String value) {
        if (value == null) return null;
        String phone = value.strip();
        if (phone.startsWith("+86")) phone = phone.substring(3).stripLeading();
        return phone.matches("1[3-9][0-9]{9}") ? "+86" + phone : null;
    }

    public static boolean length(String value, int minimum, int maximum) {
        if (value == null) return false;
        int points = value.codePointCount(0, value.length());
        return points >= minimum && points <= maximum;
    }

    public static boolean newPassword(String value) {
        return length(value, 8, 128)
                && value.chars().anyMatch(c -> c >= 'A' && c <= 'Z' || c >= 'a' && c <= 'z')
                && value.chars().anyMatch(c -> c >= '0' && c <= '9');
    }
}
