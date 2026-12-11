package zenmis;

import java.time.LocalDate;

/** One line of the bank statement. Amounts are in paise. */
public class BankLine {
    public final String txnId;          // e.g. T26070400053
    public final LocalDate date;
    public final LocalDate valueDate;
    public final String description;
    public final String refNo;
    public final String direction;      // "in" (Credit) or "out" (Debit)
    public final long amount;
    public final Long balance;          // balance after this line (null if blank)
    public final int lineNo;            // position in the statement (orders same-day lines)

    // Read out of the description by the Reconciler (see Names.parseBankDescription):
    public String kind = "";            // rtgs / neft / chq / clg / charge / interest / other
    public String name = "";            // the other party's name
    public String chequeNo = "";
    public String refs = "";            // text after the name, e.g. "INV 2103 INV 2140"

    public BankLine(String txnId, LocalDate date, LocalDate valueDate, String description, String refNo,
                    String direction, long amount, Long balance, int lineNo) {
        this.txnId = txnId;
        this.date = date;
        this.valueDate = valueDate;
        this.description = description;
        this.refNo = refNo;
        this.direction = direction;
        this.amount = amount;
        this.balance = balance;
        this.lineNo = lineNo;
    }
}
