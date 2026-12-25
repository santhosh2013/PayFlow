package com.payflow.common;

import java.math.BigDecimal;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.http.converter.json.Jackson2ObjectMapperBuilder;
import static org.assertj.core.api.Assertions.assertThat;

/** Money crosses JSON boundaries as strings without floating-point precision loss. */
class MoneySerializationTest {
    @Test void productionCustomizerPreservesExactAmountAndScale() throws Exception {
        var builder = new Jackson2ObjectMapperBuilder();
        new CommonConfiguration().exactMoneyJson().customize(builder);
        var mapper = builder.build();
        for (String amount : new String[] {"0.00", "0.01", "19.90", "999999999999999.99"}) {
            String serialized = mapper.writeValueAsString(Map.of("amount", new BigDecimal(amount)));
            var value = mapper.readTree(serialized).get("amount");
            assertThat(value.isTextual()).isTrue();
            assertThat(value.asText()).isEqualTo(amount);
        }
    }
}
