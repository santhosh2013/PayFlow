package com.payflow.common;

import java.math.BigDecimal;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class DomainTest {
    @Test void normalizesMoneyWithoutRounding() {
        assertEquals(new BigDecimal("1.00"), Domain.money(new BigDecimal("1.000")));
        assertThrows(ApiException.class, () -> Domain.money(new BigDecimal("1.001")));
    }
    @Test void rejectsNegativeZeroNullAndOverflow() {
        for (String value : new String[]{"0", "-1", "1000000000000000"}) {
            assertThrows(ApiException.class, () -> Domain.money(new BigDecimal(value)));
        }
        assertThrows(ApiException.class, () -> Domain.money(null));
    }
    @Test void boundsKeysAndPagination() {
        assertThrows(ApiException.class, () -> Domain.key("bad\nkey"));
        assertThrows(ApiException.class, () -> Domain.key(null));
        assertThrows(ApiException.class, () -> Domain.offset(-1, 10));
        assertThrows(ApiException.class, () -> Domain.size(101));
        assertEquals(20, Domain.offset(2, 10));
    }
}
