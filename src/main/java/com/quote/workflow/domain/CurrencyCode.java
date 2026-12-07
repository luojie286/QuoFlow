package com.quote.workflow.domain;

import java.util.Locale;
import java.util.Optional;

public enum CurrencyCode {
    CNY,
    USD,
    EUR,
    HKD,
    JPY;

    public static Optional<CurrencyCode> fromIsoCode(String code) {
        if (code == null || code.isBlank()) {
            return Optional.empty();
        }
        String normalized = code.trim().toUpperCase(Locale.ROOT);
        for (CurrencyCode value : values()) {
            if (value.name().equals(normalized)) {
                return Optional.of(value);
            }
        }
        return Optional.empty();
    }

    public static boolean isSupportedIsoCode(String code) {
        return fromIsoCode(code).isPresent();
    }
}
