package zenmis;

import java.time.LocalDate;

/** One row of exceptions.csv: a record we could not match cleanly, with a note for finance. */
public class ExceptionItem {
    public final String source;         // sap / tally / bank
    public final String recordId;
    public final String type;           // unmatched / duplicate / amount_mismatch / needs_review
    public final String note;
    public final LocalDate recordDate;  // decides which month's file it goes in

    public ExceptionItem(String source, String recordId, String type, String note, LocalDate recordDate) {
        this.source = source;
        this.recordId = recordId;
        this.type = type;
        this.note = note;
        this.recordDate = recordDate;
    }
}
