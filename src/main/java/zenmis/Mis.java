package zenmis;

import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * The monthly MIS figures a CFO reads. One small method per figure:
 *
 *   revenue                    net amount of SAP sales invoices posted in the month
 *   expenses                   net amount of SAP purchase invoices posted in the month
 *   net_cash_flow              money in minus money out in the bank, in the month
 *   closing_bank_balance       balance on the month's last bank line
 *   receivables_outstanding    gross of sales invoices not fully received by month end
 *   payables_outstanding       gross of purchase invoices not fully paid by month end
 *   top_5_vendors              vendors with the biggest purchases in the month
 *   unreconciled_count/amount  bank lines of the month with no voucher stapled to them
 */
public final class Mis {
    private Mis() { }

    /** The months in the data, e.g. [2026-07, 2026-08, 2026-09]. A TreeSet keeps them sorted. */
    public static List<String> months(Data data) {
        Set<String> months = new TreeSet<>();
        for (BankLine line : data.bank.values()) {
            months.add(Parse.monthKey(line.date));
        }
        for (Voucher v : data.vouchers.values()) {
            months.add(Parse.monthKey(v.date));
        }
        return new ArrayList<>(months);
    }

    /** Last day of a month: "2026-07" -> 2026-07-31. */
    public static LocalDate monthEnd(String month) {
        return YearMonth.parse(month).atEndOfMonth();
    }

    /** All figures for one month, in the order of mis_summary.json. */
    public static Map<String, Object> compute(Data data, Result result, String month) {
        LocalDate monthEnd = monthEnd(month);
        List<BankLine> bankLines = bankLinesOfMonth(data, month);

        Map<String, Object> figures = new LinkedHashMap<>();
        figures.put("revenue", new Json.Money(invoiceTotal(data, "Sales", month)));
        figures.put("expenses", new Json.Money(invoiceTotal(data, "Purchase", month)));
        figures.put("net_cash_flow", new Json.Money(netCashFlow(bankLines)));
        figures.put("closing_bank_balance", new Json.Money(closingBalance(bankLines)));
        figures.put("receivables_outstanding", new Json.Money(outstanding(data, result, "Sales", monthEnd)));
        figures.put("payables_outstanding", new Json.Money(outstanding(data, result, "Purchase", monthEnd)));
        figures.put("top_5_vendors", topFiveVendors(data, month));

        List<BankLine> unreconciled = unreconciledLines(data, result, bankLines, monthEnd);
        long unreconciledAmount = 0;
        for (BankLine line : unreconciled) {
            unreconciledAmount = unreconciledAmount + line.amount;
        }
        figures.put("unreconciled_count", unreconciled.size());
        figures.put("unreconciled_amount", new Json.Money(unreconciledAmount));
        return figures;
    }

    // ---- revenue and expenses ----------------------------------------------------

    /** Sum of the NET amount of "Sales" (= revenue) or "Purchase" (= expenses) invoices posted in the month. */
    private static long invoiceTotal(Data data, String docType, String month) {
        long total = 0;
        for (Invoice invoice : data.invoices.values()) {
            if (invoice.docType.equals(docType) && Parse.monthKey(invoice.postingDate).equals(month)) {
                total = total + invoice.net;
            }
        }
        return total;
    }

    // ---- bank figures ------------------------------------------------------------

    /** The month's bank lines, in statement order. */
    private static List<BankLine> bankLinesOfMonth(Data data, String month) {
        List<BankLine> lines = new ArrayList<>();
        for (BankLine line : data.bank.values()) {
            if (Parse.monthKey(line.date).equals(month)) {
                lines.add(line);
            }
        }
        lines.sort((a, b) -> Integer.compare(a.lineNo, b.lineNo));
        return lines;
    }

    /** Money in minus money out. */
    private static long netCashFlow(List<BankLine> bankLines) {
        long net = 0;
        for (BankLine line : bankLines) {
            if (line.direction.equals("in")) {
                net = net + line.amount;
            } else {
                net = net - line.amount;
            }
        }
        return net;
    }

    /** The balance printed on the month's last bank line (0 if there is none). */
    private static long closingBalance(List<BankLine> bankLines) {
        if (bankLines.isEmpty()) {
            return 0;
        }
        Long balance = bankLines.get(bankLines.size() - 1).balance;
        if (balance == null) {
            return 0;
        }
        return balance;
    }

    // ---- outstanding -------------------------------------------------------------

    /**
     * Gross amount of invoices posted by month end that were NOT fully paid
     * by a voucher dated on or before month end.
     * (result.settledOn says on which date each invoice was fully paid.)
     */
    private static long outstanding(Data data, Result result, String docType, LocalDate monthEnd) {
        long total = 0;
        for (Invoice invoice : data.invoices.values()) {
            if (!invoice.docType.equals(docType) || invoice.postingDate.isAfter(monthEnd)) {
                continue;
            }
            LocalDate settledOn = result.settledOn.get(invoice.docNo);
            boolean paidByMonthEnd = settledOn != null && !settledOn.isAfter(monthEnd);
            if (!paidByMonthEnd) {
                total = total + invoice.gross;
            }
        }
        return total;
    }

    // ---- top 5 vendors -------------------------------------------------------------

    /** Purchase net amounts of the month added up per vendor; the 5 biggest, as [{vendor, net_amount}]. */
    private static List<Map<String, Object>> topFiveVendors(Data data, String month) {
        // vendor name -> total
        Map<String, Long> totals = new LinkedHashMap<>();
        for (Invoice invoice : data.invoices.values()) {
            if (invoice.docType.equals("Purchase") && Parse.monthKey(invoice.postingDate).equals(month)) {
                long soFar = totals.getOrDefault(invoice.partyName, 0L);
                totals.put(invoice.partyName, soFar + invoice.net);
            }
        }

        // biggest first; same amount -> by name
        List<String> vendors = new ArrayList<>(totals.keySet());
        vendors.sort((a, b) -> {
            long amountA = totals.get(a);
            long amountB = totals.get(b);
            if (amountA != amountB) {
                return Long.compare(amountB, amountA);
            }
            return a.compareTo(b);
        });

        List<Map<String, Object>> top5 = new ArrayList<>();
        for (int i = 0; i < vendors.size() && i < 5; i++) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("vendor", vendors.get(i));
            row.put("net_amount", new Json.Money(totals.get(vendors.get(i))));
            top5.add(row);
        }
        return top5;
    }

    // ---- unreconciled --------------------------------------------------------------

    /** The month's bank lines with no voucher (dated on or before month end) stapled to them. */
    private static List<BankLine> unreconciledLines(Data data, Result result, List<BankLine> bankLines,
                                                    LocalDate monthEnd) {
        Set<String> stapled = new HashSet<>();
        for (Link link : result.links) {
            boolean isTallyToBank = link.leftSource.equals("tally") && link.rightSource.equals("bank");
            if (isTallyToBank && !data.vouchers.get(link.leftId).date.isAfter(monthEnd)) {
                stapled.add(link.rightId);
            }
        }
        List<BankLine> unreconciled = new ArrayList<>();
        for (BankLine line : bankLines) {
            if (!stapled.contains(line.txnId)) {
                unreconciled.add(line);
            }
        }
        return unreconciled;
    }
}
