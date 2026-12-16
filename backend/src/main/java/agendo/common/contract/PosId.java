package agendo.common.contract;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;
import tools.jackson.databind.JsonNode;

import java.math.BigDecimal;
import java.util.regex.Pattern;

public record PosId(String decimal) {
    private static final String MAXIMUM = "18446744073709551615";
    private static final Pattern CANONICAL_DECIMAL = Pattern.compile("[1-9][0-9]{0,19}");

    public PosId {
        if (decimal == null || !CANONICAL_DECIMAL.matcher(decimal).matches()
                || (decimal.length() == MAXIMUM.length() && decimal.compareTo(MAXIMUM) > 0)) {
            throw new IllegalArgumentException("Expected a canonical unsigned 64-bit positive decimal");
        }
    }

    public static PosId parse(String decimal) {
        return new PosId(decimal);
    }

    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    public static PosId fromJson(JsonNode value) {
        if (value == null || !value.isString()) {
            throw new IllegalArgumentException("Business IDs must be JSON strings");
        }
        return parse(value.asString());
    }

    @Override
    @JsonValue
    public String decimal() {
        return decimal;
    }

    public static PosId fromJdbc(BigDecimal numericValue) {
        return parse(numericValue.toBigIntegerExact().toString());
    }

    public BigDecimal toJdbc() {
        return new BigDecimal(decimal);
    }
}
