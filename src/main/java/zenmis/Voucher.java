package zenmis;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

/** One Tally voucher (an entry in the accountant's bank book). Amount is in paise. */
public class Voucher {
    public final String voucherNo;      // e.g. RCT-0417 or PMT-1791
    public final LocalDate date;
    public String type;                 // Receipt / Payment / Journal (fixed if booked on the wrong side)
    public final String ledger;         // party name as the accountant typed it
    public final String narration;      // free text, often holds the invoice number
    public String direction;            // "in" (Debit) or "out" (Credit)
    public final long amount;

    // Filled in by the Reconciler while it works:
    public String partyId;              // the SAP party this voucher belongs to (null if unknown)
    public String partyRule = "";       // how we found the party: "name" or "reference"
    public List<String> refs = new ArrayList<>();  // invoice references found in the narration
    public String chequeNo = "";        // cheque number in the narration, if any

    public Voucher(String voucherNo, LocalDate date, String type, String ledger, String narration,
                   String direction, long amount) {
        this.voucherNo = voucherNo;
        this.date = date;
        this.type = type;
        this.ledger = ledger;
        this.narration = narration;
        this.direction = direction;
        this.amount = amount;
    }
}
