package zenmis;

/**
 * One "staple" between two records, e.g. SAP invoice -> Tally voucher,
 * or Tally voucher -> bank line. Every link says WHY it was made.
 */
public class Link {
    public final String leftSource;     // "sap" or "tally"
    public final String leftId;
    public final String rightSource;    // "tally" or "bank"
    public final String rightId;
    public final String matchType;      // exact / fuzzy / review
    public final double confidence;     // 0 to 1
    public final String reason;         // human words, goes to matches.csv
    public final String rule;           // short name of the step that made it
    public final String group;          // links with the same group share one match_id (= the voucher)
    public final long alloc;            // sap->tally only: paise of the voucher used for this invoice

    public Link(String leftSource, String leftId, String rightSource, String rightId, String matchType,
                double confidence, String reason, String rule, String group, long alloc) {
        this.leftSource = leftSource;
        this.leftId = leftId;
        this.rightSource = rightSource;
        this.rightId = rightId;
        this.matchType = matchType;
        this.confidence = confidence;
        this.reason = reason;
        this.rule = rule;
        this.group = group;
        this.alloc = alloc;
    }
}
