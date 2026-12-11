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
 * The monthly MIS figures a CFO reads (definitions from the brief):
 *
 *   revenue                  net amount of SAP sales invoices posted in the month
 *   expenses                 net amount of SAP purchase invoices posted in the month
 *   net_cash_flow            bank credits minus bank debits in the month
 *   closing_bank_balance     balance on the last bank line of the month
 *   receivables_outstanding  gross of sales invoices not fully received by month end
 *   payables_outstanding     gross of purchase invoices not fully paid by month end
 *   top_5_vendors            vendors by net purchase amount in the month, highest first
 *   unreconciled_count/amount  bank lines of the month with no link to the books by month end
 */
public final class Mis {
    private Mis() { }

    /** The months covered by the bank statement and Tally, e.g. [2026-07, 2026-08, 2026-09]. */
    public static List<String> months(Data data) {
        Set<String> months = new TreeSet<>();
        for (BankLine b : data.bank.values()) months.add(Parse.monthKey(b.date));
        for (Voucher v : data.vouchers.values()) months.add(Parse.monthKey(v.date));
        return new ArrayList<>(months);
    }

    /** Last day of a month: "2026-07" -> 2026-07-31. */
    public static LocalDate monthEnd(String month) {
        return YearMonth.parse(month).atEndOfMonth();
    }

    /** All figures for one month, in the order of mis_summary.json. */
    public static Map<String, Object> compute(Data data, Result res, String month) {
        LocalDate monthEnd = monthEnd(month);

        long revenue = 0;
        long expenses = 0;
        Map<String, Long> vendorNet = new LinkedHashMap<>();
        for (Invoice i : data.invoices.values()) {
            if (!Parse.monthKey(i.postingDate).equals(month)) continue;
            if (i.docType.equals("Sales")) {
                revenue += i.net;
            } else {
                expenses += i.net;
                vendorNet.merge(i.partyName, i.net, Long::sum);
            }
        }

        // bank lines of the month, in statement order
        List<BankLine> lines = new ArrayList<>();
        for (BankLine b : data.bank.values()) {
            if (Parse.monthKey(b.date).equals(month)) lines.add(b);
        }
        lines.sort((a, b) -> Integer.compare(a.lineNo, b.lineNo));
        long netCash = 0;
        for (BankLine b : lines) netCash += b.direction.equals("in") ? b.amount : -b.amount;
        Long closing = lines.isEmpty() ? null : lines.get(lines.size() - 1).balance;

        // top 5 vendors: highest amount first, then by name
        List<Map.Entry<String, Long>> vendors = new ArrayList<>(vendorNet.entrySet());
        vendors.sort((a, b) -> !a.getValue().equals(b.getValue())
                ? Long.compare(b.getValue(), a.getValue()) : a.getKey().compareTo(b.getKey()));
        List<Map<String, Object>> top5 = new ArrayList<>();
        for (Map.Entry<String, Long> e : vendors.subList(0, Math.min(5, vendors.size()))) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("vendor", e.getKey());
            row.put("net_amount", new Json.Money(e.getValue()));
            top5.add(row);
        }

        // bank lines of the month NOT linked to a voucher dated on or before month end
        Set<String> linkedByMonthEnd = new HashSet<>();
        for (Link l : res.links) {
            if (l.leftSource.equals("tally") && l.rightSource.equals("bank")
                    && !data.vouchers.get(l.leftId).date.isAfter(monthEnd)) {
                linkedByMonthEnd.add(l.rightId);
            }
        }
        int unreconciledCount = 0;
        long unreconciledAmount = 0;
        for (BankLine b : lines) {
            if (!linkedByMonthEnd.contains(b.txnId)) {
                unreconciledCount++;
                unreconciledAmount += b.amount;
            }
        }

        Map<String, Object> f = new LinkedHashMap<>();
        f.put("revenue", new Json.Money(revenue));
        f.put("expenses", new Json.Money(expenses));
        f.put("net_cash_flow", new Json.Money(netCash));
        f.put("closing_bank_balance", new Json.Money(closing == null ? 0 : closing));
        f.put("receivables_outstanding", new Json.Money(outstanding(data, res, "Sales", monthEnd)));
        f.put("payables_outstanding", new Json.Money(outstanding(data, res, "Purchase", monthEnd)));
        f.put("top_5_vendors", top5);
        f.put("unreconciled_count", unreconciledCount);
        f.put("unreconciled_amount", new Json.Money(unreconciledAmount));
        return f;
    }

    /** Gross of invoices posted by month end and NOT fully paid by a voucher dated by month end. */
    private static long outstanding(Data data, Result res, String docType, LocalDate monthEnd) {
        long total = 0;
        for (Invoice i : data.invoices.values()) {
            if (!i.docType.equals(docType) || i.postingDate.isAfter(monthEnd)) continue;
            LocalDate settled = res.settledOn.get(i.docNo);
            boolean paidByMonthEnd = settled != null && !settled.isAfter(monthEnd);
            if (!paidByMonthEnd) total += i.gross;
        }
        return total;
    }
}
