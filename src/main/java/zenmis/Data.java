package zenmis;

import java.util.LinkedHashMap;
import java.util.Map;

/** Everything loaded from the database, ready for matching. Maps keep their loading order. */
public class Data {
    /** A SAP customer or vendor. kind is "customer" or "vendor". */
    public record Party(String name, String kind) { }

    public final Map<String, Invoice> invoices = new LinkedHashMap<>();   // key: docNo
    public final Map<String, Voucher> vouchers = new LinkedHashMap<>();   // key: voucherNo
    public final Map<String, BankLine> bank = new LinkedHashMap<>();      // key: txnId
    public final Map<String, Party> parties = new LinkedHashMap<>();      // key: partyId
    public Long openingBank;
    public Long openingBook;
}
