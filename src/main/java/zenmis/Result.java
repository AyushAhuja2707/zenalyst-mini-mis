package zenmis;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** What the Reconciler produces. */
public class Result {
    public final List<Link> links = new ArrayList<>();
    /** key: source + "|" + recordId (one exception per record at most) */
    public final Map<String, ExceptionItem> exceptions = new LinkedHashMap<>();
    /** invoice docNo -> date of the voucher that finished paying it */
    public final Map<String, LocalDate> settledOn = new HashMap<>();
    /** invoice docNo -> paise paid so far */
    public final Map<String, Long> paid = new HashMap<>();
    /** duplicate voucherNo -> the original voucherNo */
    public final Map<String, String> duplicates = new LinkedHashMap<>();
    /** partyId -> learned TDS rate, e.g. 0.02 */
    public final Map<String, BigDecimal> partyRates = new LinkedHashMap<>();
    /** voucherNo -> partyId found for it */
    public final Map<String, String> voucherParty = new LinkedHashMap<>();
    /** vouchers at the very end of the data whose bank line may simply not have arrived yet */
    public final List<String> inTransit = new ArrayList<>();
}
