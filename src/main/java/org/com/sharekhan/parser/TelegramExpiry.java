package org.com.sharekhan.parser;

import java.time.DateTimeException;
import java.time.LocalDate;
import java.time.Month;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

final class TelegramExpiry {

    private static final Pattern MONTH = Pattern.compile(
            "(?<![A-Z])(?:JAN(?:UARY)?|FEB(?:RUARY)?|MAR(?:CH)?|APR(?:IL)?|MAY|JUN(?:E)?|JUL(?:Y)?"
                    + "|AUG(?:UST)?|SEP(?:TEMBER)?|OCT(?:OBER)?|NOV(?:EMBER)?|DEC(?:EMBER)?)(?![A-Z])",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern DAY = Pattern.compile("(?<!\\d)\\d{1,2}(?!\\d)");
    private static final Pattern YEAR = Pattern.compile("(?<!\\d)20\\d{2}(?!\\d)");
    private static final DateTimeFormatter MONTH_FORMAT = new DateTimeFormatterBuilder()
            .parseCaseInsensitive().appendPattern("MMM").toFormatter(Locale.ENGLISH);
    private static final DateTimeFormatter DATE_FORMAT = DateTimeFormatter.ofPattern("dd/MM/yyyy");

    private TelegramExpiry() {
    }

    static void parseInto(Map<String, Object> result, Stream<String> lines) {
        lines.filter(line -> MONTH.matcher(line).find()).findFirst().ifPresent(line -> {
            Matcher monthMatcher = MONTH.matcher(line);
            monthMatcher.find();
            int month = Month.from(MONTH_FORMAT.parse(monthMatcher.group().substring(0, 3))).getValue();
            Matcher yearMatcher = YEAR.matcher(line);
            Integer year = yearMatcher.find() ? Integer.valueOf(yearMatcher.group()) : null;
            Matcher dayMatcher = DAY.matcher(line);
            if (dayMatcher.find()) {
                LocalDate today = LocalDate.now(ZoneId.of("Asia/Kolkata"));
                try {
                    LocalDate date = LocalDate.of(year == null ? today.getYear() : year, month,
                            Integer.parseInt(dayMatcher.group()));
                    if (year == null && date.isBefore(today)) {
                        date = date.plusYears(1);
                    }
                    result.put("expiry", date.format(DATE_FORMAT));
                } catch (DateTimeException ignored) {
                    // Preserve the existing handling for invalid explicit dates.
                }
                return;
            }
            result.put("expiryMonth", month);
            if (year != null) {
                result.put("expiryYear", year);
            }
        });
    }
}
