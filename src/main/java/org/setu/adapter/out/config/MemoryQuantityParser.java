package org.setu.adapter.out.config;

import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Parses a worker catalog's {@code memory} field into a byte count.
 *
 * <p>Accepts binary ({@code Ki}/{@code Mi}/{@code Gi}/{@code Ti}, ×1024)
 * suffixes or a plain non-negative integer (interpreted as raw bytes).
 * Deliberately does not accept decimal ({@code K}/{@code M}/{@code G})
 * suffixes: Kubernetes' own {@code Quantity} type distinguishes binary from
 * decimal units, and silently treating one as the other is a well-known
 * footgun this catalog format has no need to invite.
 */
final class MemoryQuantityParser {

    private static final Pattern QUANTITY_PATTERN = Pattern.compile("^(\\d+)(Ki|Mi|Gi|Ti)?$");

    private static final Map<String, Long> UNIT_MULTIPLIERS = Map.of(
            "Ki", 1024L,
            "Mi", 1024L * 1024L,
            "Gi", 1024L * 1024L * 1024L,
            "Ti", 1024L * 1024L * 1024L * 1024L
    );

    private MemoryQuantityParser() {
    }

    /**
     * @param raw a plain byte count or a {@code Ki}/{@code Mi}/{@code Gi}/
     *            {@code Ti}-suffixed quantity, e.g. {@code "512Mi"}
     * @return the equivalent number of bytes
     * @throws WorkerCatalogException if {@code raw} is blank, negative, or
     *                                 otherwise not a recognized quantity
     */
    static long parseBytes(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new WorkerCatalogException("memory quantity must not be blank");
        }
        Matcher matcher = QUANTITY_PATTERN.matcher(raw.trim());
        if (!matcher.matches()) {
            throw new WorkerCatalogException(
                    "invalid memory quantity '" + raw
                            + "': expected a plain byte count or a Ki/Mi/Gi/Ti-suffixed value");
        }
        long magnitude;
        try {
            magnitude = Long.parseLong(matcher.group(1));
        } catch (NumberFormatException e) {
            throw new WorkerCatalogException("invalid memory quantity '" + raw + "': value too large");
        }
        String unit = matcher.group(2);
        long multiplier = unit != null ? UNIT_MULTIPLIERS.get(unit) : 1L;
        try {
            return Math.multiplyExact(magnitude, multiplier);
        } catch (ArithmeticException e) {
            throw new WorkerCatalogException("invalid memory quantity '" + raw + "': value too large");
        }
    }
}
