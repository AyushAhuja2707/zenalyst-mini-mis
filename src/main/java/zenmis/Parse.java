package zenmis;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.time.format.DateTimeParseException;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Turns the messy text in the CSV files into proper values.
 *
 * MONEY: every amount is stored as a whole number of PAISE in a {@code long}
 * (Rs 1.50 = 150 paise). Whole numbers never have rounding errors, so all
 * sums and comparisons in the matching are exact.
 *
 * DATES: the files use many formats (21.05.2026, 04/07/2026, 4-Jul-26 ...).
 * Indian convention: the day comes first.
 */
public final class Parse {
    private Parse() { }

    private static final String[] MONTHS =
            {"jan", "feb", "mar", "apr", "may", "jun", "jul", "aug", "sep", "oct", "nov", "dec"};

    // 2026-07-04 (an optional time after it is ignored)
    private static final Pattern ISO = Pattern.compile("^(\\d{4})[-/.](\\d{1,2})[-/.](\\d{1,2})");
    // 04/07/2026, 21.05.2026, 4-7-26
    private static final Pattern DAY_FIRST = Pattern.compile("^(\\d{1,2})[-/.](\\d{1,2})[-/.](\\d{2,4})$");
    // 4-Jul-26, 04 Jul 2026, 4-July-2026
    private static final Pattern MONTH_NAME =
            Pattern.compile("^(\\d{1,2})[-/ .]([A-Za-z]{3,9})[-/ .,]+(\\d{2,4})$");
    // last resort: "4 July 2026", "July 4, 2026", "Jul 4, 2026"
    private static final DateTimeFormatter[] OTHER_FORMATS = {
            formatter("d MMMM uuuu"), formatter("MMMM d, uuuu"), formatter("MMM d, uuuu")};

    private static DateTimeFormatter formatter(String pattern) {
        return new DateTimeFormatterBuilder().parseCaseInsensitive().appendPattern(pattern)
                .toFormatter(Locale.ENGLISH);
    }

    /** Read a date in any format seen in the files. Blank gives null. */
    public static LocalDate date(String text) {
        if (text == null) return null;
        String s = text.strip();
        if (s.isEmpty()) return null;

        Matcher m = ISO.matcher(s);
        if (m.find()) {
            return LocalDate.of(num(m.group(1)), num(m.group(2)), num(m.group(3)));
        }
        m = DAY_FIRST.matcher(s);
        if (m.find()) {
            return LocalDate.of(fullYear(num(m.group(3))), num(m.group(2)), num(m.group(1)));
        }
        m = MONTH_NAME.matcher(s);
        if (m.find()) {
            int month = monthNumber(m.group(2));
            if (month > 0) {
                return LocalDate.of(fullYear(num(m.group(3))), month, num(m.group(1)));
            }
        }
        for (DateTimeFormatter f : OTHER_FORMATS) {
            try {
                return LocalDate.parse(s, f);
            } catch (DateTimeParseException ignored) {
                // try the next format
            }
        }
        throw new IllegalArgumentException("Unrecognised date: '" + text + "'");
    }

    private static int num(String digits) {
        return Integer.parseInt(digits);
    }

    private static int fullYear(int year) {
        if (year < 100) {
            return year + 2000;                     // 26 -> 2026
        }
        return year;
    }

    private static int monthNumber(String name) {
        String first3 = name.substring(0, 3).toLowerCase(Locale.ROOT);
        for (int i = 0; i < MONTHS.length; i++) {
            if (MONTHS[i].equals(first3)) return i + 1;
        }
        return 0;
    }

    // "Rs", "INR", "Dr", "Cr" markers and the rupee sign are removed before reading the number
    private static final Pattern MARKERS = Pattern.compile("(?i)\\b(rs\\.?|inr|dr|cr)\\b|₹");

    /**
     * Read an amount into paise. Blank gives null.
     * Handles Indian grouping "16,11,944.26", "Rs 2,44,051.36" and negatives "(590.00)".
     */
    public static Long amount(String text) {
        if (text == null) return null;
        String s = text.strip();
        if (s.isEmpty() || s.equals("-") || s.equals("--")) return null;
        boolean negative = false;
        if (s.startsWith("(") && s.endsWith(")")) {
            negative = true;
            s = s.substring(1, s.length() - 1);
        }
        s = MARKERS.matcher(s).replaceAll("");
        s = s.replace(",", "").replace(" ", "");
        if (s.startsWith("-")) {
            negative = !negative;
            s = s.substring(1);
        }
        if (s.isEmpty()) return null;
        BigDecimal rupees;
        try {
            rupees = new BigDecimal(s);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("Unrecognised amount: '" + text + "'");
        }
        long paise = rupees.movePointRight(2).setScale(0, RoundingMode.HALF_UP).longValueExact();
        if (negative) {
            return -paise;
        }
        return paise;
    }

    /** Paise as plain rupees text for notes: 10568666 -> "105686.66". */
    public static String fmtRupees(long paise) {
        String sign = "";
        if (paise < 0) {
            sign = "-";
        }
        long p = Math.abs(paise);
        return sign + (p / 100) + "." + String.format(Locale.ROOT, "%02d", p % 100);
    }

    /**
     * Round an exact paise value to the nearest whole rupee (result in paise).
     * Uses "half to even" (banker's rounding), which fits the TDS in the data best:
     * TDS of Rs 63,780.50 becomes Rs 63,780.
     */
    public static long roundRupee(BigDecimal exactPaise) {
        long rupees = exactPaise.movePointLeft(2).setScale(0, RoundingMode.HALF_EVEN).longValueExact();
        return rupees * 100;
    }

    /** 2026-07-15 -> "2026-07". */
    public static String monthKey(LocalDate d) {
        return String.format(Locale.ROOT, "%04d-%02d", d.getYear(), d.getMonthValue());
    }

    /** Round a double to n decimals the same way everywhere (half to even on its exact value). */
    public static double round(double x, int decimals) {
        return new BigDecimal(x).setScale(decimals, RoundingMode.HALF_EVEN).doubleValue();
    }
}
