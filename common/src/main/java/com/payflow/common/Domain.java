package com.payflow.common;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.security.oauth2.jwt.Jwt;

/** Shared money and authenticated identity invariants. */
public final class Domain {
    public static final BigDecimal MAX_AMOUNT = new BigDecimal("999999999999999.99");
    private Domain() {}

    public static BigDecimal money(BigDecimal value) {
        if (value == null || value.signum() <= 0 || value.compareTo(MAX_AMOUNT) > 0
                || value.stripTrailingZeros().scale() > 2) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "Amount must be positive, within range, and have at most two decimal places");
        }
        return value.setScale(2, RoundingMode.UNNECESSARY);
    }

    public static UUID user(Jwt jwt) { return UUID.fromString(jwt.getSubject()); }
    public static boolean admin(Jwt jwt) {
        var roles = jwt.getClaimAsStringList("roles");
        return roles != null && roles.contains("ADMIN");
    }
    public static void owner(Jwt jwt, Object owner) {
        if (!admin(jwt) && !user(jwt).toString().equals(owner.toString())) {
            throw new ApiException(HttpStatus.FORBIDDEN, "Resource access denied");
        }
    }
    public static String key(String key) {
        if (key == null || !key.matches("[A-Za-z0-9._:-]{1,128}")) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "A valid Idempotency-Key of 1-128 characters is required");
        }
        return key;
    }
    public static int size(int size) {
        if (size < 1 || size > 100) throw new ApiException(HttpStatus.BAD_REQUEST, "Size must be 1-100");
        return size;
    }
    public static int offset(int page, int size) {
        size(size);
        if (page < 0 || page > 100000) throw new ApiException(HttpStatus.BAD_REQUEST, "Page outside supported range");
        return page * size;
    }
    public static Map<String, Object> page(Object content, int page, int size) {
        return Map.of("content", content, "page", page, "size", size);
    }
}
