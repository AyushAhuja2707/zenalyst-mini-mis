package zenmis;

import java.time.LocalDate;

/** One SAP invoice (a bill). Amounts are in paise. */
public class Invoice {
    public final String docNo;          // SAP "Document No", e.g. 9000045131
    public final LocalDate postingDate;
    public final String docType;        // "Sales" (customer owes us) or "Purchase" (we owe a vendor)
    public final String partyId;        // SAP Customer/Vendor ID, e.g. C10061
    public final String partyName;
    public final String reference;      // the bill number people write, e.g. INV-2113
    public final long net;              // before GST
    public final long gst;
    public final long gross;            // net + GST
    public final LocalDate dueDate;

    public Invoice(String docNo, LocalDate postingDate, String docType, String partyId, String partyName,
                   String reference, long net, long gst, long gross, LocalDate dueDate) {
        this.docNo = docNo;
        this.postingDate = postingDate;
        this.docType = docType;
        this.partyId = partyId;
        this.partyName = partyName;
        this.reference = reference;
        this.net = net;
        this.gst = gst;
        this.gross = gross;
        this.dueDate = dueDate;
    }

    /** Which way the money moves when this bill is paid: "in" for sales, "out" for purchases. */
    public String direction() {
        return docType.equals("Sales") ? "in" : "out";
    }
}
