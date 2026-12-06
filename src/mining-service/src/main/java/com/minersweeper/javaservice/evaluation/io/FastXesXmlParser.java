package com.minersweeper.javaservice.evaluation.io;

import java.time.DateTimeException;
import java.time.LocalDate;
import java.util.Date;
import org.deckfour.xes.in.XesXmlParser;
import org.deckfour.xes.util.XsDateTimeConversionJava7;

/** Keeps OpenXES SAX parsing and attribute construction, with a fast path for Java 8 timestamps. */
final class FastXesXmlParser extends XesXmlParser {
    FastXesXmlParser() {
        if (XsDateTimeConversionJava7.SUPPORTS_JAVA7_DATE_FORMAT) {
            xsDateTimeConversion = new TimestampConversion();
        }
    }

    private static final class TimestampConversion extends XsDateTimeConversionJava7 {
        @Override
        public Date parseXsDateTime(String text) {
            Date date = text == null ? null : parseFixedWidth(text);
            return date == null ? super.parseXsDateTime(text) : date;
        }

        private static Date parseFixedWidth(String text) {
            int length = text.length();
            boolean hasMillis = length == 24 || length == 29;
            if (!hasMillis && length != 20 && length != 25) {
                return null;
            }
            if (text.charAt(4) != '-' || text.charAt(7) != '-' || text.charAt(10) != 'T'
                || text.charAt(13) != ':' || text.charAt(16) != ':' || (hasMillis && text.charAt(19) != '.')) {
                return null;
            }

            int year = digits(text, 0, 4);
            int month = digits(text, 5, 2);
            int day = digits(text, 8, 2);
            int hour = digits(text, 11, 2);
            int minute = digits(text, 14, 2);
            int second = digits(text, 17, 2);
            int millis = hasMillis ? digits(text, 20, 3) : 0;
            // Leave historical calendar rules and lenient parsing to OpenXES.
            if (year < 1600 || month < 1 || day < 1 || hour < 0 || hour > 23
                || minute < 0 || minute > 59 || second < 0 || second > 59 || millis < 0) {
                return null;
            }

            int offset = 0;
            int zoneStart = hasMillis ? 23 : 19;
            char zone = text.charAt(zoneStart);
            if (length == zoneStart + 1) {
                if (zone != 'Z') {
                    return null;
                }
            } else {
                if ((zone != '+' && zone != '-') || text.charAt(zoneStart + 3) != ':') {
                    return null;
                }
                int offsetHours = digits(text, zoneStart + 1, 2);
                int offsetMinutes = digits(text, zoneStart + 4, 2);
                if (offsetHours < 0 || offsetHours > 23 || offsetMinutes < 0 || offsetMinutes > 59) {
                    return null;
                }
                offset = (offsetHours * 60 + offsetMinutes) * (zone == '-' ? -1 : 1);
            }

            try {
                long epochDay = LocalDate.of(year, month, day).toEpochDay();
                long epochSeconds = epochDay * 86400L + ((hour * 60L + minute - offset) * 60L) + second;
                return new Date(epochSeconds * 1000L + millis);
            } catch (DateTimeException invalidDate) {
                return null;
            }
        }

        private static int digits(String text, int start, int width) {
            int value = 0;
            for (int i = start; i < start + width; i++) {
                int digit = text.charAt(i) - '0';
                if (digit < 0 || digit > 9) {
                    return -1;
                }
                value = value * 10 + digit;
            }
            return value;
        }
    }
}
